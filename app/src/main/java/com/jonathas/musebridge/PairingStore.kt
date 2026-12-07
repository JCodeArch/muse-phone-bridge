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

    /** Validade da chave.
     *
     * A duração escolhida (0 = sem expiração) fica guardada, mas o
     * countdown só começa na primeira conexão do Muse: até lá, a chave
     * está válida e esperando. Quando o tempo acaba, o acesso é cortado.
     */
    fun setExpiry(durationMs: Long) {
        prefs.edit().putLong("expiry_duration_ms", durationMs).apply()
        if (durationMs <= 0) {
            prefs.edit().putLong("expires_at", 0L).apply()
        } else if (expiresAt() != 0L) {
            // Já estava contando: recomeça a contagem a partir de agora.
            prefs.edit().putLong("expires_at", System.currentTimeMillis() + durationMs).apply()
        }
    }

    fun expiryDurationMs(): Long = prefs.getLong("expiry_duration_ms", 0L)

    fun expiresAt(): Long = prefs.getLong("expires_at", 0L)

    fun countdownStarted(): Boolean = expiresAt() != 0L

    /** Começa o countdown na primeira conexão do Muse. */
    fun startCountdownIfNeeded(): Boolean {
        if (expiryDurationMs() <= 0 || expiresAt() != 0L) return false
        prefs.edit().putLong("expires_at", System.currentTimeMillis() + expiryDurationMs()).apply()
        return true
    }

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
        prefs.edit().remove("pairing_token").remove("expires_at").remove("expiry_duration_ms").apply()
    }
}
