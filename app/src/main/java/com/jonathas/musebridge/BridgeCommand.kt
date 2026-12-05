package com.jonathas.musebridge

/**
 * The paired channel between Muse and the phone, using the user's own
 * Google Drive as the relay — no third-party server.
 *
 * How it works:
 * 1. Muse writes a command file (JSON) into the Drive folder
 *    "Muse Bridge Commands", e.g. {"op":"list","path":"/storage/..."}.
 * 2. The app, when open (or on Sync), polls that Drive folder, reads
 *    new command files, and runs them with AnyDirectoryAccess.
 * 3. The app writes the result back to the same Drive folder as a
 *    result file, e.g. {"op":"list","files":[...]}.
 * 4. Muse reads the result file from Drive and shows it to the user.
 *
 * Only commands signed with the pairing token are executed, and only
 * the user can write command files into that Drive folder.
 * This file is the command model; the Drive polling loop is wired in
 * MainActivity (Sync button) in this version.
 */
data class BridgeCommand(
    val op: String,              // "list" or "upload"
    val path: String,            // directory or file path on the phone
    val driveFolderId: String?,  // destination for "upload"
    val pairingToken: String
)

data class BridgeResult(
    val op: String,
    val path: String,
    val ok: Boolean,
    val message: String,
    val files: List<ListedFile> = emptyList()
)
