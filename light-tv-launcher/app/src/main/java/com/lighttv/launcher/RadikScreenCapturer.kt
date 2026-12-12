package com.lighttv.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Surface
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoSink
import livekit.org.webrtc.VideoFrame

/**
 * MediaProjection-backed capture which can pause/resume without consuming the
 * Android 14 one-time consent token a second time. While paused, the VirtualDisplay
 * is retained but its Surface is detached, so no frames are produced.
 */
internal class RadikScreenCapturer(
    private val context: Context,
    private val permissionData: Intent,
    private val onProjectionStopped: () -> Unit
) : VideoCapturer, VideoSink {
    private var textureHelper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 1280
    private var height = 720
    private var started = false
    private var disposed = false
    private var projectionAttempted = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            synchronized(this@RadikScreenCapturer) {
                if (started) observer?.onCapturerStopped()
                started = false
                virtualDisplay = null
                onProjectionStopped()
            }
        }
    }

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver
    ) {
        check(!disposed) { "Capturer is disposed" }
        textureHelper = surfaceTextureHelper
        observer = capturerObserver
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        check(!disposed) { "Capturer is disposed" }
        val helper = textureHelper ?: throw IllegalStateException("SurfaceTextureHelper is missing")
        val sink = observer ?: throw IllegalStateException("CapturerObserver is missing")
        this.width = width.coerceAtLeast(320)
        this.height = height.coerceAtLeast(180)
        helper.setTextureSize(this.width, this.height)

        if (projection == null) {
            check(!projectionAttempted) { "MediaProjection token already consumed; request fresh system consent" }
            projectionAttempted = true
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(Activity.RESULT_OK, permissionData)
                ?: throw IllegalStateException("Android did not create MediaProjection")
            projection!!.registerCallback(projectionCallback, helper.handler)
        }

        val outputSurface = surface ?: Surface(helper.surfaceTexture).also { surface = it }
        val display = virtualDisplay
        if (display == null) {
            virtualDisplay = projection!!.createVirtualDisplay(
                "RadikRemoteScreen",
                this.width,
                this.height,
                context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                outputSurface,
                null,
                helper.handler
            ) ?: throw IllegalStateException("Android did not create VirtualDisplay")
        } else {
            display.resize(this.width, this.height, context.resources.displayMetrics.densityDpi)
            display.setSurface(outputSurface)
        }
        started = true
        sink.onCapturerStarted(true)
        helper.startListening(this)
    }

    @Synchronized
    override fun stopCapture() {
        if (!started) return
        val helper = textureHelper
        try { helper?.stopListening() } catch (_: Exception) {}
        try { virtualDisplay?.setSurface(null) } catch (_: Exception) {}
        started = false
        observer?.onCapturerStopped()
        // Keep MediaProjection and its single VirtualDisplay alive for a later resume.
    }

    @Synchronized
    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (disposed) return
        this.width = width.coerceAtLeast(320)
        this.height = height.coerceAtLeast(180)
        textureHelper?.setTextureSize(this.width, this.height)
        if (started) {
            virtualDisplay?.resize(this.width, this.height, context.resources.displayMetrics.densityDpi)
        }
    }

    @Synchronized
    override fun dispose() {
        if (disposed) return
        stopCapture()
        disposed = true
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (_: Exception) {}
        projection = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
    }

    override fun isScreencast(): Boolean = true

    override fun onFrame(frame: VideoFrame) {
        observer?.onFrameCaptured(frame)
    }
}
