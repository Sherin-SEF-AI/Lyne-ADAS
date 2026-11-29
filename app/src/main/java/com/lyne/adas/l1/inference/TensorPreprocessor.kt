package com.lyne.adas.l1.inference

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.tensorflow.lite.DataType
import java.nio.ByteBuffer

/**
 * Converts the camera [CameraFrame] bitmap into a model's input tensor with ZERO per-frame
 * allocation: a single scaled bitmap, pixel int[] and Canvas are created once and reused.
 * Honors the input tensor dtype and INT8/UINT8 quantization params.
 *
 * Assumes NHWC layout [1,H,W,3], RGB channel order, and (for float/int8) a [0,1] normalized
 * pixel model. See models/README.md — match your export to this contract.
 */
class TensorPreprocessor(
    inputShape: IntArray,
    private val dataType: DataType,
    private val scale: Float,
    private val zeroPoint: Int,
) {
    // inputShape = [1, H, W, C]
    private val h = inputShape[1]
    private val w = inputShape[2]
    private val pixels = IntArray(w * h)
    private val scaled = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(scaled)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstRect = Rect(0, 0, w, h)
    private val srcRect = Rect()

    val inputWidth get() = w
    val inputHeight get() = h

    /** Mean luminance (0..1) of the last filled image, from a sparse ~32x32 grid (cheap). */
    var meanLuma: Float = Float.NaN; private set

    fun fill(src: Bitmap, dst: ByteBuffer) = fillRegion(src, 0, 0, src.width, src.height, dst)

    /** Like [fill] but only the given pixel sub-rectangle of [src] is scaled into the input tensor. */
    fun fillRegion(src: Bitmap, left: Int, top: Int, right: Int, bottom: Int, dst: ByteBuffer) {
        srcRect.set(left, top, right, bottom)
        canvas.drawBitmap(src, srcRect, dstRect, paint)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        meanLuma = Luma.sparseMean(pixels, w, h)
        dst.rewind()
        // Per-channel lookup tables and one bulk copy: the per-value put/divide/round this replaced
        // cost more CPU than the model itself on mid-range phones.
        if (dataType == DataType.FLOAT32) {
            val f = floatOut!!
            var i = 0; var o = 0
            while (i < pixels.size) {
                val p = pixels[i]
                f[o] = floatLut[(p shr 16) and 0xFF]; f[o + 1] = floatLut[(p shr 8) and 0xFF]; f[o + 2] = floatLut[p and 0xFF]
                i++; o += 3
            }
            dst.asFloatBuffer().put(f)
        } else {
            val bOut = byteOut!!
            var i = 0; var o = 0
            while (i < pixels.size) {
                val p = pixels[i]
                bOut[o] = byteLut[(p shr 16) and 0xFF]; bOut[o + 1] = byteLut[(p shr 8) and 0xFF]; bOut[o + 2] = byteLut[p and 0xFF]
                i++; o += 3
            }
            dst.put(bOut)
        }
        dst.rewind()
    }

    private val floatLut = FloatArray(256) { it / 255f }
    /** UINT8: raw value; INT8 (or other quantized): q = round(norm/scale + zeroPoint). */
    private val byteLut = ByteArray(256) { v ->
        if (dataType == DataType.UINT8) v.toByte()
        else quantize(v / 255f, if (scale == 0f) 1f / 255f else scale)
    }
    private val floatOut = if (dataType == DataType.FLOAT32) FloatArray(w * h * 3) else null
    private val byteOut = if (dataType == DataType.FLOAT32) null else ByteArray(w * h * 3)

    private fun quantize(norm: Float, s: Float): Byte {
        val q = Math.round(norm / s) + zeroPoint
        return q.coerceIn(-128, 127).toByte()
    }
}
