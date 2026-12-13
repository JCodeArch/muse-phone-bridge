package com.jonathas.musebridge

import android.content.Context
import android.net.Uri
import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.googleapis.media.MediaHttpUploaderProgressListener
import com.google.api.client.http.InputStreamContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream

/** Upload interrompido de propósito (F-10/F-14): chave expirada,
 *  pareamento revogado, Wi-Fi caiu para dados móveis sem permissão
 *  ou sem rede. É RuntimeException, NÃO IOException, de propósito:
 *  o MediaHttpUploader trata IOException como falha de rede e
 *  tenta de novo com backoff — um aborto por expiração viraria
 *  "tentar outra vez" e o upload poderia concluir depois do
 *  corte. Exceção não-checada atravessa o uploader e para o
 *  upload na hora. [reason] é código curto interno. */
class UploadAbortedException(val reason: String) :
    RuntimeException("upload aborted: $reason")

/**
 * Uploads ONE file to a chosen Drive folder.
 *
 * - Chunked, resumable upload (MediaHttpUploader), so multi-GB game files
 *   survive a dropped connection.
 * - Reports progress (0.0–1.0) to the caller.
 * - Never uploads a file the user did not ask for, and never lists a
 *   folder the user did not grant.
 *
 * F-10/F-14 (Fase B): o stream de leitura confere um guarda
 * ([abortReason]) a cada leitura — o uploader lê em blocos de
 * 256 KB, então expiração/revogação/troca de rede interrompem o
 * upload no bloco seguinte, não só no próximo comando. O destino
 * (drive_folder_id) é validado em formato e, quando o Drive deixa
 * verificar, conferido como pasta acessível e não apagada.
 */
class DriveUpload(private val context: Context) {

    data class Progress(val uploadedBytes: Long, val totalBytes: Long)

    enum class DestinationCheck { OK, NOT_A_FOLDER, UNVERIFIABLE }

    companion object {
        /** Formato de ID do Drive: letras, dígitos, hífen e
         *  sublinhado (IDs reais têm 28–44 caracteres; a faixa é
         *  folgada para não recusar formato futuro), ou o alias
         *  "root" que a API aceita como pasta-mãe. Qualquer outra
         *  coisa — caminho, URL, texto com espaços, vazio — é
         *  recusada antes de qualquer chamada de rede. */
        private val FOLDER_ID_REGEX = Regex("^[A-Za-z0-9_\\-]{10,128}$")

        fun isValidFolderId(id: String): Boolean =
            id == "root" || FOLDER_ID_REGEX.matches(id)

        /** Política de rede do upload (F-14), pura para o espelho
         *  em Python: devolve o código do bloqueio ou null se pode
         *  enviar. [transports] são os transportes da rede ativa
         *  ("wifi", "cellular", "ethernet", "vpn", "other");
         *  conjunto vazio = sem rede detectável.
         *  - Sem rede: bloqueia sempre (antes deixava tentar e o
         *    uploader resumível insistia com backoff segurando a
         *    fila de comandos; agora o erro é imediato e claro).
         *  - Wi-Fi ou cabo: pode.
         *  - Só dados móveis: pode apenas se o dono liberou.
         *  - VPN/outro sem Wi-Fi nem celular: pode (comportamento
         *    anterior mantido; a VPN normalmente acompanha o
         *    transporte de baixo, que aparece junto na lista). */
        fun networkBlockReason(
            allowMobile: Boolean,
            transports: Set<String>
        ): String? {
            if (transports.isEmpty()) return "no_network"
            if ("wifi" in transports || "ethernet" in transports) {
                return null
            }
            if ("cellular" in transports) {
                return if (allowMobile) null
                else "mobile_data_not_allowed"
            }
            return null
        }
    }

    /** Stream que confere o guarda antes de cada leitura. O
     *  guarda devolve o código do aborto ou null para continuar;
     *  quem chama limita a frequência da conferência (rede e
     *  validade não mudam a cada bloco). */
    private class GuardedInputStream(
        input: InputStream,
        private val abortReason: () -> String?
    ) : FilterInputStream(input) {
        private fun check() {
            abortReason()?.let { throw UploadAbortedException(it) }
        }

        override fun read(): Int {
            check()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            check()
            return super.read(b, off, len)
        }
    }

