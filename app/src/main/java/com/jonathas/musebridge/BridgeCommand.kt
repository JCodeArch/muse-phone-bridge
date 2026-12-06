package com.jonathas.musebridge

/**
 * The app as an extension of Muse — no Drive involved.
 *
 * Muse sends a command, the app runs it on the phone and hands the
 * result back to Muse on the device. Muse then does the upload or
 * whatever the user asked for.
 *
 * Commands: count, exists, list, send. See BridgeCommandExecutor and
 * MuseBridgeProvider.
 */
data class BridgeCommand(
    val op: String,              // "count", "exists", "list" or "send"
    val path: String,            // directory or file path on the phone
    val pairingToken: String
)

data class BridgeResult(
    val op: String,
    val path: String,
    val ok: Boolean,
    val message: String,
    val files: List<ListedFile> = emptyList()
)
