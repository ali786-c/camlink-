package com.zedgehost.camlink

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.zedgehost.camlink.camera.CameraController
import com.zedgehost.camlink.discovery.MdnsAdvertiser
import com.zedgehost.camlink.discovery.Pairing
import com.zedgehost.camlink.encode.H264Encoder
import com.zedgehost.camlink.stream.ControlCommand
import com.zedgehost.camlink.stream.StreamServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single owner of the whole streaming pipeline, shared by the Activity
 * (UI) and the foreground service (keeps streaming alive in background).
 *
 * Pipeline: CameraX -> NV12 -> MediaCodec H.264 -> StreamServer (TCP 19377).
 * The engine is itself a LifecycleOwner so CameraX can stay bound while
 * the Activity is in the background - the service drives this lifecycle,
 * not the Activity.
 */
object CamLinkEngine : LifecycleOwner {
    data class State(
        val isStreaming: Boolean = false,
        val ipAddress: String? = null,
        val pairingString: String? = null,
        val token: String = Pairing.token,
        val clientCount: Int = 0,
        val resolution: CameraController.Resolution = CameraController.RES_720P,
        val frontCamera: Boolean = false,
        val flashOn: Boolean = false,
        val zoomRatio: Float = 1f,
        val maxZoomRatio: Float = 1f,
        val keepScreenOn: Boolean = true,
        val error: String? = null
    )

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var camera: CameraController? = null
    private var encoder: H264Encoder? = null
    private var server: StreamServer? = null
    private var mdns: MdnsAdvertiser? = null
    private var previewView: PreviewView? = null
    private var appContext: Context? = null

