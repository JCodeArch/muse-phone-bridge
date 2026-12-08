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
 * - mkdir(path)   -> create a directory (parents included).
 * - move(src, dest) -> move or rename a file or directory.
 * - delete(path)  -> delete a file or an EMPTY directory.
 * - search(path, query) -> files in a directory whose name contains
 *                    the query (case-insensitive), across the whole
 *                    folder, not just the first 100.
 *
 * Listing is paginated: list(path, offset) returns 100 entries at a
 * time, always in the same name order, so Muse can read a whole
 * folder of any size by paging through it.
 *
 * SECURITY: every path is resolved to its canonical form and must
 * stay inside the user's shared storage (/storage/emulated/0).
 * Anything outside it — system directories, other apps' private
 * data, ".." escaping the root — is refused. Write operations can
 * never target the storage root itself, never overwrite an existing
 * file, and delete never removes a non-empty directory. Nothing is
 * sent anywhere unless Muse asked for that exact command, and the
 * user approved directory access first.
 */
class BridgeCommandExecutor(private val context: Context) {

    private val anyDirectoryAccess = AnyDirectoryAccess()

    data class OpResult(val ok: Boolean, val error: String? = null)

    companion object {
        private const val ALLOWED_ROOT = "/storage/emulated/0"

        /** Canonical path inside the shared storage, or null when the
         *  path escapes it ("/..", symlinks, system paths). */
        fun safeFile(path: String): File? {
            return try {
                val root = File(ALLOWED_ROOT).canonicalFile
                val file = File(path).canonicalFile
                if (file == root || file.path.startsWith(root.path + "/")) file
                else null
            } catch (_: Exception) {
                null
            }
        }

        /** Write target: inside the root, never the root itself. */
        fun safeTarget(path: String): File? {
            val file = safeFile(path) ?: return null
            return if (file != File(ALLOWED_ROOT).canonicalFile) file else null
        }
    }

    fun count(path: String): Int {
        val dir = safeFile(path) ?: return 0
        return if (dir.isDirectory) dir.listFiles()?.size ?: 0 else 0
    }

    fun exists(path: String): Boolean {
        val file = safeFile(path) ?: return false
        return file.exists()
    }

    fun list(path: String): List<ListedFile> {
        val dir = safeFile(path) ?: return emptyList()
        return if (dir.isDirectory) anyDirectoryAccess.listFiles(dir) else emptyList()
    }

    /** Files whose name contains the query, across the whole folder.
     *  The listing cap of 100 does not apply to what is searched,
     *  only to how many matches come back at once. */
    fun search(path: String, query: String): List<ListedFile> {
        if (query.isBlank()) return emptyList()
        val needle = query.lowercase()
        return list(path).filter { it.name.lowercase().contains(needle) }
    }

    /** Returns the file Muse asked for, so Muse can upload it. */
    fun send(path: String): File? {
        val file = safeFile(path) ?: return null
        return if (file.isFile) file else null
    }

    /** Create a directory (with parents). Idempotent: if it already
     *  exists as a directory, that is success. */
    fun mkdir(path: String): OpResult {
        val dir = safeTarget(path)
            ?: return OpResult(false, "path_not_allowed")
        if (dir.isDirectory) return OpResult(true)
        if (dir.exists()) return OpResult(false, "already exists as a file")
        return if (dir.mkdirs()) OpResult(true)
        else OpResult(false, "could not create directory")
    }

    /** Move or rename a file or directory. Never overwrites, never
     *  moves a directory into itself. */
    fun move(src: String, dest: String): OpResult {
        val from = safeTarget(src)
            ?: return OpResult(false, "path_not_allowed")
        val to = safeTarget(dest)
            ?: return OpResult(false, "path_not_allowed")
        if (!from.exists()) return OpResult(false, "source does not exist")
        if (to.exists()) return OpResult(false, "destination already exists")
        if (from.isDirectory && to.path.startsWith(from.path + "/")) {
            return OpResult(false, "cannot move a directory into itself")
        }
        val parent = to.parentFile
        if (parent != null && !parent.isDirectory) {
            return OpResult(false, "destination folder does not exist")
        }
        return if (from.renameTo(to)) OpResult(true)
        else OpResult(false, "could not move")
    }

    /** Delete a file or an EMPTY directory. Non-empty directories,
     *  and the storage root itself, are always refused. */
    fun delete(path: String): OpResult {
        val file = safeTarget(path)
            ?: return OpResult(false, "path_not_allowed")
        if (!file.exists()) return OpResult(false, "does not exist")
        if (file.isDirectory && (file.listFiles()?.isNotEmpty() == true)) {
            return OpResult(false, "directory is not empty")
        }
        return if (file.delete()) OpResult(true)
        else OpResult(false, "could not delete")
    }
}
