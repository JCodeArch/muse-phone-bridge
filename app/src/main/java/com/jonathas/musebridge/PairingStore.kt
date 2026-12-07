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

    /** Validade da chave: 0 = sem expiração. */
    fun setExpiry(durationMs: Long) {
        val expiresAt = if (durationMs <= 0) 0L else System.currentTimeMillis() + durationMs
        prefs.edit().putLong("expires_at", expiresAt).apply()
    }

    fun expiresAt(): Long = prefs.getLong("expires_at", 0L)

    fun isExpired(): Boolean {
        val expiresAt = expiresAt()
        return expiresAt != 0L && System.currentTimeMillis() > expiresAt
    }

    /** Tempo restante em ms; 0 quando sem expiração ou já expirada. */
    fun remainingMs(): Long {
        val expiresAt = expiresAt()
        if (expiresAt == 0L) return 0L
        return (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun revoke() {
        prefs.edit().remove("pairing_token").remove("expires_at").apply()
    }
}
