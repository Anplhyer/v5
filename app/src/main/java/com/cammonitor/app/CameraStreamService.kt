package com.cammonitor.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.json.JSONObject
import org.webrtc.IceCandidate

class CameraStreamService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var signalingClient: SignalingClient? = null
    private var webRtcManager: WebRtcManager? = null
    private var currentCameraId: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cameraId = intent.getStringExtra(EXTRA_CAMERA_ID).orEmpty().trim()
                val cameraPin = intent.getStringExtra(EXTRA_CAMERA_PIN).orEmpty().trim()
                if (cameraId.isBlank() || cameraPin.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startMonitoring(cameraId, cameraPin)
            }
        }
        return START_STICKY
    }

    private fun startMonitoring(cameraId: String, cameraPin: String) {
        currentCameraId = cameraId
        createNotificationChannel()
        val notification = buildNotification("")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireLocks()
        _isRunning.postValue(true)
        _statusText.postValue("Conectando sinalização...")

        webRtcManager?.release()
        webRtcManager = WebRtcManager(applicationContext, object : WebRtcManager.Callback {
            override fun onAnswerCreated(viewerId: String, sdp: String) {
                signalingClient?.sendAnswer(viewerId, sdp)
            }

            override fun onLocalIceCandidate(viewerId: String, candidate: IceCandidate) {
                signalingClient?.sendIceCandidate(
                    viewerId,
                    candidate.sdp,
                    candidate.sdpMid,
                    candidate.sdpMLineIndex
                )
            }

            override fun onStreamStateChanged(streaming: Boolean) {
                val msg = if (streaming) {
                    "Sincronizado"
                } else {
                    "Online"
                }
                _statusText.postValue(msg)
                updateNotification(msg)
            }

            override fun getBatteryInfo(): Pair<Int, Boolean> = readBatteryStatus()
        }).also { it.initialize() }

        signalingClient?.disconnect()
        signalingClient = SignalingClient(cameraId, cameraPin, object : SignalingClient.Listener {
            override fun onConnected() {
                val msg = "Online"
                _statusText.postValue(msg)
                updateNotification(msg)
            }

            override fun onDisconnected(reason: String) {
                val msg = "Reconectando..."
                _statusText.postValue(msg)
                updateNotification(msg)
            }

            override fun onOfferReceived(viewerId: String, sdp: String) {
                _statusText.postValue("Sincronizando...")
                webRtcManager?.handleOffer(viewerId, sdp)
            }

            override fun onIceCandidateReceived(viewerId: String, candidateJson: JSONObject) {
                webRtcManager?.addRemoteIceCandidate(viewerId, candidateJson)
            }
        }).also { it.connect() }
    }

    private fun stopMonitoring() {
        signalingClient?.disconnect()
        signalingClient = null
        webRtcManager?.release()
        webRtcManager = null
        releaseLocks()
        _isRunning.postValue(false)
        _statusText.postValue("Parado")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamMonitor::StreamWakeLock")
                .apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire()
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wifiLock == null) {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "CamMonitor::WifiLock")
                .apply { setReferenceCounted(false) }
        }
        if (wifiLock?.isHeld == false) {
            wifiLock?.acquire()
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    private fun readBatteryStatus(): Pair<Int, Boolean> {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return Pair(pct, charging)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Neon Pulse",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Mantém a missão ativa"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Neon Pulse")
            .setContentText(if (contentText.isBlank()) "Missão em andamento" else contentText)
            .setSmallIcon(R.drawable.ic_camera_notif)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onDestroy() {
        signalingClient?.disconnect()
        webRtcManager?.release()
        releaseLocks()
        _isRunning.postValue(false)
        _statusText.postValue("Parado")
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.cammonitor.app.ACTION_START"
        const val ACTION_STOP = "com.cammonitor.app.ACTION_STOP"
        const val EXTRA_CAMERA_ID = "extra_camera_id"
        const val EXTRA_CAMERA_PIN = "extra_camera_pin"

        private const val CHANNEL_ID = "neon_pulse_fg_v2"
        private const val NOTIFICATION_ID = 1001

        private val _isRunning = MutableLiveData(false)
        val isRunning: LiveData<Boolean> = _isRunning

        private val _statusText = MutableLiveData("Parado")
        val statusText: LiveData<String> = _statusText
    }
}
