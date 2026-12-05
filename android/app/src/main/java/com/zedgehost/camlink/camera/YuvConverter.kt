package com.zedgehost.camlink.camera

import android.media.Image

/**
 * Converts a CameraX YUV_420_888 [Image] to a single NV12 (YUV420SemiPlanar)
 * byte array, which is what the MediaCodec H.264 encoder is configured for.
 * Handles arbitrary row strides and pixel strides on the U/V planes.
 */
object YuvConverter {
    fun toNv12(image: Image, out: ByteArray): Boolean {
        val width = image.width
        val height = image.height
        val ySize = width * height
        if (out.size < ySize + ySize / 2) return false
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        // Y plane: copy row by row (rowStride may be > width).
        val yRowStride = yPlane.rowStride
        if (yRowStride == width) {
            yBuffer.get(out, 0, ySize)
        } else {
            var dest = 0
            for (row in 0 until height) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(out, dest, width)
                dest += width
            }
        }

        // UV planes: NV12 interleaves U then V per 2x2 block. U and V planes
        // are each width/2 x height/2; pixelStride is usually 1 or 2.
        val uvWidth = width / 2
        val uvHeight = height / 2
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        var dest = ySize
        for (row in 0 until uvHeight) {
            for (col in 0 until uvWidth) {
                val uIndex = row * uRowStride + col * uPixelStride
                val vIndex = row * vRowStride + col * vPixelStride
                out[dest++] = uBuffer.get(uIndex)
                out[dest++] = vBuffer.get(vIndex)
            }
        }
        return true
    }
}
