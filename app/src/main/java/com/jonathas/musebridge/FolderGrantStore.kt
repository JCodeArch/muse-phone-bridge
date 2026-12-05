package com.jonathas.musebridge

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Folder grants from the Android folder picker (SAF).
 * Only URIs stored here are readable. Removing a grant releases the
 * persistable permission Android gave the app for that folder.
 */
class FolderGrantStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("muse_bridge_folders", Context.MODE_PRIVATE)

    fun add(uri: Uri) {
        val granted = all().toMutableSet()
        granted.add(uri.toString())
        prefs.edit().putStringSet("folders", granted).apply()
    }

    fun all(): Set<String> = prefs.getStringSet("folders", emptySet()) ?: emptySet()

    fun remove(uri: Uri) {
        context.contentResolver.releasePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        val granted = all().toMutableSet()
        granted.remove(uri.toString())
        prefs.edit().putStringSet("folders", granted).apply()
    }
}
