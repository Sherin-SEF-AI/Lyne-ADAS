package com.lyne.adas.l1.perf

/** How fast we are going, which sets how often the models run. */
enum class Pace { STOPPED, SLOW, MOVING }

/**
 * Speed-aware duty cycle. Running the object and drivable-area models flat out all the time is what
 * heats a mid-range phone; most of a city drive is spent stopped or crawling, where far fewer frames
 * carry the same information. Pure Kotlin (JVM-testable).
 *
 *  - stopped (below ~2 km/h for [STOPPED_HOLD_MS]): objects 4x/s, drivable area every 2 s
 *  - crawling (below ~15 km/h): objects 10x/s, drivable area every 0.8 s
 *  - moving, or speed unknown: objects at the tier's target rate, drivable area every 0.4 s
 */
class DutyCycle(private val targetFps: Int) {
    var pace = Pace.MOVING
        private set
    private var stoppedSinceMs = -1L

    /** Ego speed in m/s (NaN = unknown). */
    fun update(mps: Float, nowMs: Long): Pace {
        pace = when {
            mps.isNaN() -> { stoppedSinceMs = -1L; Pace.MOVING }
            mps < STOPPED_MPS -> {
                if (stoppedSinceMs < 0L) stoppedSinceMs = nowMs
                if (nowMs - stoppedSinceMs >= STOPPED_HOLD_MS) Pace.STOPPED else Pace.SLOW
            }
            else -> { stoppedSinceMs = -1L; if (mps < SLOW_MPS) Pace.SLOW else Pace.MOVING }
        }
        return pace
    }

    /** Minimum gap between object frames. */
    fun objIntervalMs(): Long = when (pace) {
        Pace.STOPPED -> STOPPED_OBJ_INTERVAL_MS
        Pace.SLOW -> SLOW_OBJ_INTERVAL_MS
        Pace.MOVING -> 1000L / targetFps.coerceAtLeast(1)
    }

    /** Minimum gap between drivable-area segmentations. */
    fun segIntervalMs(): Long = when (pace) {
        Pace.STOPPED -> STOPPED_SEG_INTERVAL_MS
        Pace.SLOW -> SLOW_SEG_INTERVAL_MS
        Pace.MOVING -> MOVING_SEG_INTERVAL_MS
    }

    companion object {
        const val STOPPED_MPS = 0.6f
        const val STOPPED_HOLD_MS = 3_000L
        /** Same threshold as the slow-traffic warning rules. */
        const val SLOW_MPS = 4.2f
        const val STOPPED_OBJ_INTERVAL_MS = 250L  // enough to see someone step in front
        const val SLOW_OBJ_INTERVAL_MS = 100L
        // Drivable area only shapes the (smoothed) road overlay; a few updates a second is plenty.
        const val MOVING_SEG_INTERVAL_MS = 400L
        const val SLOW_SEG_INTERVAL_MS = 800L
        const val STOPPED_SEG_INTERVAL_MS = 2_000L
    }
}
