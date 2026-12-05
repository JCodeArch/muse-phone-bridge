package com.jonathas.musebridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Pairing screen + folder grants (step 2 of the plan).
 *
 * - Shows the pairing code (generated once, stored encrypted).
 * - Lets the user pick a folder with the Android folder picker (SAF).
 *   Only folders picked here are ever readable.
 * - Lists granted folders; removing one releases the Android permission.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var pairingStore: PairingStore
    private lateinit var folderGrantStore: FolderGrantStore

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

        findViewById<TextView>(R.id.pairingCode).text = pairingStore.token()
        findViewById<Button>(R.id.pickFolderButton).setOnClickListener {
            pickFolder.launch(null)
        }
        findViewById<Button>(R.id.revokeButton).setOnClickListener {
            pairingStore.revoke()
            findViewById<TextView>(R.id.pairingCode).text = pairingStore.token()
            findViewById<TextView>(R.id.statusText).text =
                "Pareamento revogado. Um novo código foi gerado."
        }
        refreshFolders()
    }

    private fun refreshFolders() {
        val granted = folderGrantStore.all()
        findViewById<TextView>(R.id.statusText).text =
            if (granted.isEmpty()) "Nenhuma pasta liberada ainda."
            else "${granted.size} pasta(s) liberada(s)."
    }
}
