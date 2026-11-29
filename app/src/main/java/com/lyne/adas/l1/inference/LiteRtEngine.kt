package com.lyne.adas.l1.inference

import com.lyne.adas.l1.config.BackendPreference
import com.lyne.adas.l1.logging.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Thin reusable wrapper around a LiteRT/TFLite [Interpreter]. Owns one direct input buffer and one
 * direct buffer per output tensor; all are allocated once and rewound + reused every frame so the
 * hot path performs zero allocations. Backend is chosen by measured delegate probing in [create].
 */
class LiteRtEngine private constructor(
    private val model: ByteBuffer,
    private val interpreter: Interpreter,
    private val built: DelegateFactory.Built,
    /** CPU threads (XNNPACK only). */
    val threads: Int,
) : Closeable {

    val backend: Backend get() = built.backend

    val inputShape: IntArray = interpreter.getInputTensor(0).shape().copyOf()
    val inputDataType: DataType = interpreter.getInputTensor(0).dataType()
    val inputScale: Float = interpreter.getInputTensor(0).quantizationParams().scale
    val inputZeroPoint: Int = interpreter.getInputTensor(0).quantizationParams().zeroPoint
    val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(interpreter.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder())

    private val outputCount = interpreter.outputTensorCount
    val outputShapes: Array<IntArray> = Array(outputCount) { interpreter.getOutputTensor(it).shape().copyOf() }
    val outputDataTypes: Array<DataType> = Array(outputCount) { interpreter.getOutputTensor(it).dataType() }
    val outputScales: FloatArray = FloatArray(outputCount) { interpreter.getOutputTensor(it).quantizationParams().scale }
    val outputZeroPoints: IntArray = IntArray(outputCount) { interpreter.getOutputTensor(it).quantizationParams().zeroPoint }
    val outputBuffers: Array<ByteBuffer> = Array(outputCount) {
        ByteBuffer.allocateDirect(interpreter.getOutputTensor(it).numBytes()).order(ByteOrder.nativeOrder())
    }

    private val inputArray = arrayOf<Any>(inputBuffer)
    private val outputMap: MutableMap<Int, Any> = HashMap<Int, Any>(outputCount).apply {
        for (i in 0 until outputCount) put(i, outputBuffers[i])
    }

    /** Caller fills [inputBuffer] (rewound) before calling. Output buffers are rewound for reading. */
    fun run() {
        inputBuffer.rewind()
        for (b in outputBuffers) b.rewind()
        interpreter.runForMultipleInputsOutputs(inputArray, outputMap)
        for (b in outputBuffers) b.rewind()
    }

    override fun close() {
        try {
            interpreter.close()
        } finally {
            built.release()
        }
    }

    companion object {
        private const val TAG = "LiteRtEngine"

        /**
         * Try every backend allowed by [pref]; keep the one that builds, passes a warm-up invocation
         * with finite outputs, and is FASTEST on this phone. "Builds and validates" is not enough:
         * on some chips (e.g. Exynos 1330) NNAPI accepts the model but runs it several times slower
         * than the CPU, which keeps the phone at full load and makes it overheat. The winner is
         * remembered per model for the rest of the process.
         */
        fun create(model: ByteBuffer, pref: BackendPreference, threads: Int): LiteRtEngine {
            val key = "${model.capacity()}|$pref|$threads"
            val token = "m${model.capacity()}"
            val candidates = candidates(pref, threads)
            val known = chosen[key] ?: store?.get(key)?.let(Candidate::decode)
            val order = if (known != null) listOf(known) + (candidates - known) else candidates
            var best: LiteRtEngine? = null
            var bestMs = Double.MAX_VALUE
            var bestCandidate: Candidate? = null
            var lastError: Throwable? = null
            for (c0 in order) {
                var c = c0
                var engine = try { build(model, c, token) } catch (t: Throwable) { lastError = t; null }
                if (engine == null && c.backend == Backend.GPU && !c.fullPrecision) {
                    // fp16 overflowed (NaN/Inf): the GPU can still run it at full precision.
                    c = c.copy(fullPrecision = true)
                    engine = try { build(model, c, token) } catch (t: Throwable) { lastError = t; null }
                }
                if (engine == null) continue
                if (known != null && c == known) { best = engine; break } // measured earlier this run
                val ms = engine.timeRunsMs()
                Log.i(TAG, "backend ${c.label} in=${engine.inputShape.contentToString()} ${"%.1f".format(ms)} ms/run")
                // The GPU is otherwise idle: running a model there leaves the CPU cores to the other
                // model, the camera and the UI, so it wins unless it is clearly slower (it is also
                // the cooler way to run a conv net on mid-range phones).
                val score = if (c.backend == Backend.GPU) ms / GPU_PREFERENCE else ms
                if (score < bestMs) { best?.close(); best = engine; bestMs = score; bestCandidate = c } else engine.close()
            }
            val engine = best ?: throw IllegalStateException("No usable inference backend for this model", lastError)
            bestCandidate?.let { chosen[key] = it; store?.put(key, it.encode()) }
            Log.i(TAG, "engine ready on backend=${engine.backend} in=${engine.inputShape.contentToString()}")
            return engine
        }

        private data class Candidate(val backend: Backend, val threads: Int, val fullPrecision: Boolean = false) {
            fun encode() = "${backend.name}|$threads|$fullPrecision"

            companion object {
                fun decode(s: String): Candidate? = runCatching {
                    val p = s.split('|'); Candidate(Backend.valueOf(p[0]), p[1].toInt(), p[2].toBoolean())
                }.getOrNull()
            }

            val label: String get() = when (backend) {
                Backend.XNNPACK_CPU -> "CPUx$threads"
                Backend.GPU -> if (fullPrecision) "GPU-fp32" else "GPU"
                else -> backend.name
            }
        }

        /** A GPU run may be this much slower than the best CPU run and still be preferred. */
        private const val GPU_PREFERENCE = 1.5

        private val chosen = java.util.concurrent.ConcurrentHashMap<String, Candidate>()

        /** Persists the measured winner per model, so the timing run happens once per phone, not every start. */
        interface Store { fun get(key: String): String?; fun put(key: String, value: String) }

        @Volatile var store: Store? = null

        /** Remember backend choices in app prefs; re-measured after an OS or app update. */
        fun attachStore(context: android.content.Context, appVersion: Int) {
            val prefs = context.getSharedPreferences("lyne_backend", android.content.Context.MODE_PRIVATE)
            DelegateFactory.gpuCacheDir = context.codeCacheDir.absolutePath
            val stamp = "${android.os.Build.FINGERPRINT}|$appVersion"
            if (prefs.getString("stamp", null) != stamp) prefs.edit().clear().putString("stamp", stamp).apply()
            store = object : Store {
                override fun get(key: String) = prefs.getString(key, null)
                override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
            }
        }

        /** CPU at the tier's thread count and at 4 (two big + two little cores on most mid-range SoCs). */
        private fun candidates(pref: BackendPreference, threads: Int): List<Candidate> =
            DelegateFactory.order(pref).flatMap { b ->
                if (b == Backend.XNNPACK_CPU) listOf(threads, 4).distinct().map { Candidate(b, it) }
                else listOf(Candidate(b, threads))
            }

        private fun build(model: ByteBuffer, c: Candidate, token: String): LiteRtEngine? {
            val built = DelegateFactory.build(c.backend, c.threads, c.fullPrecision, token) ?: return null
            var interpreter: Interpreter? = null
            try {
                interpreter = Interpreter(model, built.options)
                interpreter.allocateTensors()
                val engine = LiteRtEngine(model, interpreter, built, c.threads)
                if (engine.warmupOk()) return engine
                Log.w(TAG, "backend ${c.backend} produced invalid warm-up output; skipping")
                engine.close()
                return null
            } catch (t: Throwable) {
                Log.w(TAG, "backend ${c.backend} failed to initialize", t)
                try { interpreter?.close() } catch (_: Throwable) {}
                built.release()
                throw t
            }
        }

        private const val BENCH_RUNS = 4
    }

    /** Median wall time of a few invocations after the warm-up (input as left by the warm-up). */
    private fun timeRunsMs(): Double {
        val t = DoubleArray(BENCH_RUNS)
        for (i in t.indices) {
            val s = System.nanoTime(); run(); t[i] = (System.nanoTime() - s) / 1e6
        }
        t.sort()
        return (t[BENCH_RUNS / 2 - 1] + t[BENCH_RUNS / 2]) / 2
    }

    private fun warmupOk(): Boolean = try {
        // Zero the input and run once. Validate that any float output is finite.
        inputBuffer.rewind()
        while (inputBuffer.hasRemaining()) inputBuffer.put(0)
        run()
        var ok = true
        for (i in outputBuffers.indices) {
            if (outputDataTypes[i] == DataType.FLOAT32) {
                val b = outputBuffers[i]
                b.rewind()
                val fb = b.asFloatBuffer()
                var checked = 0
                while (fb.hasRemaining() && checked < 256) { // sample, don't scan megabytes
                    val v = fb.get()
                    if (v.isNaN() || v.isInfinite()) { ok = false; break }
                    checked++
                }
                b.rewind()
                if (!ok) break
            }
        }
        ok
    } catch (t: Throwable) {
        Log.w(TAG, "warm-up threw", t)
        false
    }
}
