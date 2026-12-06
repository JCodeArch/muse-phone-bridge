package com.jonathas.musebridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Pairing screen + folder grants + all-files access (V2 permission).
 *
 * - Shows the pairing code (generated once, stored encrypted).
 * - "Liberar acesso a todos os arquivos" opens the Android Settings
 *   screen for All files access (MANAGE_EXTERNAL_STORAGE). This is the
 *   system permission the app was missing: with it, the app can read
 *   any directory on shared storage, not only folders picked below.
 * - Lets the user pick a folder with the Android folder picker (SAF).
 * - Lists the granted folders on screen, so the user can see them.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var pairingStore: PairingStore
    private lateinit var folderGrantStore: FolderGrantStore
    private lateinit var anyDirectoryAccess: AnyDirectoryAccess
    private var relayClient: RelayClient? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result shown via relay status; notification is best-effort */ }

    private fun notifyConnection(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        val channelId = "bridge_connection"
        val channel = android.app.NotificationChannel(
            channelId, "Conexões do Muse", android.app.NotificationManager.IMPORTANCE_DEFAULT
        )
        manager.createNotificationChannel(channel)
        val notification = android.app.Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Muse Bridge")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        manager.notify(1, notification)
    }

    // Relay deployed 2026-12-06: wss://muse-bridge-relay.jonathas-js.workers.dev
    // The room (device_id) is the pairing token, so only Muse holding
    // that key can reach this phone. NOTE: this first wiring sends
    // commands as base64 JSON over TLS (wss) only — the end-to-end
    // encryption layer from docs/V3_IOT_CHANNEL.md is not in yet.
    private fun connectRelay() {
        val deviceId = pairingStore.token()
        val url = "wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id=$deviceId"
        val client = RelayClient(
            relayUrl = url,
            deviceId = deviceId,
            onBlob = { data -> handleRelayCommand(data) },
            onStatus = { status ->
                runOnUiThread {
                    findViewById<TextView>(R.id.relayStatus).text = "Relay: $status"
                }
                if (status == "connected") {
                    notifyConnection("Muse conectou ao relay.")
                }
            }
        )
        relayClient = client
        client.connect()
    }

    private fun handleRelayCommand(base64Data: String) {
        Thread {
            try {
                val json = String(
                    android.util.Base64.decode(base64Data, android.util.Base64.URL_SAFE),
                    Charsets.UTF_8
                )
                val cmd = org.json.JSONObject(json)
                val action = cmd.optString("cmd")
                val path = cmd.optString("path")
                val executor = BridgeCommandExecutor(this)
                val result = org.json.JSONObject()
                when (action) {
                    "count" -> result.put("count", executor.count(path))
                    "exists" -> result.put("exists", executor.exists(path))
                    "list" -> {
                        val files = executor.list(path)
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
                runOnUiThread {
                    findViewById<TextView>(R.id.relayStatus).text =
                        "Relay: último comando: $action $path"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    findViewById<TextView>(R.id.relayStatus).text =
                        "Relay: erro no comando: ${e.message}"
                }
            }
        }.start()
    }

    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            folderGrantStore.add(it)
            refreshFolders()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pairingStore = PairingStore(this)
        folderGrantStore = FolderGrantStore(this)
        anyDirectoryAccess = AnyDirectoryAccess()

        findViewById<TextView>(R.id.pairingCode).text = pairingStore.token()
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        connectRelay()
        findViewById<Button>(R.id.copyKeyButton).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Muse Bridge key", pairingStore.token()))
            findViewById<TextView>(R.id.statusText).text = "Chave copiada. Cole no chat com o Muse."
        }
        // QR code with the pairing link, so Muse can pair by scanning.
        try {
            val link = PairingMethods(pairingStore).pairingLink()
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(link, com.google.zxing.BarcodeFormat.QR_CODE, 400, 400)
            val bitmap = android.graphics.Bitmap.createBitmap(400, 400, android.graphics.Bitmap.Config.RGB_565)
            for (x in 0 until 400) for (y in 0 until 400) {
                bitmap.setPixel(x, y, if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
            findViewById<android.widget.ImageView>(R.id.qrCodeImage).setImageBitmap(bitmap)
        } catch (e: Exception) {
            findViewById<TextView>(R.id.statusText).text = "Não foi possível gerar o QR code."
        }
        findViewById<Button>(R.id.allFilesButton).setOnClickListener {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        }
        findViewById<Button>(R.id.pickFolderButton).setOnClickListener {
            pickFolder.launch(null)
        }
        findViewById<Button>(R.id.listButton).setOnClickListener {
            val executor = BridgeCommandExecutor(this)
            val root = android.os.Environment.getExternalStorageDirectory()
            if (!anyDirectoryAccess.hasAllFilesAccess()) {
                findViewById<TextView>(R.id.fileListText).text =
                    "Libere o acesso a todos os arquivos primeiro."
                return@setOnClickListener
            }
            val files = executor.list(root.absolutePath)
            findViewById<TextView>(R.id.countText).text =
                "Pasta principal: ${files.size} item(ns)."
            findViewById<TextView>(R.id.fileListText).text =
                files.take(30).joinToString("\n") {
                    (if (it.isFolder) "[pasta] " else "") + it.name
                }.ifEmpty { "Pasta vazia." }
        }
        findViewById<Button>(R.id.revokeButton).setOnClickListener {
            pairingStore.revoke()
            findViewById<TextView>(R.id.pairingCode).text = pairingStore.token()
            findViewById<TextView>(R.id.statusText).text =
                "Pareamento revogado. Um novo código foi gerado."
        }
        refreshFolders()
    }

    override fun onResume() {
        super.onResume()
        refreshFolders()
    }

    private fun refreshFolders() {
        val allFiles = anyDirectoryAccess.hasAllFilesAccess()
        findViewById<TextView>(R.id.allFilesStatus).text =
            if (allFiles) "Acesso a todos os arquivos: liberado"
            else "Acesso a todos os arquivos: não liberado"
        val granted = folderGrantStore.all()
        findViewById<TextView>(R.id.folderListText).text =
            if (granted.isEmpty()) "Nenhuma pasta liberada ainda."
            else granted.joinToString("\n")
        findViewById<TextView>(R.id.statusText).text =
            if (allFiles) "O app pode ler qualquer diretório do celular."
            else if (granted.isEmpty()) "Nenhuma pasta liberada ainda."
            else "${granted.size} pasta(s) liberada(s)."
    }
}
