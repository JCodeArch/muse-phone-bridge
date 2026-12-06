package com.jonathas.musebridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * On-device extension point: Muse (through the paired Muse app on the
 * same phone) can ask this provider to count files, check whether a
 * file exists, list a directory, or open a file — all under the
 * all-files permission the user granted.
 *
 * URIs:
 * - content://com.jonathas.musebridge/count?path=<dir>
 * - content://com.jonathas.musebridge/exists?path=<file>
 * - content://com.jonathas.musebridge/list?path=<dir>
 * - content://com.jonathas.musebridge/file/<path...>  (openFile)
 *
 * Nothing leaves the phone through Drive or any server from here:
 * the file is handed to Muse on the device, and Muse uploads it.
 */
class MuseBridgeProvider : ContentProvider() {

    private lateinit var executor: BridgeCommandExecutor

    override fun onCreate(): Boolean {
        executor = BridgeCommandExecutor(requireContext())
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val path = uri.getQueryParameter("path") ?: return null
        return when (uri.pathSegments.firstOrNull()) {
            "count" -> MatrixCursor(arrayOf("count")).apply {
                addRow(arrayOf(executor.count(path)))
            }
            "exists" -> MatrixCursor(arrayOf("exists")).apply {
                addRow(arrayOf(if (executor.exists(path)) 1 else 0))
            }
            "list" -> MatrixCursor(arrayOf("name", "sizeBytes", "lastModifiedMs", "isFolder")).apply {
                executor.list(path).forEach {
                    addRow(arrayOf(it.name, it.sizeBytes, it.lastModifiedMs, if (it.isFolder) 1 else 0))
                }
            }
            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val path = "/" + uri.pathSegments.drop(1).joinToString("/")
        val file = executor.send(path) ?: throw FileNotFoundException(path)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
