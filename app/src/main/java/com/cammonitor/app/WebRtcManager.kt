package com.cammonitor.app

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.view.Surface
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class WebRtcManager(
    private val context: Context,
    private val callback: Callback
) {
    interface Callback {
        fun onAnswerCreated(viewerId: String, sdp: String)
        fun onLocalIceCandidate(viewerId: String, candidate: IceCandidate)
        fun onStreamStateChanged(streaming: Boolean)
        fun getBatteryInfo(): Pair<Int, Boolean>
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private var peerConnection: PeerConnection? = null
    private var controlChannel: DataChannel? = null
    private var activeViewerId: String? = null
    private var isRemoteDescriptionSet = false
    private val pendingIceCandidates = mutableListOf<IceCandidate>()

    private var isFrontCamera = false
    private var isFlashOn = false
    private var currentWidth = 1280
    private var currentHeight = 720
    private var currentFps = 20

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (controlChannel?.state() == DataChannel.State.OPEN) {
                sendTelemetry()
                mainHandler.postDelayed(this, 15_000L)
            }
        }
    }

    fun initialize() {
        executor.execute {
            if (factory != null) return@execute
            val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
            PeerConnectionFactory.initialize(initOptions)

            eglBase = EglBase.create()
            val eglContext = eglBase!!.eglBaseContext
            val adm = JavaAudioDeviceModule.builder(context).createAudioDeviceModule()

            factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglContext))
                .createPeerConnectionFactory()

            Log.d(TAG, "PeerConnectionFactory inicializada")
            ensureMediaStartedLocked()
            Log.d(TAG, "Câmera aquecida: video=${videoTrack != null} audio=${audioTrack != null}")
        }
    }

    fun handleOffer(viewerId: String, offerSdp: String) {
        executor.execute {
            try {
                closeActiveConnectionLocked()
                activeViewerId = viewerId
                isRemoteDescriptionSet = false
                pendingIceCandidates.clear()

                ensureMediaStartedLocked()
                val pc = createPeerConnectionLocked(viewerId) ?: run {
                    Log.e(TAG, "PeerConnection não criada — factory ainda nula")
                    return@execute
                }
                peerConnection = pc
                // Tracks precisam existir ANTES do setRemoteDescription,
                // senão o answer sai sem vídeo/áudio.
                attachLocalTracksLocked(pc)

                val remoteSdp = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
                pc.setRemoteDescription(object : SimpleSdpObserver("setRemoteDescription") {
                    override fun onSetSuccess() {
                        executor.execute {
                            isRemoteDescriptionSet = true
                            flushPendingCandidatesLocked()
                            createAnswerLocked(pc, viewerId)
                        }
                    }
                }, remoteSdp)
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao processar offer WebRTC", e)
            }
        }
    }

    fun addRemoteIceCandidate(viewerId: String, candidateJson: JSONObject) {
        executor.execute {
            if (viewerId != activeViewerId) return@execute
            try {
                val candidate = IceCandidate(
                    candidateJson.optString("sdpMid", ""),
                    candidateJson.optInt("sdpMLineIndex", 0),
                    candidateJson.getString("candidate")
                )
                if (isRemoteDescriptionSet && peerConnection != null) {
                    peerConnection?.addIceCandidate(candidate)
                } else {
                    pendingIceCandidates.add(candidate)
                }
            } catch (e: Exception) {
                Log.w(TAG, "ICE candidate inválido ignorado", e)
            }
        }
    }

    private fun flushPendingCandidatesLocked() {
        val pc = peerConnection ?: return
        pendingIceCandidates.forEach { pc.addIceCandidate(it) }
        pendingIceCandidates.clear()
    }

    private fun attachLocalTracksLocked(pc: PeerConnection) {
        videoTrack?.let { pc.addTrack(it, listOf("camStream")) }
        audioTrack?.let { pc.addTrack(it, listOf("camStream")) }
    }

    private fun createAnswerLocked(pc: PeerConnection, viewerId: String) {
        val constraints = MediaConstraints()
        pc.createAnswer(object : SimpleSdpObserver("createAnswer") {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                executor.execute {
                    pc.setLocalDescription(object : SimpleSdpObserver("setLocalDescription") {
                        override fun onSetSuccess() {
                            callback.onAnswerCreated(viewerId, sdp.description)
                        }
                    }, sdp)
                }
            }
        }, constraints)
    }

    private fun createPeerConnectionLocked(viewerId: String): PeerConnection? {
        val pcFactory = factory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("stun:openrelay.metered.ca:80").createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        return pcFactory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE state: $newState")
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        callback.onStreamStateChanged(true)
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        executor.execute {
                            if (activeViewerId == viewerId) {
                                closeActiveConnectionLocked()
                                callback.onStreamStateChanged(false)
                            }
                        }
                    }
                    else -> Unit
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null) {
                    callback.onLocalIceCandidate(viewerId, candidate)
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit

            override fun onDataChannel(dataChannel: DataChannel?) {
                if (dataChannel == null) return
                Log.d(TAG, "DataChannel recebido: ${dataChannel.label()}")
                controlChannel = dataChannel
                dataChannel.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) = Unit

                    override fun onStateChange() {
                        if (dataChannel.state() == DataChannel.State.OPEN) {
                            sendTelemetry()
                            mainHandler.removeCallbacks(telemetryRunnable)
                            mainHandler.postDelayed(telemetryRunnable, 15_000L)
                        }
                    }

                    override fun onMessage(buffer: DataChannel.Buffer?) {
                        if (buffer == null) return
                        val data = buffer.data
                        val bytes = ByteArray(data.remaining())
                        data.get(bytes)
                        val text = String(bytes, Charsets.UTF_8)
                        handleControlCommand(text)
                    }
                })
            }

            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
        })
    }

    private fun ensureMediaStartedLocked() {
        val pcFactory = factory ?: return
        val egl = eglBase ?: return

        if (videoCapturer == null) {
            val enumerator = Camera2Enumerator(context)
            val deviceNames = enumerator.deviceNames
            val chosen = if (isFrontCamera) {
                deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            } else {
                deviceNames.firstOrNull { enumerator.isBackFacing(it) }
            } ?: deviceNames.firstOrNull()

            if (chosen != null) {
                isFrontCamera = enumerator.isFrontFacing(chosen)
                videoCapturer = enumerator.createCapturer(chosen, null)
                surfaceTextureHelper = SurfaceTextureHelper.create("CamCaptureThread", egl.eglBaseContext)
                videoSource = pcFactory.createVideoSource(false)
                videoCapturer?.initialize(surfaceTextureHelper, context, videoSource!!.capturerObserver)
                videoCapturer?.startCapture(currentWidth, currentHeight, currentFps)
                videoTrack = pcFactory.createVideoTrack("CAM_VIDEO_0", videoSource)
                videoTrack?.setEnabled(true)
            }
        }

        if (audioTrack == null) {
            audioSource = pcFactory.createAudioSource(MediaConstraints())
            audioTrack = pcFactory.createAudioTrack("CAM_AUDIO_0", audioSource)
            audioTrack?.setEnabled(true)
        }
    }

    private fun stopMediaLocked() {
        isFlashOn = false
        try {
            videoCapturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao parar captura de vídeo", e)
        }
        try {
            videoCapturer?.dispose()
        } catch (_: Exception) {}
        videoCapturer = null

        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
    }

    private fun handleControlCommand(rawJson: String) {
        executor.execute {
            try {
                val json = JSONObject(rawJson)
                when (json.optString("cmd")) {
                    "GET_STATUS" -> sendTelemetry()
                    "TOGGLE_FLASH" -> {
                        if (!isFrontCamera) {
                            val targetState = !isFlashOn
                            if (applyTorchModeLocked(targetState)) {
                                isFlashOn = targetState
                            }
                        } else {
                            isFlashOn = false
                        }
                        sendTelemetry()
                    }
                    "SWITCH_CAMERA" -> {
                        isFlashOn = false
                        videoCapturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                            override fun onCameraSwitchDone(isFront: Boolean) {
                                executor.execute {
                                    isFrontCamera = isFront
                                    isFlashOn = false
                                    sendTelemetry()
                                }
                            }

                            override fun onCameraSwitchError(errorDescription: String?) {
                                Log.w(TAG, "Falha ao trocar câmera: $errorDescription")
                            }
                        })
                    }
                    "SET_QUALITY" -> {
                        when (json.optString("quality")) {
                            "low" -> {
                                currentWidth = 640
                                currentHeight = 480
                                currentFps = 15
                            }
                            "high" -> {
                                currentWidth = 1920
                                currentHeight = 1080
                                currentFps = 24
                            }
                            else -> {
                                currentWidth = 1280
                                currentHeight = 720
                                currentFps = 20
                            }
                        }
                        videoCapturer?.changeCaptureFormat(currentWidth, currentHeight, currentFps)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao executar comando remoto", e)
            }
        }
    }

    /**
     * Ativa ou desativa a lanterna diretamente na sessão Camera2 ativa do WebRTC.
     */
    private fun applyTorchModeLocked(enable: Boolean): Boolean {
        return try {
            val capturer = videoCapturer ?: return false
            val superClass = capturer.javaClass.superclass ?: return false
            val sessionField = superClass.getDeclaredField("currentSession").apply { isAccessible = true }
            val currentSession = sessionField.get(capturer) ?: return false

            val sessionClass = currentSession.javaClass
            val captureSession = sessionClass.getDeclaredField("captureSession")
                .apply { isAccessible = true }.get(currentSession) as? CameraCaptureSession ?: return false
            val cameraDevice = sessionClass.getDeclaredField("cameraDevice")
                .apply { isAccessible = true }.get(currentSession) as? CameraDevice ?: return false
            val surface = sessionClass.getDeclaredField("surface")
                .apply { isAccessible = true }.get(currentSession) as? Surface ?: return false
            val handler = sessionClass.getDeclaredField("cameraThreadHandler")
                .apply { isAccessible = true }.get(currentSession) as? Handler

            val applyAction = Runnable {
                try {
                    val builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    builder.addTarget(surface)
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    builder.set(
                        CaptureRequest.FLASH_MODE,
                        if (enable) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                    )
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, currentFps))
                    captureSession.setRepeatingRequest(builder.build(), null, handler)
                } catch (e: Exception) {
                    Log.w(TAG, "Não foi possível alterar lanterna na sessão Camera2", e)
                }
            }

            if (handler != null) handler.post(applyAction) else applyAction.run()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Lanterna indisponível neste aparelho durante captura", e)
            false
        }
    }

    private fun sendTelemetry() {
        val dc = controlChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val (battery, charging) = callback.getBatteryInfo()
        val payload = JSONObject().apply {
            put("type", "telemetry")
            put("battery", battery)
            put("charging", charging)
            put("flash", isFlashOn)
        }.toString()
        val buffer = DataChannel.Buffer(
            ByteBuffer.wrap(payload.toByteArray(Charsets.UTF_8)),
            false
        )
        dc.send(buffer)
    }

    private fun closeActiveConnectionLocked() {
        mainHandler.removeCallbacks(telemetryRunnable)
        try {
            controlChannel?.close()
        } catch (_: Exception) {}
        controlChannel = null

        try {
            peerConnection?.close()
        } catch (_: Exception) {}
        peerConnection = null
        activeViewerId = null
        isRemoteDescriptionSet = false
        pendingIceCandidates.clear()
    }

    fun release() {
        executor.execute {
            closeActiveConnectionLocked()
            stopMediaLocked()
            factory?.dispose()
            factory = null
            eglBase?.release()
            eglBase = null
        }
        executor.shutdown()
    }

    private open class SimpleSdpObserver(private val action: String) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) {
            Log.e(TAG, "$action createFailure: $error")
        }
        override fun onSetFailure(error: String?) {
            Log.e(TAG, "$action setFailure: $error")
        }
    }

    companion object {
        private const val TAG = "WebRtcManager"
    }
}
