package com.jonathas.musebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Foreground service that keeps the relay connection alive even when
 * the app is in the background. It owns the RelayClient, answers
 * Muse's commands (count / exists / list) and reconnects on failure.
 *
 * Status is written to SharedPreferences "relay_state" so the screen
 * can show it: status = connected | connecting | disconnected,
 * detail = human text, last_command, updated_at (epoch ms).
 *
 * NOTE: commands travel as base64 JSON over TLS (wss) only for now —
 * the end-to-end encryption layer from docs/V3_IOT_CHANNEL.md is not
 * in yet. The room is the pairing token: only Muse holding that key
 * can reach this phone.
 */
class RelayService : Service() {

    private var relayClient: RelayClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private var reconnectAttempt = 0
    // Chunk acknowledgements for file transfers (send command).
    private val ackLock = Object()
    @Volatile private var lastAckIndex = -1
    // Indices acked by Muse during the current file transfer.
    private var ackedIndices: MutableSet<Int> = mutableSetOf()

    // Verifica a validade da chave a cada minuto: quando expira, o
    // acesso é cortado mesmo com o app conectado.
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryChecker = object : Runnable {
        override fun run() {
            if (PairingStore(this@RelayService).isExpired()) {
                relayClient?.disconnect()
                ActivityLog.log(this@RelayService, "Chave expirada. Acesso cortado.")
                setStatus(
                    "disconnected",
                    "Chave expirada. Revogue o pareamento para gerar uma nova."
                )
            } else {
                expiryHandler.postDelayed(this, 60_000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                "bridge_connection", "Conexões do Muse",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        startForeground(
            2,
            Notification.Builder(this, "bridge_connection")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Muse Bridge")
                .setContentText("Conectado ao Muse, aguardando comandos.")
                .build()
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        connect()
        expiryHandler.postDelayed(expiryChecker, 60_000)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setStatus(status: String, detail: String) {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putString("status", status)
            .putString("detail", detail)
            .putLong("updated_at", System.currentTimeMillis())
            .apply()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            2,
            Notification.Builder(this, "bridge_connection")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Muse Bridge")
                .setContentText(detail)
                .build()
        )
    }

    /** Pede uma comemoração na tela: a MainActivity lê essa flag
     *  no próximo ciclo e mostra uma animação aleatória do mascote. */
    private fun triggerCelebration() {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("celebrate", true)
            .apply()
    }

    /** Progresso da ação em andamento, lido pela tela a cada 2 s. */
    private fun setActionProgress(label: String, pct: Int) {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("progress_visible", true)
            .putString("progress_label", label)
            .putInt("progress_pct", pct.coerceIn(0, 100))
            .apply()
    }

    private fun clearActionProgress() {
        getSharedPreferences("relay_state", MODE_PRIVATE).edit()
            .putBoolean("progress_visible", false)
            .apply()
    }

    private fun connect() {
        if (PairingStore(this).isExpired()) {
            setStatus(
                "disconnected",
                "Chave expirada. Revogue o pareamento para gerar uma nova."
            )
            return
        }
        val token = PairingStore(this).token()
        val url = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id=$token"
        setStatus("connecting", "Conectando ao Muse...")
        val client = RelayClient(
            relayUrl = url,
            deviceId = token,
            onBlob = { data -> onRelayBlob(data) },
            onStatus = { status ->
                when {
                    status == "connected" -> {
                        reconnectAttempt = 0
                        serverConnected = true
                        if (!wasServerConnected) {
                            ActivityLog.log(this, "Conectado ao servidor.")
                        }
                        wasServerConnected = true
                        updateConnectionStatus()
                    }
                    status.startsWith("disconnected") || status == "closed" -> {
                        if (wasServerConnected) {
                            ActivityLog.log(
                                this, "Conexão com o servidor perdida. Tentando reconectar..."
                            )
                        }
                        wasServerConnected = false
                        serverConnected = false
                        museOnline = false
                        updateConnectionStatus()
                        scheduleReconnect()
                    }
                    else -> setStatus("connecting", "Conexão: $status")
                }
            },
            onPeer = { online ->
                museOnline = online
                if (online) {
                    // O countdown da chave começa na primeira conexão do Muse.
                    PairingStore(this).startCountdownIfNeeded()
                    ActivityLog.log(this, "Muse conectou.")
                    notifyConnection("O Muse conectou ao app.")
                    sendMuseInstructions()
                } else {
                    ActivityLog.log(this, "Muse desconectou.")
                }
                updateConnectionStatus()
            }
        )
        relayClient = client
        client.connect()
    }

    private var serverConnected = false
    private var museOnline = false
    private var wasServerConnected = false

    /** O status só diz "Conectado ao Muse" quando o Muse está mesmo
     *  na sala; conectado só ao servidor, mostra "Aguardando o Muse...". */
    private fun updateConnectionStatus() {
        when {
            !serverConnected -> setStatus("disconnected", "Desconectado do Muse")
            museOnline -> setStatus("connected", "Conectado ao Muse")
            else -> setStatus("waiting", "Aguardando o Muse...")
        }
    }

    private fun scheduleReconnect() {
        reconnectAttempt++
        val delayMs = minOf(30_000L, 5_000L * reconnectAttempt)
        handler.postDelayed({ connect() }, delayMs)
    }

    private fun notifyConnection(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            1,
            Notification.Builder(this, "bridge_connection")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Muse Bridge")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    /** Avisa quando um upload ao Drive termina (ou falha), para o
     *  usuário não precisar ficar olhando o app. */
    private fun notifyUpload(title: String, text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            2,
            Notification.Builder(this, "bridge_connection")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun onRelayBlob(base64Data: String) {
        // Acknowledgements for file chunks arrive as blobs too.
        try {
            val json = String(
                android.util.Base64.decode(base64Data, android.util.Base64.URL_SAFE),
                Charsets.UTF_8
            )
            val obj = org.json.JSONObject(json)
            if (obj.optString("cmd") == "ack") {
                synchronized(ackLock) {
                    lastAckIndex = obj.optInt("index", -1)
                    if (lastAckIndex >= 0) ackedIndices.add(lastAckIndex)
                    ackLock.notifyAll()
                }
                return
            }
        } catch (_: Exception) { /* not an ack: fall through to commands */ }
        handleCommand(base64Data)
    }

    /** Quando o Muse conecta, o app envia as instruções de uso
     *  (capacidades, regras e procedimentos) e as condições do
     *  aparelho, para o Muse saber o que fazer em cada pedido. */
    private fun sendMuseInstructions() {
        try {
            val text = assets.open("muse_instructions.txt")
                .bufferedReader().readText()
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "muse-instructions")
                put("version", 4)
                put("text", text)
            })
            val battery = (getSystemService(BATTERY_SERVICE)
                as android.os.BatteryManager)
                .getIntProperty(
                    android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
                )
            val storage = android.os.StatFs(
                android.os.Environment.getDataDirectory().absolutePath
            )
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "device-info")
                put("battery_pct", battery)
                put("free_bytes", storage.availableBytes)
                put("total_bytes", storage.totalBytes)
            })
            ActivityLog.log(this, "Instruções enviadas ao Muse.")
        } catch (e: Exception) {
            ActivityLog.log(this, "Falha ao enviar instruções: ${e.message}.")
        }
    }

