package com.jonathas.musebridge

import android.content.Context
import java.io.File

/**
 * The app as an extension of Muse: it executes Muse's commands on the
 * phone and hands the result back, instead of sending files to Drive.
 *
 * Commands Muse can send (each needs the pairing token):
 * - count(path)   -> how many files are in a directory.
 * - exists(path)  -> whether a given file exists.
 * - list(path)    -> files in a directory (name, size, date).
 * - send(path)    -> the file itself, so Muse can upload it wherever
 *                    the user asked (for example their Drive folder).
 *
 * Nothing is sent anywhere unless Muse asked for that exact command,
 * and the user approved directory access first.
 */
class BridgeCommandExecutor(private val context: Context) {

    private val anyDirectoryAccess = AnyDirectoryAccess()

    fun count(path: String): Int {
        val dir = File(path)
        return if (dir.isDirectory) dir.listFiles()?.size ?: 0 else 0
    }

    fun exists(path: String): Boolean = File(path).exists()

    fun list(path: String): List<ListedFile> {
        val dir = File(path)
        return if (dir.isDirectory) anyDirectoryAccess.listFiles(dir) else emptyList()
    }

    /** Returns the file Muse asked for, so Muse can upload it. */
    fun send(path: String): File? {
        val file = File(path)
        return if (file.isFile) file else null
    }
}
