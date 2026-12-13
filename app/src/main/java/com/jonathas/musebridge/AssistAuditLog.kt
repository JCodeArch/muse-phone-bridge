package com.jonathas.musebridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Log das ações da assistência remota (Frente A, Fase 2). Separado
 *  do ActivityLog comum e do SessionAuditLog: append-only com hash
 *  encadeado, SEM botão de limpar — mesmo padrão do SessionAuditLog.
 *
 *  Cada entrada guarda `hash` = HMAC encadeado com segredo e
 *  âncora (AuditChain, F-07) sobre prev + ts + seq + session_id +
 *  cmd + package + node_text + result, onde `prev` é o hash da
 *  entrada anterior. Apagar, editar ou truncar o rabo quebra a
 *  cadeia e o `verifyChain()` detecta (chamadores: snapshot P1-2
 *  e abertura do RelayService). Entradas anteriores à migração
 *  verificam pela regra antiga (SHA-256 sem seq).
 *
 *  Cada entrada: timestamp, session_id, comando, pacote, texto do nó
 *  tocado (sem conteúdo sensível: já redigido/truncado) e resultado.
 *  NUNCA o dump completo, nunca senhas, códigos ou tokens. O limite
 *  é 1000 entradas: ao passar disso, as mais antigas saem e a
 *  verificação passa a valer a partir da primeira entrada guardada.
 */
object AssistAuditLog {
    private const val PREFS = "muse_bridge_assist_audit"
    private const val KEY = "entries"
    private const val ANCHOR_NAME = "assist"
    private const val MAX = 1000

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    data class Entry(
        val ts: Long,
        val sessionId: String,
        val cmd: String,
        val packageName: String,
        val nodeText: String,
        val result: String,
        val prev: String,
        val hash: String,
        val seq: Long = 0L
    )

    private fun payload(
        prev: String, ts: Long, seq: Long, sessionId: String,
        cmd: String, packageName: String, nodeText: String,
        result: String
    ): String =
        "$prev|$ts|$seq|$sessionId|$cmd|$packageName|$nodeText|$result"

    @Synchronized
    fun log(
        context: Context,
        sessionId: String,
        cmd: String,
        packageName: String,
        nodeText: String,
        result: String
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val last = if (arr.length() == 0) null
            else arr.getJSONObject(arr.length() - 1)
        val prev = last?.optString("hash", "GENESIS") ?: "GENESIS"
        val seq = AuditChain.nextSeq(
            context, ANCHOR_NAME, last?.optLong("seq", 0L) ?: 0L
        )
        val ts = System.currentTimeMillis()
        val cleanNodeText = AssistPolicy.redactSixDigitCodes(nodeText.take(100))
        val hash = AuditChain.mac(
            context,
            payload(prev, ts, seq, sessionId, cmd, packageName,
                cleanNodeText, result)
        )
        arr.put(JSONObject().apply {
            put("ts", ts)
            put("session_id", sessionId)
            put("cmd", cmd)
            put("package", packageName)
            put("node_text", cleanNodeText)
            put("result", result)
            put("prev", prev)
            put("hash", hash)
            put("seq", seq)
        })
        while (arr.length() > MAX) arr.remove(0)
        prefs.edit().putString(KEY, arr.toString()).commit()
        AuditChain.setAnchor(context, ANCHOR_NAME, seq, hash)
    }

    fun entries(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Entry(
                    o.getLong("ts"), o.optString("session_id", ""),
                    o.optString("cmd", ""), o.optString("package", ""),
                    o.optString("node_text", ""), o.optString("result", ""),
                    o.optString("prev", ""), o.optString("hash", ""),
                    o.optLong("seq", 0L)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Verifica a cadeia: HMAC de cada entrada nova (SHA antigo
     *  nas anteriores à migração), encadeamento prev/hash e a
     *  âncora (truncamento, log apagado, buraco de seq). A
     *  primeira entrada guardada pode ter a cabeça truncada pelo
     *  limite de 1000, por isso só o encadeamento a partir da
     *  segunda é verificado. */
    fun verifyChain(context: Context): Boolean {
        val list = entries(context)
        for (i in list.indices) {
            val e = list[i]
            val recomputed = if (e.seq > 0) {
                AuditChain.mac(
                    context,
                    payload(e.prev, e.ts, e.seq, e.sessionId, e.cmd,
                        e.packageName, e.nodeText, e.result)
                )
            } else {
                sha256Hex(
                    "${e.prev}|${e.ts}|${e.sessionId}|${e.cmd}|" +
                        "${e.packageName}|${e.nodeText}|${e.result}"
                )
            }
            if (recomputed != e.hash) return false
            if (i > 0 && e.prev != list[i - 1].hash) return false
        }
        return AuditChain.anchorOk(
            context, ANCHOR_NAME,
            list.map { it.seq }, list.map { it.hash }
        )
    }
}
