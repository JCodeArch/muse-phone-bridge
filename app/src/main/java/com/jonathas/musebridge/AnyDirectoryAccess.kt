package com.jonathas.musebridge

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * One entry of a directory listing: name, size and last-modified —
 * no content leaves the phone through this type. (Lived in
 * FileListing.kt, deleted as dead code in F-17; the data class is
 * very much alive — AnyDirectoryAccess and BridgeCommandExecutor
 * return it — so it lives here now. Deleting it broke the build.)
 */
data class ListedFile(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val uri: String,
    val isFolder: Boolean
)

/**
 * Any-directory access (V2 permission model).
 *
 * When the user grants "All files access" in Android Settings, the app
 * can read any directory on shared storage with the plain File API —
 * not only folders picked with the folder picker.
 * Other apps' private data stays out of reach, by Android design.
 */
class AnyDirectoryAccess {

    fun hasAllFilesAccess(): Boolean =
        Environment.isExternalStorageManager()

    /** Every top-level directory the user can browse, for the in-app list. */
    fun topLevelDirectories(): List<File> {
        val root = Environment.getExternalStorageDirectory()
        return root.listFiles()?.filter { it.isDirectory }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    fun listFiles(directory: File): List<ListedFile> {
        return directory.listFiles()?.mapNotNull { file ->
            ListedFile(
                name = file.name,
                sizeBytes = if (file.isFile) file.length() else 0L,
                lastModifiedMs = file.lastModified(),
                uri = file.absolutePath,
                isFolder = file.isDirectory
            )
        }?.sortedBy { it.name.lowercase() } ?: emptyList()
    }
}
