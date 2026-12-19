package com.phantom.auth

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR-code rendering for pairing (ZXing core, pure Java).
 *
 * The payload is the dashboard URL with the pairing code as a query
 * parameter, e.g. `http://100.100.100.100:8081/?pair=123456` — scanning
 * it on any device with a camera opens the dashboard with the code
 * pre-filled. The same code is shown as readable digits for typing.
 */
object QrCode {

    /**
     * Renders [payload] as a square black-on-white QR bitmap, or null
     * when the payload cannot be encoded (too long, unsupported chars).
     */
    fun generateBitmap(payload: String, sizePx: Int = 512): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 1,
            )
            val matrix = MultiFormatWriter().encode(
                payload,
                BarcodeFormat.QR_CODE,
                sizePx,
                sizePx,
                hints,
            )
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                for (x in 0 until sizePx) {
                    pixels[y * sizePx + x] =
                        if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }
}