    private fun sendBlobJson(obj: org.json.JSONObject) {
        val encoded = android.util.Base64.encodeToString(
            obj.toString().toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
        relayClient?.sendBlob(encoded)
    }

    /** Streams a file to Muse in 320 KB chunks, with a window of 5
     *  chunks in flight: each chunk is acked by Muse, missing acks
     *  are retried. Larger window = much faster than stop-and-wait. */
    private fun sendFile(path: String) {
        val file = java.io.File(path)
        if (!file.isFile) {
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "send-error")
                put("path", path)
                put("error", "not a file")
            })
            return
        }
        val chunkSize = 320 * 1024
        val total = ((file.length() + chunkSize - 1) / chunkSize).toInt()
        val window = 5
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "send-start")
            put("name", file.name)
            put("size", file.length())
            put("chunks", total)
        })
        val acked = mutableSetOf<Int>()
        synchronized(ackLock) { ackedIndices = acked }
        val chunks = mutableListOf<String>()
        java.io.FileInputStream(file).use { input ->
            val buf = ByteArray(chunkSize)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                chunks.add(android.util.Base64.encodeToString(
                    buf.copyOf(read), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                ))
            }
        }
        val totalChunks = chunks.size
        while (acked.size < totalChunks) {
            val base = (0 until totalChunks).firstOrNull { !acked.contains(it) } ?: break
            for (i in base until minOf(base + window, totalChunks)) {
                if (!acked.contains(i)) {
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", "send-chunk")
                        put("index", i)
                        put("data", chunks[i])
                    })
                }
            }
            setActionProgress(
                "Enviando ${file.name} ao Muse",
                acked.size * 100 / totalChunks
            )
            synchronized(ackLock) { ackLock.wait(2000) }
        }
        clearActionProgress()
        ActivityLog.log(this, "Arquivo enviado ao Muse: ${file.name}.")
        triggerCelebration()
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "send-done")
            put("name", file.name)
            put("size", file.length())
        })
    }

    /** Padrão: uploads ao Drive só acontecem no Wi-Fi. O Jonathas
     *  pode liberar os dados móveis na aba Drive do app. Sem rede
     *  nenhuma, deixa o upload tentar e falhar pelo erro de rede. */
    private fun isMobileDataUploadBlocked(): Boolean {
        val prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("allow_mobile_uploads", false)) return false
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        val onWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        val onCellular = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
        return !onWifi && onCellular
    }

    /** Uploads a file straight from the phone to a Drive folder.
     *  Muse names the source file and the destination folder over the
     *  relay; the file never travels through Muse. Needs the Google
     *  Drive account connected in the app menu. Progress and the
     *  result go back to Muse over the relay. */
    private fun uploadToDrive(path: String, driveFolderId: String) {
        val file = java.io.File(path)
        if (!file.isFile) {
            ActivityLog.log(this, "Upload recusado: arquivo não encontrado ($path).")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "not a file")
            })
            return
        }
        if (isMobileDataUploadBlocked()) {
            ActivityLog.log(this, "Upload recusado: só Wi-Fi (dados móveis desligados para uploads).")
            setStatus("connected", "Upload recusado: sem Wi-Fi. Libere os dados móveis na aba Drive ou conecte ao Wi-Fi.")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "mobile_data_not_allowed")
            })
            return
        }
        val drive = DriveAccount.driveService(this)
        if (drive == null) {
            ActivityLog.log(this, "Upload recusado: Drive não conectado.")
            setStatus("connected", "Drive não conectado: conecte no menu do app.")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", "drive_not_connected")
            })
            return
        }
        ActivityLog.log(this, "Upload iniciado: ${file.name} (${file.length()} bytes).")
        sendBlobJson(org.json.JSONObject().apply {
            put("cmd", "upload-start")
            put("name", file.name)
            put("size", file.length())
        })
        setStatus("connected", "Enviando ${file.name} ao Drive...")
        setActionProgress("Enviando ${file.name} ao Drive", 0)
        try {
            var lastSent = -1
            val driveFileId = DriveUpload(this).uploadFile(
                drive, file, driveFolderId
            ) { progress ->
                val pct = (100 * progress.uploadedBytes / progress.totalBytes).toInt()
                setActionProgress("Enviando ${file.name} ao Drive", pct)
                if (pct != lastSent && pct % 10 == 0) {
                    lastSent = pct
                    sendBlobJson(org.json.JSONObject().apply {
                        put("cmd", "upload-progress")
                        put("name", file.name)
                        put("uploaded", progress.uploadedBytes)
                        put("total", progress.totalBytes)
                    })
                }
            }
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-done")
                put("name", file.name)
                put("size", file.length())
                put("drive_file_id", driveFileId)
            })
            clearActionProgress()
            ActivityLog.log(this, "Upload concluído: ${file.name}.")
            notifyUpload("Upload concluído", "${file.name} foi enviado ao Drive.")
            triggerCelebration()
            setStatus("connected", "Upload concluído: ${file.name}")
        } catch (e: Exception) {
            clearActionProgress()
            ActivityLog.log(this, "Upload falhou: ${file.name} (${e.message}).")
            notifyUpload("Upload falhou", "Não foi possível enviar ${file.name} ao Drive.")
            setStatus("connected", "Erro no upload: ${e.message}")
            sendBlobJson(org.json.JSONObject().apply {
                put("cmd", "upload-error")
                put("path", path)
                put("error", e.message ?: "upload failed")
            })
        }
    }

    private fun commandLabel(action: String): String = when (action) {
        "count" -> "contar arquivos"
        "list" -> "listar arquivos"
        "exists" -> "verificar arquivo"
        "send" -> "enviar arquivo ao Muse"
        "upload_to_drive" -> "enviar arquivo ao Drive"
        "mkdir" -> "criar pasta"
        "move" -> "mover/renomear"
        "delete" -> "apagar"
        "search" -> "buscar arquivo"
        else -> "comando $action"
    }

    private fun handleCommand(base64Data: String) {
        Thread {
            if (PairingStore(this).isExpired()) {
                relayClient?.disconnect()
                ActivityLog.log(this, "Chave expirada. Acesso cortado.")
                setStatus(
                    "disconnected",
                    "Chave expirada. Revogue o pareamento para gerar uma nova."
                )
                return@Thread
            }
            try {
                val json = String(
                    android.util.Base64.decode(base64Data, android.util.Base64.URL_SAFE),
                    Charsets.UTF_8
                )
                val cmd = org.json.JSONObject(json)
                val action = cmd.optString("cmd")
                val path = cmd.optString("path")
                val display = if (action == "move") {
                    "${cmd.optString("src")} -> ${cmd.optString("dest")}"
                } else {
                    path
                }
                ActivityLog.log(this, "Comando recebido: ${commandLabel(action)} ($display).")
                if (action == "send") {
                    if (BridgeCommandExecutor.safeFile(path) == null) {
                        ActivityLog.log(this, "Comando recusado: caminho fora do armazenamento ($path).")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "send-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@Thread
                    }
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString("last_command", "send $path")
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    sendFile(path)
                    return@Thread
                }
                if (action == "upload_to_drive") {
                    if (BridgeCommandExecutor.safeFile(path) == null) {
                        ActivityLog.log(this, "Comando recusado: caminho fora do armazenamento ($path).")
                        sendBlobJson(org.json.JSONObject().apply {
                            put("cmd", "upload-error")
                            put("path", path)
                            put("error", "path_not_allowed")
                        })
                        return@Thread
                    }
                    val driveFolderId = cmd.optString("drive_folder_id")
                    getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                        .putString("last_command", "upload_to_drive $path")
                        .putLong("updated_at", System.currentTimeMillis())
                        .apply()
                    uploadToDrive(path, driveFolderId)
                    return@Thread
                }
                val executor = BridgeCommandExecutor(this)
                val result = org.json.JSONObject()
                when (action) {
                    "count" -> result.put("count", executor.count(path))
                    "exists" -> result.put("exists", executor.exists(path))
                    "mkdir" -> {
                        val r = executor.mkdir(path)
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                    }
                    "move" -> {
                        val r = executor.move(cmd.optString("src"), cmd.optString("dest"))
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                        result.put("src", cmd.optString("src"))
                        result.put("dest", cmd.optString("dest"))
                    }
                    "delete" -> {
                        val r = executor.delete(path)
                        result.put("ok", r.ok)
                        if (!r.ok) result.put("error", r.error)
                    }
                    "list" -> {
                        val files = executor.list(path)
                        // Paginação: 100 por vez, sempre na mesma ordem
                        // de nome, para ler uma pasta inteira de qualquer
                        // tamanho. offset 0 = do começo.
                        val offset = cmd.optInt("offset", 0).coerceAtLeast(0)
                        val page = files.drop(offset).take(100)
                        val arr = org.json.JSONArray()
                        for (f in page) {
                            arr.put(org.json.JSONObject().apply {
                                put("name", f.name)
                                put("isFolder", f.isFolder)
                                put("size", f.sizeBytes)
                            })
                        }
                        result.put("files", arr)
                        result.put("count", files.size)
                        result.put("offset", offset)
                    }
                    "search" -> {
                        val files = executor.search(path, cmd.optString("query"))
                        val arr = org.json.JSONArray()
                        for (f in files.take(100)) {
                            arr.put(org.json.JSONObject().apply {
                                put("name", f.name)
                                put("isFolder", f.isFolder)
                                put("size", f.sizeBytes)
                            })
                        }
                        result.put("files", arr)
                        result.put("count", files.size)
                        result.put("query", cmd.optString("query"))
                    }
                    else -> result.put("error", "unknown cmd: $action")
                }
                result.put("cmd", action)
                result.put("path", path)
                val encoded = android.util.Base64.encodeToString(
                    result.toString().toByteArray(Charsets.UTF_8),
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                )
                relayClient?.sendBlob(encoded)
                getSharedPreferences("relay_state", MODE_PRIVATE).edit()
                    .putString("last_command", "$action $path")
                    .putLong("updated_at", System.currentTimeMillis())
                    .apply()
            } catch (e: Exception) {
                setStatus("connected", "Erro no comando: ${e.message}")
            }
        }.start()
    }
}
