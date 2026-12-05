package com.zedgehost.camlink.camera

import android.content.Context
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * CameraX wrapper: preview + frame analysis.
 *
 * - Preview goes to the [PreviewView] in the UI.
 * - ImageAnalysis (STRATEGY_KEEP_ONLY_LATEST, 30 fps) converts each frame
 *   to NV12 and hands it to [onFrame] for the H.264 encoder.
 * - Front/back switch, flash toggle, pinch zoom, tap-to-focus, and
 *   resolution change (720p / 1080p) are all real CameraX calls; changing
 *   the camera or the resolution rebinds the use cases.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onFrame: (nv12: ByteArray, width: Int, height: Int, ptsUs: Long) -> Unit
) {
    data class Resolution(val width: Int, val height: Int, val label: String)

    companion object {
        val RES_720P = Resolution(1280, 720, "720p")
        val RES_1080P = Resolution(1920, 1080, "1080p")
        val RES_480P = Resolution(854, 480, "480p")
        val ALL_RESOLUTIONS = listOf(RES_480P, RES_720P, RES_1080P)

        private const val TAG = "CameraController"
    }

    var lensFacing: Int = CameraSelector.LENS_FACING_BACK
        private set
    var resolution: Resolution = RES_720P
        private set
    var flashOn: Boolean = false
        private set
    var zoomRatio: Float = 1f
        private set

    private var camera: Camera? = null
    private var previewView: PreviewView? = null
    private var previewUseCase: Preview? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val nv12Scratch = ThreadLocal<ByteArray>()

    fun attachPreview(view: PreviewView) {
        previewView = view
        // If the camera is already bound (service started before the UI),
        // point the existing Preview use case at this view now.
        previewUseCase?.surfaceProvider = view.surfaceProvider
    }

    fun start() = bind()

    fun stop() {
        try {
            ProcessCameraProvider.getInstance(context).get().unbindAll()
        } catch (e: Exception) {
            Log.e(TAG, "unbind failed", e)
        }
        camera = null
    }

    fun switchCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        flashOn = false
        bind()
    }

    fun setCameraFacing(front: Boolean) {
        val wanted = if (front) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        if (wanted != lensFacing) {
            lensFacing = wanted
            flashOn = false
            bind()
        }
    }

    fun toggleFlash(): Boolean {
        val camera = camera ?: return false
        if (!camera.cameraInfo.hasFlashUnit()) return false
        flashOn = !flashOn
        camera.cameraControl.enableTorch(flashOn)
        return flashOn
    }

    /** Returns false when there is no camera or no flash unit. */
    fun setFlash(on: Boolean): Boolean {
        val camera = camera ?: return false
        if (!camera.cameraInfo.hasFlashUnit()) return false
        flashOn = on
        camera.cameraControl.enableTorch(on)
        return true
    }

    fun setZoom(ratio: Float) {
        val camera = camera ?: return
        val state = camera.cameraInfo.zoomState.value ?: return
        zoomRatio = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        camera.cameraControl.setZoomRatio(zoomRatio)
    }

    fun zoomBy(factor: Float) = setZoom(zoomRatio * factor)

    fun maxZoomRatio(): Float = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f

    fun tapToFocus(x: Float, y: Float) {
        val camera = camera ?: return
        val view = previewView ?: return
        val factory = view.meteringPointFactory
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        camera.cameraControl.startFocusAndMetering(action)
    }

    /** Remote focus: x/y are normalised 0..1, converted to view pixels. */
    fun focusNormalized(x: Float, y: Float) {
        val view = previewView ?: return
        val w = view.width.takeIf { it > 0 } ?: return
        val h = view.height.takeIf { it > 0 } ?: return
        tapToFocus(x.coerceIn(0f, 1f) * w, y.coerceIn(0f, 1f) * h)
    }

    fun hasFlashUnit(): Boolean = camera?.cameraInfo?.hasFlashUnit() ?: false

    fun setResolution(resolution: Resolution) {
        if (resolution == this.resolution) return
        this.resolution = resolution
        bind()
    }

    private fun bind() {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                provider.unbindAll()
                val selector = CameraSelector.Builder()
                    .requireLensFacing(lensFacing)
                    .build()
                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(resolution.width, resolution.height),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .build()
                previewUseCase = preview
                previewView?.let { preview.surfaceProvider = it.surfaceProvider }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image ->
                    try {
                        val width = image.width
                        val height = image.height
                        val needed = width * height * 3 / 2
                        var scratch = nv12Scratch.get()
                        if (scratch == null || scratch.size < needed) {
                            scratch = ByteArray(needed)
                            nv12Scratch.set(scratch)
                        }
                        if (YuvConverter.toNv12(image.image!!, scratch)) {
                            // Copy: scratch is reused on the next frame.
                            onFrame(scratch.copyOf(needed), width, height, image.imageInfo.timestamp)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Frame conversion failed", e)
                    } finally {
                        image.close()
                    }
                }

                camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                zoomRatio = 1f
                if (flashOn) camera?.cameraControl?.enableTorch(true)
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun shutdown() {
        stop()
        analysisExecutor.shutdown()
    }
}
