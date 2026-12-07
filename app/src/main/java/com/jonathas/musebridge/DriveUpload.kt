package com.jonathas.musebridge

import android.content.Context
import android.net.Uri
import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.googleapis.media.MediaHttpUploaderProgressListener
import com.google.api.client.http.InputStreamContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import java.io.BufferedInputStream

/**
 * Uploads ONE file to a chosen Drive folder.
 *
 * - Chunked, resumable upload (MediaHttpUploader), so multi-GB game files
 *   survive a dropped connection.
 * - Reports progress (0.0–1.0) to the caller.
 * - Never uploads a file the user did not ask for, and never lists a
 *   folder the user did not grant.
 */
class DriveUpload(private val context: Context) {

    data class Progress(val uploadedBytes: Long, val totalBytes: Long)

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

    fun upload(
        drive: Drive,
        fileUri: Uri,
        fileName: String,
        fileSizeBytes: Long,
        driveFolderId: String,
        onProgress: (Progress) -> Unit
    ): String {
        val metadata = File().apply {
            name = fileName
            parents = listOf(driveFolderId)
        }
        val stream = BufferedInputStream(
            context.contentResolver.openInputStream(fileUri)
                ?: throw IllegalStateException("Could not open $fileName")
        )
        val content = InputStreamContent(null, stream).apply {
            length = fileSizeBytes
        }
        return doUpload(drive, metadata, content, fileSizeBytes, onProgress)
    }

    /** Upload a plain file from storage (the relay's upload_to_drive command). */
    fun uploadFile(
        drive: Drive,
        file: java.io.File,
        driveFolderId: String,
        onProgress: (Progress) -> Unit
    ): String {
        val metadata = File().apply {
            name = file.name
            parents = listOf(driveFolderId)
        }
        val content = InputStreamContent(
            null, BufferedInputStream(java.io.FileInputStream(file))
        ).apply { length = file.length() }
        return doUpload(drive, metadata, content, file.length(), onProgress)
    }
}
