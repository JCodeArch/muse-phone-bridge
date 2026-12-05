package com.jonathas.musebridge

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Paired service (step 3–4 of the plan).
 *
 * Every request must carry the pairing token (header X-Muse-Pairing).
 * The service only answers two operations, both scoped to folders the
 * user granted in FolderGrantStore:
 *
 * - list(folderUri)  -> FileListing.list(): name, size, date per file.
 * - upload(fileUri, driveFolderId) -> DriveUpload.upload(): one file,
 *   chunked and resumable, to the user's own Drive folder.
 *
 * The phone initiates every transfer; Muse never connects inbound.
 * This file is the service skeleton: the transport (local foreground
 * service + the Muse-side connector) is wired in the next milestone,
 * and Drive credentials come from the Google account the user signs
 * into in the app.
 */
class BridgeService : Service() {

    private lateinit var pairingStore: PairingStore
    private lateinit var folderGrantStore: FolderGrantStore
    private lateinit var fileListing: FileListing

    override fun onCreate() {
        super.onCreate()
        pairingStore = PairingStore(this)
        folderGrantStore = FolderGrantStore(this)
        fileListing = FileListing(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun isPaired(token: String): Boolean = pairingStore.isValid(token)

    fun grantedFolders(): Set<String> = folderGrantStore.all()
}
