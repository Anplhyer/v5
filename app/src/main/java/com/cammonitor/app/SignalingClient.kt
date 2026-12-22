package com.cammonitor.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

class SignalingClient(
    cameraId: String,
    cameraPin: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onOfferReceived(viewerId: String, sdp: String)
        fun onIceCandidateReceived(viewerId: String, candidateJson: JSONObject)
    }

    private val roomHash = sha256("camseg-v1:$cameraId:$cameraPin")
    private val topicToCam = "camseg/$roomHash/to_cam"
    private val topicPresence = "camseg/$roomHash/presence"
    private val clientId = "camdevice_" + UUID.randomUUID().toString().take(8)
    private var client: MqttAsyncClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private var shouldRun = true
    private var reconnectAttempt = 0

    private val reconnectRunnable = Runnable {
        if (shouldRun) {
            Log.d(TAG, "Tentando reconectar MQTT...")
            connect()
        }
    }

    fun connect() {
        handler.removeCallbacks(reconnectRunnable)
        try {
            // Fecha cliente antigo se existir
            try {
                client?.close()
            } catch (_: Exception) {}

            val mqttClient = MqttAsyncClient(BROKER_URI, clientId, MemoryPersistence())
            client = mqttClient

            mqttClient.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    Log.d(TAG, "MQTT conectado (reconnect=$reconnect) uri=$serverURI")
                    reconnectAttempt = 0
                    subscribeToCamTopic()
                    publishPresence()
                    listener.onConnected()
                }

                override fun connectionLost(cause: Throwable?) {
                    val msg = cause?.message ?: "conexão perdida"
                    Log.w(TAG, "MQTT desconectado: $msg")
                    listener.onDisconnected(msg)
                    scheduleReconnect()
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val payload = message?.toString() ?: return
                    handleIncomingMessage(payload)
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
            })

            val options = MqttConnectOptions().apply {
                isCleanSession = true
                isAutomaticReconnect = true
                connectionTimeout = 20
                keepAliveInterval = 20
                maxReconnectDelay = 10_000
            }

            mqttClient.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    Log.d(TAG, "Conexão MQTT solicitada com sucesso")
                }

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    val msg = exception?.message ?: "falha ao conectar"
                    Log.e(TAG, "Erro ao conectar MQTT: $msg", exception)
                    listener.onDisconnected(msg)
                    scheduleReconnect()
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Exceção ao inicializar MQTT", e)
            listener.onDisconnected(e.message ?: "erro interno")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!shouldRun) return
        reconnectAttempt++
        val delay = (2000L * reconnectAttempt).coerceAtMost(15_000L)
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delay)
    }

    private fun subscribeToCamTopic() {
        try {
            client?.subscribe(topicToCam, 1)
            Log.d(TAG, "Inscrito no tópico: $topicToCam")
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao se inscrever no tópico", e)
        }
    }

    private fun publishPresence() {
        try {
            val mqttClient = client ?: return
            if (!mqttClient.isConnected) return
            val payload = JSONObject().apply {
                put("type", "presence")
                put("status", "online")
                put("ts", System.currentTimeMillis())
            }.toString()
            val msg = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
                qos = 0
                isRetained = true
            }
            mqttClient.publish(topicPresence, msg)
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao publicar presença", e)
        }
    }

    private fun handleIncomingMessage(payload: String) {
        try {
            val json = JSONObject(payload)
            val type = json.optString("type")
            val viewerId = json.optString("viewerId")

            when (type) {
                "offer" -> {
                    if (viewerId.isBlank()) return
                    val sdp = json.optString("sdp")
                    if (sdp.isNotBlank()) {
                        Log.d(TAG, "Offer recebida de $viewerId")
                        listener.onOfferReceived(viewerId, sdp)
                    }
                }
                "ice" -> {
                    if (viewerId.isBlank()) return
                    val candidate = json.optJSONObject("candidate")
                    if (candidate != null) {
                        listener.onIceCandidateReceived(viewerId, candidate)
                    }
                }
                "hello" -> {
                    // Visualizador pedindo presença
                    publishPresence()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao processar mensagem MQTT", e)
        }
    }

    fun sendAnswer(viewerId: String, sdp: String) {
        val payload = JSONObject().apply {
            put("type", "answer")
            put("sdp", sdp)
        }
        publishToViewer(viewerId, payload.toString())
    }

    fun sendIceCandidate(viewerId: String, candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        val candJson = JSONObject().apply {
            put("candidate", candidate)
            put("sdpMid", sdpMid)
            put("sdpMLineIndex", sdpMLineIndex)
        }
        val payload = JSONObject().apply {
            put("type", "ice")
            put("candidate", candJson)
        }
        publishToViewer(viewerId, payload.toString())
    }

    private fun publishToViewer(viewerId: String, jsonString: String) {
        try {
            val mqttClient = client ?: return
            if (!mqttClient.isConnected) {
                Log.w(TAG, "MQTT offline — não foi possível enviar para viewer")
                return
            }
            val topic = "camseg/$roomHash/to_viewer/$viewerId"
            val msg = MqttMessage(jsonString.toByteArray(Charsets.UTF_8)).apply {
                qos = 1
            }
            mqttClient.publish(topic, msg)
            Log.d(TAG, "Publicado em $topic")
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao publicar resposta MQTT", e)
        }
    }

    fun disconnect() {
        shouldRun = false
        handler.removeCallbacks(reconnectRunnable)
        try {
            client?.let {
                try {
                    if (it.isConnected) {
                        // Limpa presença
                        val msg = MqttMessage("""{"type":"presence","status":"offline"}""".toByteArray()).apply {
                            qos = 0
                            isRetained = true
                        }
                        it.publish(topicPresence, msg)
                        it.disconnectForcibly(1000, 1000)
                    }
                } catch (_: Exception) {}
                it.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao fechar cliente MQTT", e)
        } finally {
            client = null
        }
    }

    companion object {
        private const val TAG = "SignalingClient"
        // EMQX público — mais estável que HiveMQ free em dispositivos móveis
        private const val BROKER_URI = "tcp://broker.emqx.io:1883"

        fun sha256(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
