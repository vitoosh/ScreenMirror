package com.drumcam.app

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * YUV_420_888 -> NV21 -> JPEG. Dipanggil hanya dari satu thread (analyzer),
 * jadi buffer boleh dipakai ulang.
 */
object YuvJpeg {
    private var nv21: ByteArray? = null
    private val out = ByteArrayOutputStream(256 * 1024)

    fun toJpeg(image: ImageProxy, quality: Int): ByteArray {
        val w = image.width and 1.inv()   // NV21 butuh dimensi genap
        val h = image.height and 1.inv()
        val size = w * h * 3 / 2
        val buf = nv21?.takeIf { it.size == size } ?: ByteArray(size).also { nv21 = it }

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // --- Y ---
        val yBuf = yPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        var pos = 0
        if (yPix == 1) {
            for (row in 0 until h) {
                yBuf.position(row * yRow)
                yBuf.get(buf, pos, w)
                pos += w
            }
        } else {
            for (row in 0 until h) {
                val base = row * yRow
                for (col in 0 until w) buf[pos++] = yBuf.get(base + col * yPix)
            }
        }

        // --- VU interleaved (NV21) ---
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRow = uPlane.rowStride
        val vRow = vPlane.rowStride
        val uPix = uPlane.pixelStride
        val vPix = vPlane.pixelStride
        val ch = h / 2
        val cw = w / 2
        for (row in 0 until ch) {
            val uBase = row * uRow
            val vBase = row * vRow
            for (col in 0 until cw) {
                buf[pos++] = vBuf.get(vBase + col * vPix)
                buf[pos++] = uBuf.get(uBase + col * uPix)
            }
        }

        out.reset()
        YuvImage(buf, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }
}
