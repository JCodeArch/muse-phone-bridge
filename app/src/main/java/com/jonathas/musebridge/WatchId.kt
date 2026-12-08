package com.jonathas.musebridge

import android.content.Context
import java.util.UUID

/**
 * ID de monitoramento (watch_id): um UUID aleatório gerado uma vez e
 * guardado em "bridge_prefs". Ele NÃO é segredo e NÃO dá acesso a
 * nada: só identifica este aparelho para a consulta de presença
 * (GET /presence/<watch_id> no relay), que responde apenas
 * online true/false. O token de pareamento continua sendo o único
 * segredo e nunca entra no monitoramento — nem no hello, nem no
 * endpoint de presença, nem em nenhum arquivo do Muse.
 */
object WatchId {
    private const val KEY = "watch_id"

    fun get(context: Context): String {
        val prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY, null)
        if (existing != null) return existing
        val fresh = UUID.randomUUID().toString()
        prefs.edit().putString(KEY, fresh).apply()
        return fresh
    }
}
