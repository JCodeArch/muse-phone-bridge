package com.jonathas.musebridge

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * V3 relay client (phone side). Connects out over WSS to the relay,
 * says hello with its device_id, and forwards opaque blobs to/from
 * Muse. The payloads are end-to-end encrypted by CryptoChannel
 * (protocol v2: ECDH + AES-256-GCM + HMAC + anti-replay) before they
 * reach this class — the relay and this transport never see
 * plaintext, except the key-exchange blob, which carries only a
 * public key and an HMAC.
 *
 * The relay URL must be wss:// (TLS). Plain ws:// is refused here.
 */
class RelayClient(
    private val relayUrl: String,
    private val deviceId: String,
    private val onBlob: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPeer: (Boolean) -> Unit = {},
    // ID de monitoramento (não secreto): o Worker usa-o só para a
    // consulta de presença (GET /presence/<watch_id>). O UUID tem
    // só hexadecimais e hífens, então é seguro no JSON sem escape.
    private val watchId: String = ""
) {
    private val client = OkHttpClient()
    private var socket: WebSocket? = null
    private var pingTimer: java.util.Timer? = null

    fun connect() {
        require(relayUrl.startsWith("wss://")) { "Relay URL must be wss:// (TLS)" }
        val request = Request.Builder().url(relayUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatus("connected")
                webSocket.send("""{"type":"hello","role":"phone","device_id":"$deviceId","watch_id":"$watchId"}""")
                // Heartbeat every 25 s: keeps the relay room awake and
                // re-registers this socket if the relay restarted.
                pingTimer = java.util.Timer().apply {
                    scheduleAtFixedRate(object : java.util.TimerTask() {
                        override fun run() {
                            try { webSocket.send("""{"type":"ping"}""") } catch (_: Exception) {}
                        }
                    }, 25_000, 25_000)
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                // Parse properly: blob payloads are base64 JSON commands.
                try {
                    val json = org.json.JSONObject(text)
                    when (json.optString("type")) {
                        "blob" -> onBlob(json.getString("data"))
                        // O relay avisa quando o Muse entra ou sai da sala:
                        // é isso que diz se o Muse está mesmo conectado.
                        "peer-online" -> onPeer(true)
                        "peer-offline" -> onPeer(false)
                    }
                } catch (_: Exception) { /* ignore malformed frames */ }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onStatus("disconnected: ${t.message}")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onStatus("closed")
            }
        })
    }

    fun sendBlob(base64Data: String) {
        socket?.send("""{"type":"blob","device_id":"$deviceId","data":"$base64Data"}""")
    }

    fun disconnect() {
        pingTimer?.cancel()
        pingTimer = null
        socket?.close(1000, "done")
    }
}
