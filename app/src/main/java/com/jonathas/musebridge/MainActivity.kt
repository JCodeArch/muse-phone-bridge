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
