package com.jonathas.musebridge

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/**
 * ID de monitoramento (watch_id): um UUID aleatório que identifica
 * este aparelho para a consulta de presença (GET /presence/<id>),
 * que responde apenas online true/false. Ele NÃO dá acesso a
 * arquivos nem substitui a chave de pareamento — mas quem o conhece
 * consegue sondar o padrão online/offline do aparelho (F-15), então:
 *
 * - fica guardado em prefs criptografadas (mesmo esquema do
 *   PairingStore), não mais em prefs comuns;
 * - a aba Início o mostra oculto por padrão, como a chave;
 * - pode ser trocado manualmente (rotate): o ID antigo para de
 *   receber presença e o monitoramento precisa do ID novo.
 *
 * Migração: na primeira leitura, um ID antigo em "bridge_prefs"
 * (prefs comuns) é movido para as prefs criptografadas e apagado de
 * lá — o ID NÃO muda na migração, para o watcher já configurado
 * continuar funcionando. Se as prefs criptografadas não abrirem
 * (falha de Keystore), cai para as prefs comuns em vez de quebrar a
 * presença: o ID não é segredo de acesso, disponibilidade vence.
 *
 * O contrato com o servidor não muda: o telefone continua enviando
 * o mesmo UUID no hello e a consulta continua sendo
 * GET /presence/<watch_id> (muse_relay_watch.py intacto).
 */
object WatchId {
    private const val KEY = "watch_id"
    private const val LEGACY_PREFS = "bridge_prefs"
    private const val ENCRYPTED_PREFS = "muse_bridge_watch"

    private fun encryptedPrefs(context: Context): SharedPreferences? =
        try {
            EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_PREFS,
                MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            null
        }

    @Synchronized
    fun get(context: Context): String {
        val legacy = context.getSharedPreferences(
            LEGACY_PREFS, Context.MODE_PRIVATE
        )
        val encrypted = encryptedPrefs(context)
        if (encrypted == null) {
            // Fallback documentado acima: sem prefs criptografadas,
            // o comportamento é o antigo (prefs comuns).
            return legacy.getString(KEY, null) ?: run {
                val fresh = UUID.randomUUID().toString()
                legacy.edit().putString(KEY, fresh).apply()
                fresh
            }
        }
        encrypted.getString(KEY, null)?.let { return it }
        // Migração sem trocar o ID: watcher configurado não quebra.
        val migrated = legacy.getString(KEY, null)
        val id = migrated ?: UUID.randomUUID().toString()
        encrypted.edit().putString(KEY, id).apply()
        if (migrated != null) legacy.edit().remove(KEY).apply()
        return id
    }

    /** Gera um ID novo (rotação manual, F-15). Vale a partir do
     *  próximo hello — a tela orienta tocar em Reconectar e
     *  atualizar o monitoramento com o ID novo. */
    @Synchronized
    fun rotate(context: Context): String {
        val fresh = UUID.randomUUID().toString()
        val legacy = context.getSharedPreferences(
            LEGACY_PREFS, Context.MODE_PRIVATE
        )
        val encrypted = encryptedPrefs(context)
        if (encrypted != null) {
            encrypted.edit().putString(KEY, fresh).apply()
            legacy.edit().remove(KEY).apply()
        } else {
            legacy.edit().putString(KEY, fresh).apply()
        }
        return fresh
    }
}