    @Synchronized
    fun start(context: Context) {
        if (_state.value.isStreaming) return
        appContext = context.applicationContext
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        val ip = Pairing.localIpAddress(context)
        _state.update {
            it.copy(isStreaming = true, ipAddress = ip, pairingString = ip?.let(Pairing::pairingString), error = null)
        }
        try {
            startEncoder()
            startCamera(context)
            startServer(context)
            mdns = MdnsAdvertiser(context).also { it.start(Pairing.PORT, Pairing.token) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start streaming", e)
            _state.update { it.copy(error = e.message, isStreaming = false) }
            stopInternal()
        }
    }

    private fun startEncoder() {
        val res = _state.value.resolution
        val bitrate = when (res) {
            CameraController.RES_480P -> 2_000_000
            CameraController.RES_720P -> 4_000_000
            CameraController.RES_1080P -> 8_000_000
            else -> 4_000_000
        }
        encoder = H264Encoder(
            width = res.width,
            height = res.height,
            bitrateBps = bitrate,
            frameRate = 30,
            onSpsPps = { config -> server?.sendSpsPps(config) },
            onFrame = { frame, _, _ -> server?.broadcastFrame(frame) }
        ).also { it.start() }
    }

    private fun startCamera(context: Context) {
        val controller = CameraController(context, this) { nv12, _, _, ptsUs ->
            encoder?.encodeFrame(nv12, ptsUs)
        }
        camera = controller
        previewView?.let { controller.attachPreview(it) }
        controller.setResolution(_state.value.resolution)
        if (_state.value.frontCamera) controller.setCameraFacing(true)
        controller.start()
        _state.update { it.copy(maxZoomRatio = controller.maxZoomRatio()) }
    }

    private fun startServer(context: Context) {
        server = StreamServer(
            port = Pairing.PORT,
            token = Pairing.token,
            onControlCommand = ::handleControlCommand,
            onClientCountChanged = { count -> _state.update { it.copy(clientCount = count) } },
            helloJson = {
                ControlCommand.helloCmd(
                    model = Build.MODEL ?: "Android",
                    maxZoom = _state.value.maxZoomRatio,
                    hasFlash = camera?.hasFlashUnit() ?: false,
                    width = _state.value.resolution.width,
                    height = _state.value.resolution.height,
                    fps = 30
                )
            }
        ).also { it.start() }
    }

    /** Control commands arrive from the Windows client on TCP 19377. Returns a JSON reply. */
    private fun handleControlCommand(command: ControlCommand): String {
        return when (command) {
            is ControlCommand.Keyframe -> {
                encoder?.requestKeyFrame()
                ControlCommand.ok("keyframe")
            }
            is ControlCommand.SwitchCamera -> {
                setFrontCamera(command.front)
                ControlCommand.ok("switch_camera")
            }
            is ControlCommand.Flash -> {
                setFlash(command.on)
                ControlCommand.ok("flash")
            }
            is ControlCommand.Zoom -> {
                setZoom(command.ratio)
                ControlCommand.ok("zoom")
            }
            is ControlCommand.Focus -> {
                camera?.focusNormalized(command.x, command.y)
                ControlCommand.ok("focus")
            }
            is ControlCommand.Resolution -> {
                val res = CameraController.ALL_RESOLUTIONS.firstOrNull {
                    it.width == command.width && it.height == command.height
                } ?: return ControlCommand.error("unsupported resolution ${command.width}x${command.height}")
                setResolution(res)
                // setResolution() restarts the encoder at the resolution's
                // default bitrate; apply the requested bitrate after it.
                command.bitrateKbps?.let { encoder?.setBitrate(it * 1000) }
                ControlCommand.ok("resolution")
            }
            is ControlCommand.Bitrate -> {
                encoder?.setBitrate(command.bps)
                ControlCommand.ok("bitrate")
            }
            is ControlCommand.AudioMute -> {
                // No mic transport in v1 (Phase 2), so there is nothing to
                // mute yet - acknowledge so the Windows client stays in sync.
                Log.i(TAG, "audio_mute=${command.muted} (no audio stream in v1)")
                ControlCommand.ok("audio_mute")
            }
            is ControlCommand.Ping -> ControlCommand.pong()
        }
    }

    fun attachPreview(view: PreviewView) {
        previewView = view
        camera?.attachPreview(view)
    }

    fun switchCamera() = setFrontCamera(!_state.value.frontCamera)

    fun setFrontCamera(front: Boolean) {
        _state.update { it.copy(frontCamera = front, flashOn = false) }
        camera?.setCameraFacing(front)
    }

    fun toggleFlash() = setFlash(!_state.value.flashOn)

    fun setFlash(on: Boolean) {
        val applied = camera?.setFlash(on) ?: false
        _state.update { it.copy(flashOn = applied) }
    }

    fun setZoom(ratio: Float) {
        camera?.setZoom(ratio)
        _state.update { it.copy(zoomRatio = ratio, maxZoomRatio = camera?.maxZoomRatio() ?: 1f) }
    }

    fun zoomBy(factor: Float) {
        val current = _state.value.zoomRatio
        setZoom(current * factor)
    }

    fun tapToFocus(x: Float, y: Float) {
        camera?.tapToFocus(x, y)
    }

    @Synchronized
    fun setResolution(resolution: CameraController.Resolution) {
        val wasStreaming = _state.value.isStreaming
        _state.update { it.copy(resolution = resolution) }
        if (!wasStreaming) return
        // Encoder output size must match the camera size: restart both.
        encoder?.stop()
        startEncoder()
        encoder?.currentSpsPps()?.let { server?.sendSpsPps(it) }
        camera?.setResolution(resolution)
        encoder?.requestKeyFrame()
    }

    fun setKeepScreenOn(on: Boolean) {
        _state.update { it.copy(keepScreenOn = on) }
    }

    @Synchronized
    fun stop() {
        stopInternal()
        _state.update {
            it.copy(isStreaming = false, clientCount = 0, ipAddress = null, pairingString = null)
        }
    }

    private fun stopInternal() {
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        mdns?.stop(); mdns = null
        server?.stop(); server = null
        encoder?.stop(); encoder = null
        camera?.shutdown(); camera = null
    }

    // Note: no companion object here - a Kotlin `object` cannot have one.
    private const val TAG = "CamLinkEngine"
}
