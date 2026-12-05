package com.jonathas.musebridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile

/**
 * Lists the files inside one granted folder (SAF tree URI).
 * Returns only name, size and last-modified — no content leaves the phone.
 */
data class ListedFile(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val uri: String,
    val isFolder: Boolean
)

class FileListing(private val context: android.content.Context) {

    fun list(folderUri: Uri): List<ListedFile> {
        val root = DocumentFile.fromTreeUri(context, folderUri) ?: return emptyList()
        return root.listFiles().mapNotNull { file ->
            ListedFile(
                name = file.name ?: return@mapNotNull null,
                sizeBytes = file.length(),
                lastModifiedMs = file.lastModified(),
                uri = file.uri.toString(),
                isFolder = file.isDirectory
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** Resolve a single file inside a granted folder by name. */
    fun find(folderUri: Uri, fileName: String): DocumentFile? {
        val root = DocumentFile.fromTreeUri(context, folderUri) ?: return null
        return root.findFile(fileName)
    }
}
