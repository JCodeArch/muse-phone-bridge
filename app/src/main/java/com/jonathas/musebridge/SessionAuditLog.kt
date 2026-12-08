package com.jonathas.musebridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Log de auditoria da sessão (Fase 0, V-E). Separado do ActivityLog
 *  comum: append-only com hash encadeado, SEM botão de limpar.
 *
 *  Cada entrada guarda `hash = SHA-256(prev + ts + event + detail)`,
 *  onde `prev` é o hash da entrada anterior. Apagar ou editar uma
 *  entrada quebra a cadeia e o `verifyChain()` detecta. A primeira
 *  entrada guardada tem `prev = "GENESIS"`.
 *
 *  O log guarda só eventos de segurança (troca de chaves, recusas,
 *  replay, rate limit, blobs inválidos) — nunca conteúdo de arquivos,
 *  dumps de tela, tokens ou chaves. As ações de assistência (Fases
 *  1–4) vão registrar aqui também. O limite é 1000 entradas: ao
 *  passar disso, as mais antigas saem e a verificação passa a valer
 *  a partir da primeira entrada guardada.
 *
 *  O ActivityLog comum continua existindo, com o botão de limpar,
 *  para o histórico visível ao usuário. Este log não aparece na
 *  interface ainda (a tela de histórico dele vem na Fase 2); ele já
 *  registra desde a Fase 0 para a trilha não começar vazia.
 */
object SessionAuditLog {
    private const val PREFS = "muse_bridge_session_audit"
    private const val KEY = "entries"
    private const val MAX = 1000

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    data class Entry(
        val ts: Long,
        val event: String,
        val detail: String,
        val prev: String,
        val hash: String
    )

    @Synchronized
    fun log(context: Context, event: String, detail: String = "") {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val prev = if (arr.length() == 0) "GENESIS"
            else arr.getJSONObject(arr.length() - 1).optString("hash", "GENESIS")
        val ts = System.currentTimeMillis()
        val hash = sha256Hex("$prev|$ts|$event|$detail")
        arr.put(JSONObject().apply {
            put("ts", ts)
            put("event", event)
            put("detail", detail)
            put("prev", prev)
            put("hash", hash)
        })
        while (arr.length() > MAX) arr.remove(0)
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun entries(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Entry(
                    o.getLong("ts"), o.getString("event"),
                    o.optString("detail", ""), o.optString("prev", ""),
                    o.optString("hash", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Verifica a cadeia: o hash de cada entrada é recomputado e cada
     *  entrada aponta para o hash da anterior. A primeira entrada
     *  guardada pode ter a cabeça truncada pelo limite de 1000, por
     *  isso só o encadeamento a partir da segunda é verificado. */
    fun verifyChain(context: Context): Boolean {
        val list = entries(context)
        for (i in list.indices) {
            val e = list[i]
            if (sha256Hex("${e.prev}|${e.ts}|${e.event}|${e.detail}") != e.hash) {
                return false
            }
            if (i > 0 && e.prev != list[i - 1].hash) return false
        }
        return true
    }
}
