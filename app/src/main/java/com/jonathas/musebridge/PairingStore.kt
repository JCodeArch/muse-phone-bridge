package com.jonathas.musebridge

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import java.util.Base64

/**
 * Pairing token: generated on the phone, shown once to the user, stored
 * encrypted. Revoking deletes it; the app then refuses all requests.
 */
class PairingStore(context: Context) {

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "muse_bridge_pairing",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun token(): String {
        return prefs.getString("pairing_token", null) ?: run {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            prefs.edit().putString("pairing_token", token).apply()
            token
        }
    }

    fun isValid(candidate: String): Boolean =
        candidate.isNotBlank() && candidate == prefs.getString("pairing_token", null)

    fun revoke() {
        prefs.edit().remove("pairing_token").apply()
    }
}
