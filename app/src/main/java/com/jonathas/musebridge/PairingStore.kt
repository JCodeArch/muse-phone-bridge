package com.jonathas.musebridge

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import java.util.Base64

/**
 * Pairing token: generated on the phone, shown once to the user, stored
 * encrypted. Revoking deletes it; the app then refuses all requests.
 *
 * Todas as operações passam por um lock ESTÁTICO: há várias
 * instâncias (MainActivity, RelayService, AssistSession) e várias
 * threads (main, OkHttp, comandos) lendo/gerando o token ao mesmo
 * tempo. Sem serializar, o check-then-act de token() tinha corrida:
 * duas threads viam "sem token", geravam chaves diferentes e a
 * última escrita vencia — a chave mostrada na tela podia não ser a
 * guardada/conectada, justamente na revogação (main gera a nova
 * enquanto uma thread de comando confere o hash da fila). O lock é
 * do companion porque instâncias diferentes precisam do MESMO.
 */
class PairingStore(context: Context) {

    companion object {
        private val lock = Any()
    }

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "muse_bridge_pairing",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun token(): String = synchronized(lock) {
        prefs.getString("pairing_token", null) ?: run {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            prefs.edit().putString("pairing_token", token).apply()
            token
        }
    }

    /** Validade da chave.
     *
     * A duração escolhida (0 = sem expiração) fica guardada, mas o
     * countdown só começa na primeira conexão do Muse: até lá, a chave
     * está válida e esperando. Quando o tempo acaba, o acesso é cortado.
     */
    fun setExpiry(durationMs: Long) {
        synchronized(lock) {
            // Uma escrita só: duração e prazo mudam juntos, sem
            // janela em que isExpired() lê duração nova com prazo
            // velho (ou o contrário) de outra thread.
            val editor = prefs.edit()
                .putLong("expiry_duration_ms", durationMs)
            if (durationMs <= 0) {
                editor.putLong("expires_at", 0L)
            } else if (prefs.getLong("expires_at", 0L) != 0L) {
                // Já estava contando: recomeça a contagem a partir de agora.
                editor.putLong(
                    "expires_at",
                    System.currentTimeMillis() + durationMs
                )
            }
            editor.apply()
        }
    }

    fun expiryDurationMs(): Long = synchronized(lock) {
        prefs.getLong("expiry_duration_ms", 0L)
    }

    fun expiresAt(): Long = synchronized(lock) {
        prefs.getLong("expires_at", 0L)
    }

    fun countdownStarted(): Boolean = expiresAt() != 0L

    /** Começa o countdown na primeira conexão do Muse. */
    fun startCountdownIfNeeded(): Boolean = synchronized(lock) {
        val duration = prefs.getLong("expiry_duration_ms", 0L)
        if (duration <= 0 || prefs.getLong("expires_at", 0L) != 0L) {
            false
        } else {
            prefs.edit()
                .putLong("expires_at", System.currentTimeMillis() + duration)
                .apply()
            true
        }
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
        synchronized(lock) {
            prefs.edit().remove("pairing_token").remove("expires_at")
                .remove("expiry_duration_ms").apply()
        }
    }
}
