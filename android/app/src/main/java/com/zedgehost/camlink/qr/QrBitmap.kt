package com.zedgehost.camlink.qr

import android.graphics.Bitmap

/** Renders a [QrCode] to a black-on-white Bitmap with a 4-module quiet zone. */
fun QrCode.toBitmap(scale: Int = 8): Bitmap {
    val quietZone = 4
    val modulesWithQuiet = size + quietZone * 2
    val pixels = modulesWithQuiet * scale
    val bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
    for (y in 0 until pixels) {
        for (x in 0 until pixels) {
            val moduleX = x / scale - quietZone
            val moduleY = y / scale - quietZone
            val dark = moduleX in 0 until size && moduleY in 0 until size && getModule(moduleX, moduleY)
            bitmap.setPixel(x, y, if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        }
    }
    return bitmap
}
