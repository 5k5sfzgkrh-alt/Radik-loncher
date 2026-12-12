package com.lighttv.launcher

import android.content.Context
import android.content.Intent
import livekit.org.webrtc.*
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-demand local WebRTC screen sender.
 * Screen capture is created only after the user grants Android's MediaProjection consent.
 * WebRTC's default encoder factory prefers hardware codecs; software fallback is disabled.
 */
class RadikWebRtcStreamer(private val context: Context) {
    companion object {
        private val nativeInitLock = Any()
        @Volatile private var nativeInitialized = false
    }
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    @Volatile private var projectionGranted = false
    private var capturer: RadikScreenCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var peer: PeerConnection? = null
    @Volatile private var captureStarted = false
    @Volatile private var initialized = false
    @Volatile private var lastError = "Требуется разрешение на захват экрана"

    @Synchronized
    fun startProjection(resultCode: Int, data: Intent): Boolean {
        return try {
            stopPeerLocked()
            stopCaptureLocked()
            if (initialized && !projectionGranted) {
                try { capturer?.dispose() } catch (_: Exception) {}
                capturer = RadikScreenCapturer(context, data) {
                    captureStarted = false
                    projectionGranted = false
                    lastError = "Система остановила захват экрана"
                    RadikControlService.updateScreenCaptureReady(false)
                }
                capturer!!.initialize(textureHelper!!, context, source!!.capturerObserver)
            } else if (!initialized) {
                // Do not call getMediaProjection() here: the capturer consumes
                // the one-time Android consent token itself on Android 14.
                permissionData = data
                initializeLocked()
            }
            projectionGranted = true
            lastError = ""
            true
        } catch (e: Exception) {
            fail("MediaProjection: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun initializeLocked() {
        if (!nativeInitialized) {
            synchronized(nativeInitLock) {
                if (!nativeInitialized) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                            .createInitializationOptions()
                    )
                    nativeInitialized = true
                }
            }
        }
        val rootEgl = EglBase.create()
        egl = rootEgl
        val encoderFactory = DefaultVideoEncoderFactory(rootEgl.eglBaseContext, false, false)
        val decoderFactory = DefaultVideoDecoderFactory(rootEgl.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        val permission = permissionData ?: throw IllegalStateException("Нет данных разрешения")
        capturer = RadikScreenCapturer(context, permission) {
            captureStarted = false
            projectionGranted = false
            lastError = "Система остановила захват экрана"
            RadikControlService.updateScreenCaptureReady(false)
        }
        textureHelper = SurfaceTextureHelper.create("RadikWebRtcCapture", rootEgl.eglBaseContext)
        source = factory!!.createVideoSource(true)
        source!!.adaptOutputFormat(1280, 720, 20)
        capturer!!.initialize(textureHelper!!, context, source!!.capturerObserver)
        track = factory!!.createVideoTrack("radik-screen-track", source!!)
        initialized = true
    }

    @Volatile private var permissionData: Intent? = null

    @Synchronized
    fun acceptProjection(resultCode: Int, data: Intent): Boolean {
        if (projectionGranted && initialized) return true
        permissionData = data
        return startProjection(resultCode, data)
    }

    @Synchronized
    fun createAnswer(offerSdp: String): JSONObject {
        if (!projectionGranted || !initialized) return error("Сначала разреши захват экрана на телевизоре")
        if (offerSdp.length !in 20..200_000) return error("Некорректное SDP-предложение")
        return try {
            stopPeerLocked()
            if (!captureStarted) {
                try {
                    val activeCapturer = capturer ?: throw IllegalStateException("Screen capturer is missing")
                    activeCapturer.startCapture(1280, 720, 20)
                    captureStarted = true
                } catch (captureError: Exception) {
                    projectionGranted = false
                    captureStarted = false
                    lastError = "MediaProjection grant expired: " + (captureError.message ?: captureError.javaClass.simpleName)
                    RadikControlService.updateScreenCaptureReady(false)
                    try { capturer?.dispose() } catch (_: Exception) {}
                    capturer = null
                    return error(lastError)
                }
            }
            val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            }
            val observer = object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(candidate: IceCandidate?) {}
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(channel: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {}
                override fun onStandardizedIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
                override fun onTrack(transceiver: RtpTransceiver?) {}
            }
            val pc = factory!!.createPeerConnection(configuration, observer)
                ?: return error("Не удалось создать WebRTC-соединение")
            peer = pc
            val sender = pc.addTrack(track!!, listOf("radik-screen-stream"))
                ?: return error("Не удалось добавить видеодорожку")
            val senderParameters = sender.parameters
            senderParameters.encodings.forEach { encoding ->
                encoding.maxBitrateBps = 700_000
                encoding.maxFramerate = 20
            }
            sender.setParameters(senderParameters)
            val remoteSet = CountDownLatch(1)
            val remoteError = AtomicReference<String?>(null)
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {}
                override fun onSetSuccess() { remoteSet.countDown() }
                override fun onCreateFailure(message: String?) { remoteError.set(message); remoteSet.countDown() }
                override fun onSetFailure(message: String?) { remoteError.set(message); remoteSet.countDown() }
            }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            if (!remoteSet.await(5, TimeUnit.SECONDS)) return error("Тайм-аут установки SDP offer")
            remoteError.get()?.let { return error("SDP offer: $it") }

            val answerLatch = CountDownLatch(1)
            val answerRef = AtomicReference<SessionDescription?>(null)
            val createError = AtomicReference<String?>(null)
            pc.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) { answerRef.set(desc); answerLatch.countDown() }
                override fun onSetSuccess() {}
                override fun onCreateFailure(message: String?) { createError.set(message); answerLatch.countDown() }
                override fun onSetFailure(message: String?) {}
            }, MediaConstraints())
            if (!answerLatch.await(5, TimeUnit.SECONDS)) return error("Тайм-аут создания SDP answer")
            createError.get()?.let { return error("SDP answer: $it") }
            val answer = answerRef.get() ?: return error("WebRTC не вернул SDP answer")
            val localSet = CountDownLatch(1)
            val localError = AtomicReference<String?>(null)
            pc.setLocalDescription(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {}
                override fun onSetSuccess() { localSet.countDown() }
                override fun onCreateFailure(message: String?) { localError.set(message); localSet.countDown() }
                override fun onSetFailure(message: String?) { localError.set(message); localSet.countDown() }
            }, answer)
            if (!localSet.await(5, TimeUnit.SECONDS)) return error("Тайм-аут установки SDP answer")
            localError.get()?.let { return error("Local SDP: $it") }
            // Host ICE candidates are gathered asynchronously; allow a short bounded window.
            val deadline = System.currentTimeMillis() + 1800L
            while (System.currentTimeMillis() < deadline &&
                pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) {
                Thread.sleep(40)
            }
            val local = pc.localDescription ?: answer
            JSONObject().put("ok", true).put("type", local.type.canonicalForm()).put("sdp", local.description)
                .put("codecPreference", "H.264").put("width", 1280).put("height", 720).put("fps", 20)
        } catch (e: Exception) {
            error("WebRTC: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    @Synchronized
    fun stopPeer() {
        stopPeerLocked()
        stopCaptureLocked()
    }

    private fun stopPeerLocked() {
        try { peer?.close() } catch (_: Exception) {}
        try { peer?.dispose() } catch (_: Exception) {}
        peer = null
    }

    private fun stopCaptureLocked() {
        if (captureStarted) {
            try { capturer?.stopCapture() } catch (_: Exception) {}
            captureStarted = false
        }
    }

    @Synchronized
    fun dispose() {
        stopPeerLocked()
        stopCaptureLocked()
        try { capturer?.dispose() } catch (_: Exception) {}
        try { source?.dispose() } catch (_: Exception) {}
        try { track?.dispose() } catch (_: Exception) {}
        try { textureHelper?.dispose() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { egl?.release() } catch (_: Exception) {}
        egl = null
        capturer = null; source = null; track = null; textureHelper = null
        factory = null; initialized = false; projectionGranted = false; permissionData = null
    }

    private fun fail(message: String): Boolean { lastError = message; return false }
    private fun error(message: String) = JSONObject().put("ok", false).put("message", message)
}
