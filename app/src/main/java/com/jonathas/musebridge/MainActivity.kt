package com.jonathas.musebridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Pairing screen + folder grants.
 *
 * - Shows the pairing code (generated once, stored encrypted).
 * - Lets the user pick a folder with the Android folder picker (SAF).
 *   Only folders picked here are ever readable.
 * - Lists granted folders, each with a remove button that releases the
 *   Android permission for that folder.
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
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pairingStore = PairingStore(this)
        folderGrantStore = FolderGrantStore(this)
        // UI is wired in the layout: pairing code text, "Pick a folder"
        // button (calls pickFolder.launch(null)), granted-folder list,
        // and a "Revoke pairing" button (pairingStore.revoke()).
    }
}
