package io.droidbox.agent

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

// Camera2's luminance plane may have padding between rows, including no padding
// after the last row. Copy only visible pixels before releasing the camera buffer.
internal fun luminance(buffer: ByteBuffer, width: Int, height: Int, stride: Int): ByteArray {
    require(width > 0 && height > 0 && stride >= width && width.toLong() * height <= 2_100_000)
    require((height - 1L) * stride + width <= buffer.remaining())
    val start = buffer.position()
    val pixels = ByteArray(width * height)
    for (row in 0 until height) {
        buffer.position(start + row * stride)
        buffer.get(pixels, row * width, width)
    }
    return pixels
}

internal fun readQr(pixels: ByteArray, width: Int, height: Int): String? {
    val src = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
    val reader = QRCodeReader()
    val hints = mapOf(DecodeHintType.TRY_HARDER to true)
    for (image in listOf(src, src.invert())) {
        try {
            return reader.decode(BinaryBitmap(HybridBinarizer(image)), hints).text
        } catch (_: ReaderException) {
            // No decodable QR in this frame.
        }
    }
    return null
}
