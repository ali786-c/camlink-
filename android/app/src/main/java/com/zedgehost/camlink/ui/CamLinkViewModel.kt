package com.zedgehost.camlink.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import com.zedgehost.camlink.CamLinkEngine
import com.zedgehost.camlink.camera.CameraController
import com.zedgehost.camlink.qr.QrCode
import com.zedgehost.camlink.qr.toBitmap
import com.zedgehost.camlink.service.StreamService

class CamLinkViewModel(application: Application) : AndroidViewModel(application) {
    val state = CamLinkEngine.state

    fun startStreaming() {
        val context = getApplication<Application>()
        val intent = Intent(context, StreamService::class.java).apply { action = StreamService.ACTION_START }
        context.startForegroundService(intent)
    }

    fun stopStreaming() {
        val context = getApplication<Application>()
        val intent = Intent(context, StreamService::class.java).apply { action = StreamService.ACTION_STOP }
        context.startService(intent)
        CamLinkEngine.stop()
    }

    fun switchCamera() = CamLinkEngine.switchCamera()
    fun toggleFlash() = CamLinkEngine.toggleFlash()
    fun setZoom(ratio: Float) = CamLinkEngine.setZoom(ratio)
    fun zoomBy(factor: Float) = CamLinkEngine.zoomBy(factor)
    fun tapToFocus(x: Float, y: Float) = CamLinkEngine.tapToFocus(x, y)
    fun setResolution(resolution: CameraController.Resolution) = CamLinkEngine.setResolution(resolution)
    fun setKeepScreenOn(on: Boolean) = CamLinkEngine.setKeepScreenOn(on)

    /** QR bitmap for the current pairing string, or null when not streaming. */
    fun qrBitmap(): Bitmap? {
        val pairing = state.value.pairingString ?: return null
        return try {
            QrCode.encodeText(pairing).toBitmap(scale = 8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun copyPairingString() {
        val pairing = state.value.pairingString ?: return
        val clipboard = getApplication<Application>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("CamLink pairing", pairing))
    }
}
