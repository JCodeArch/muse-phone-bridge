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
 *
 * F-12 (Fase B): dentro da raiz, as subárvores de dados de OUTROS
 * apps são recusadas para todo comando (ver BLOCKED_PREFIXES), e
 * toda operação abre/mexe no File CANONICALIZADO devolvido pela
 * guarda — nunca no caminho cru que veio do comando. Antes de
 * mover/apagar/criar, o caminho é reconferido (stillValid): se um
 * link simbólico foi trocado entre a conferência e a operação e o
 * destino canonicalizado mudou (ou caiu numa área bloqueada/fora
 * da raiz), a operação é recusada com "path_changed". Resta uma
 * janela teórica entre a reconferência e a chamada ao sistema de
 * arquivos (a API File não tem abertura atômica sem seguir links);
 * ela exige um app local com escrita naquela pasta acertando o
 * instante — registrado como resíduo, não dramatizado.
 */
class BridgeCommandExecutor(private val context: Context) {

    private val anyDirectoryAccess = AnyDirectoryAccess()

    data class OpResult(val ok: Boolean, val error: String? = null)

    companion object {
        private const val ALLOWED_ROOT = "/storage/emulated/0"

        /** Subárvores dentro da raiz recusadas para TODO comando
         *  (F-12), como prefixos de segmentos relativos à raiz,
         *  comparados sem diferenciar maiúsculas:
         *  - Android/data: dados externos de outros apps (caches,
         *    bancos e arquivos de sessão que o app dono guardou
         *    fora da área privada dele). Não é conteúdo do usuário
         *    no sentido das pastas dele (fotos, documentos, ROMs
         *    ficam em pastas próprias, ex.: "Emulador /Roms").
         *  - Android/obb: arquivos de expansão de outros apps.
         *  - .android_secure: área legada de apps movidos ao cartão.
         *  Fora da lista de propósito: Android/media (é onde os
         *  mensageiros guardam mídia DO usuário — backup legítimo),
         *  DCIM/Download/Documentos (conteúdo do usuário; a
         *  fronteira ali é o pareamento, não esta lista) e lixeiras
         *  de gerenciadores de arquivo (recuperar um arquivo apagado
         *  é uso legítimo). Se um emulador guardar ROMs/saves dentro
         *  de Android/data, o caminho é mover para uma pasta própria
         *  do usuário — decisão registrada, revisável pelo dono. */
        private val BLOCKED_PREFIXES = listOf(
            listOf("android", "data"),
            listOf("android", "obb"),
            listOf(".android_secure")
        )

        /** O caminho canonicalizado cai numa subárvore bloqueada? */
        fun isBlocked(canonical: File): Boolean {
            val root = File(ALLOWED_ROOT).canonicalFile
            if (canonical == root) return false
            if (!canonical.path.startsWith(root.path + "/")) return false
            val segments = canonical.path
                .removePrefix(root.path + "/")
                .split("/")
                .map { it.lowercase() }
            return BLOCKED_PREFIXES.any { prefix ->
                segments.size >= prefix.size &&
                    segments.subList(0, prefix.size) == prefix
            }
        }

        /** Canonical path inside the shared storage, or null when the
         *  path escapes it ("/..", symlinks, system paths) or falls
         *  in a blocked subtree (F-12). Quem chama DEVE operar neste
         *  File devolvido, nunca reabrir o caminho cru. */
        fun safeFile(path: String): File? {
            return try {
                val root = File(ALLOWED_ROOT).canonicalFile
                val file = File(path).canonicalFile
                val inside = file == root ||
                    file.path.startsWith(root.path + "/")
                if (inside && !isBlocked(file)) file else null
            } catch (_: Exception) {
                null
            }
        }

        /** Write target: inside the root, never the root itself. */
        fun safeTarget(path: String): File? {
            val file = safeFile(path) ?: return null
            return if (file != File(ALLOWED_ROOT).canonicalFile) file else null
        }

        /** Reconferência anti-troca (F-12): o File canonicalizado
         *  validado continua canonicalizando para ele mesmo (e fora
         *  das áreas bloqueadas) no instante da operação? Um link
         *  simbólico trocado no caminho faz a canonicalização cair
         *  em outro lugar e a operação é recusada. */
        fun stillValid(canonical: File): Boolean =
            safeFile(canonical.path) == canonical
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
        if (!stillValid(dir)) return OpResult(false, "path_changed")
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
        if (!stillValid(from) || !stillValid(to)) {
            return OpResult(false, "path_changed")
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
        if (!stillValid(file)) return OpResult(false, "path_changed")
        return if (file.delete()) OpResult(true)
        else OpResult(false, "could not delete")
    }
}
