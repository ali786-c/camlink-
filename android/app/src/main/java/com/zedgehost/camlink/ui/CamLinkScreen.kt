package com.zedgehost.camlink.ui

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.zedgehost.camlink.CamLinkEngine
import com.zedgehost.camlink.camera.CameraController

@Composable
fun CamLinkScreen(viewModel: CamLinkViewModel, onPermissionNeeded: () -> Unit) {
    val state by viewModel.state.collectAsState()
    val activity = LocalContext.current as? android.app.Activity
    // Keep-screen-on follows the toggle, applied to the Activity window.
    if (state.keepScreenOn) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
    ) {
        Text("CamLink", style = MaterialTheme.typography.headlineMedium)
        Text(
            if (state.isStreaming) "Streaming to Windows 11" else "Phone camera as a Windows 11 webcam",
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(12.dp))

        // Camera preview: tap = focus, pinch = zoom.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(360.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset -> viewModel.tapToFocus(offset.x, offset.y) }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        if (zoomChange != 1f) viewModel.zoomBy(zoomChange)
                    }
                }
        ) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).also { CamLinkEngine.attachPreview(it) }
                },
                modifier = Modifier.fillMaxSize()
            )
            if (!state.isStreaming) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Camera preview starts when streaming starts")
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { if (state.isStreaming) viewModel.stopStreaming() else viewModel.startStreaming() }
            ) {
                Icon(
                    if (state.isStreaming) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null
                )
                Text(if (state.isStreaming) "Stop streaming" else "Start streaming")
            }
            IconButton(onClick = { viewModel.switchCamera() }, enabled = state.isStreaming) {
                Icon(Icons.Filled.Cameraswitch, contentDescription = "Switch camera")
            }
            IconButton(onClick = { viewModel.toggleFlash() }, enabled = state.isStreaming) {
                Icon(
                    if (state.flashOn) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                    contentDescription = "Flash"
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Zoom: ${"%.1f".format(state.zoomRatio)}x (max ${"%.1f".format(state.maxZoomRatio)}x)")
        Slider(
            value = state.zoomRatio,
            onValueChange = { viewModel.setZoom(it) },
            valueRange = 1f..maxOf(1f, state.maxZoomRatio),
            enabled = state.isStreaming
        )

        Text("Resolution", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (res in CameraController.ALL_RESOLUTIONS) {
                OutlinedButton(
                    onClick = { viewModel.setResolution(res) },
                    enabled = state.isStreaming
                ) {
                    Text(if (res == state.resolution) "${res.label} ✓" else res.label)
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Keep screen on", modifier = Modifier.weight(1f))
            Switch(
                checked = state.keepScreenOn,
                onCheckedChange = { viewModel.setKeepScreenOn(it) }
            )
        }

        Spacer(Modifier.height(12.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Pairing", style = MaterialTheme.typography.titleMedium)
                if (state.isStreaming) {
                    Text("IP: ${state.ipAddress ?: "?"} : 19377")
                    Text("Token: ${state.token}")
                    Text("Clients connected: ${state.clientCount}")
                    Text("Camera: ${if (state.frontCamera) "Front" else "Back"}  •  ${state.resolution.label} 30fps")
                    val bitmap: Bitmap? = remember(state.pairingString) { viewModel.qrBitmap() }
                    if (bitmap != null) {
                        Spacer(Modifier.height(8.dp))
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "QR code to pair with the Windows app",
                            modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally)
                        )
                    }
                    Text(
                        state.pairingString ?: "",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { viewModel.copyPairingString() }) {
                        Text("Copy pairing string")
                    }
                    Text(
                        "Scan this QR in the CamLink Windows app, or open it with ffplay: " +
                            "ffplay tcp://${state.ipAddress}:19377",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text("Start streaming to show the QR code and IP address.")
                }
                if (state.error != null) {
                    Text("Error: ${state.error}", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPermissionNeeded) { Text("Re-check permissions") }
    }
}