    private fun doUpload(
        drive: Drive,
        metadata: File,
        content: InputStreamContent,
        fileSizeBytes: Long,
        onProgress: (Progress) -> Unit
    ): String {
        val request = drive.files().create(metadata, content)
        request.mediaHttpUploader.apply {
            isDirectUploadEnabled = false
            chunkSize = MediaHttpUploader.DEFAULT_CHUNK_SIZE // 256 KB
            progressListener = object : MediaHttpUploaderProgressListener {
                override fun progressChanged(uploader: MediaHttpUploader) {
                    onProgress(Progress(uploader.numBytesUploaded, fileSizeBytes))
                }
            }
        }
        return request.execute().id
    }

    /** Confere o destino quando o Drive permite verificar (F-14).
     *  Com o escopo DRIVE_FILE, uma pasta criada fora do app pode
     *  não ser legível por ele mesmo sendo aceita como pasta-mãe —
     *  nesse caso o resultado é UNVERIFIABLE e quem chama decide
     *  (o RelayService prossegue registrando, para não quebrar o
     *  fluxo legítimo de subir para a pasta que o Muse criou).
     *  Só NOT_A_FOLDER (verificado: não é pasta, ou está na
     *  lixeira) é recusa dura. "root" é sempre OK. */
    fun verifyDestination(
        drive: Drive,
        driveFolderId: String
    ): DestinationCheck {
        if (driveFolderId == "root") return DestinationCheck.OK
        return try {
            val meta = drive.files().get(driveFolderId)
                .setFields("id,mimeType,trashed")
                .execute()
            val isFolder =
                meta.mimeType == "application/vnd.google-apps.folder"
            if (isFolder && meta.trashed != true) {
                DestinationCheck.OK
            } else {
                DestinationCheck.NOT_A_FOLDER
            }
        } catch (_: Exception) {
            DestinationCheck.UNVERIFIABLE
        }
    }

    /** Apaga um arquivo que o app acabou de criar (escopo
     *  DRIVE_FILE permite). Usado quando o corte (expiração/
     *  revogação) é detectado depois de o upload já ter concluído
     *  no servidor: nenhum upload conclui após o corte detectado
     *  (F-10). Devolve se apagou; falha é registrada por quem
     *  chama, nunca escondida. */
    fun deleteFile(drive: Drive, driveFileId: String): Boolean {
        return try {
            drive.files().delete(driveFileId).execute()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun upload(
        drive: Drive,
        fileUri: Uri,
        fileName: String,
        fileSizeBytes: Long,
        driveFolderId: String,
        onProgress: (Progress) -> Unit
    ): String {
        require(isValidFolderId(driveFolderId)) {
            "invalid drive folder id"
        }
        val metadata = File().apply {
            name = fileName
            parents = listOf(driveFolderId)
        }
        val stream = BufferedInputStream(
            context.contentResolver.openInputStream(fileUri)
                ?: throw IllegalStateException("Could not open $fileName")
        )
        // use{}: o MediaHttpUploader não garante fechar o stream
        // em aborto/erro; sem isto cada upload vazava um descritor
        // até o GC.
        return stream.use {
            val content = InputStreamContent(null, it).apply {
                length = fileSizeBytes
            }
            doUpload(drive, metadata, content, fileSizeBytes, onProgress)
        }
    }

    /** Upload a plain file from storage (the relay's upload_to_drive
     *  command). [file] é o File canonicalizado validado pela
     *  guarda de caminho (F-12) — nunca reabrir o caminho cru.
     *  [abortReason] é conferido durante todo o upload (F-10). */
    fun uploadFile(
        drive: Drive,
        file: java.io.File,
        driveFolderId: String,
        abortReason: () -> String? = { null },
        onProgress: (Progress) -> Unit
    ): String {
        require(isValidFolderId(driveFolderId)) {
            "invalid drive folder id"
        }
        if (!BridgeCommandExecutor.stillValid(file)) {
            throw UploadAbortedException("path_changed")
        }
        val metadata = File().apply {
            name = file.name
            parents = listOf(driveFolderId)
        }
        // Tamanho lido uma vez: length do conteúdo e total do
        // progresso têm que ser o mesmo número mesmo se o arquivo
        // mudar durante o upload.
        val fileLength = file.length()
        val raw = BufferedInputStream(java.io.FileInputStream(file))
        return raw.use {
            val content = InputStreamContent(
                null, GuardedInputStream(it, abortReason)
            ).apply { length = fileLength }
            doUpload(drive, metadata, content, fileLength, onProgress)
        }
    }
}
