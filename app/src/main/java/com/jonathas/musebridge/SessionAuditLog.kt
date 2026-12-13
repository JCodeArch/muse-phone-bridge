package com.jonathas.musebridge

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Cadeia de auditoria com segredo e âncora (F-07, Fase B).
 *
 *  Antes: hash SHA-256 sem segredo sobre prefs comuns. Quem escreve
 *  nas prefs do app recalculava a cadeia inteira, apagar o rabo do
 *  log era invisível, e inundar com eventos baratos expulsava a
 *  evidência antiga pelo teto de 1000.
 *
 *  Agora cada entrada nova guarda
 *  `hash = HMAC-SHA256(segredo, prev|ts|seq|…)` e um `seq`
 *  monotônico. O segredo (32 bytes aleatórios) e a ÂNCORA
 *  (último seq + último hash de cada log) moram em
 *  EncryptedSharedPreferences com MasterKey do Keystore — o mesmo
 *  cofre do token de pareamento, arquivo separado. Consequências:
 *  - reescrever entradas sem o segredo quebra o HMAC;
 *  - apagar o rabo (ou o log inteiro) diverge da âncora;
 *  - o teto de 1000 continua, mas o seq denuncia quantas entradas
 *    saíram pela cabeça e a âncora amarra o rabo.
 *  Quem tem root/Keystore continua fora do modelo (premissa do
 *  documento de segurança); o alvo é adulteração silenciosa por
 *  quem só alcança as prefs comuns, e truncamento por inundação.
 *
 *  Migração: entradas antigas (sem seq) verificam pela regra antiga
 *  (SHA-256) e a primeira entrada nova encadeia no hash da última
 *  antiga. O trecho antigo continua reescrevível como antes — não
 *  há como assinar o passado —, mas a partir da primeira entrada
 *  nova a âncora cobre o rabo inteiro, inclusive o tamanho do
 *  trecho antigo retido.
 *
 *  Escrita com commit() (síncrona) nas entradas e na âncora: com
 *  apply() dos dois lados, matar o processo entre as duas escritas
 *  deixaria âncora à frente das entradas e a verificação acusaria
 *  quebra falsa. Audit não é caminho quente (inundação é agregada,
 *  F-08); integridade vale mais que os milissegundos do commit. */
object AuditChain {
    private const val PREFS = "muse_bridge_audit_anchor"
    private const val KEY_SECRET = "chain_secret"

    @Volatile
    private var cachedSecret: ByteArray? = null

    @Volatile
    private var cachedPrefs: android.content.SharedPreferences? = null

    /** Cofre em cache: recriar EncryptedSharedPreferences +
     *  MasterKey (Keystore) a cada anchor()/setAnchor() custava
     *  duas aberturas de cofre por entrada de auditoria, sob o
     *  @Synchronized do log. applicationContext evita segurar
     *  Activity/Service no cache estático. */
    private fun prefs(context: Context):
        android.content.SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            val appContext = context.applicationContext
            val created = EncryptedSharedPreferences.create(
                appContext,
                PREFS,
                MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences
                    .PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences
                    .PrefValueEncryptionScheme.AES256_GCM
            )
            cachedPrefs = created
            return created
        }
    }

    private fun secret(context: Context): ByteArray {
        cachedSecret?.let { return it }
        synchronized(this) {
            cachedSecret?.let { return it }
            val p = prefs(context)
            val stored = p.getString(KEY_SECRET, null)
            val bytes = if (stored != null) {
                Base64.getDecoder().decode(stored)
            } else {
                ByteArray(32).also { SecureRandom().nextBytes(it) }.also {
                    // commit: perder o segredo depois de assinar
                    // entradas faria a cadeia parecer adulterada.
                    p.edit().putString(
                        KEY_SECRET, Base64.getEncoder().encodeToString(it)
                    ).commit()
                }
            }
            cachedSecret = bytes
            return bytes
        }
    }

    /** HMAC-SHA256 em hex do payload já montado pelo log dono. */
    fun mac(context: Context, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret(context), "HmacSHA256"))
        val digest = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Âncora (seq, hash) do log [name], ou null se ele nunca
     *  registrou entrada no formato novo. */
    fun anchor(context: Context, name: String): Pair<Long, String>? {
        val p = prefs(context)
        val seq = p.getLong("anchor_seq_$name", 0L)
        val hash = p.getString("anchor_hash_$name", null)
        return if (seq > 0 && hash != null) seq to hash else null
    }

    fun setAnchor(context: Context, name: String, seq: Long, hash: String) {
        prefs(context).edit()
            .putLong("anchor_seq_$name", seq)
            .putString("anchor_hash_$name", hash)
            .commit()
    }

    /** Próximo seq: maior entre a âncora e a última entrada
     *  guardada, mais um. Se o rabo foi apagado, o seq pula —
     *  o salto fica visível na verificação. */
    fun nextSeq(context: Context, name: String, lastEntrySeq: Long): Long {
        val anchorSeq = anchor(context, name)?.first ?: 0L
        return maxOf(anchorSeq, lastEntrySeq) + 1
    }

    /** Conferência da âncora contra as entradas retidas, já
     *  verificadas entrada a entrada pelo log dono.
     *  [seqs] e [hashes] na ordem guardada (seq 0 = entrada
     *  antiga, anterior ao formato com seq). */
    fun anchorOk(
        context: Context,
        name: String,
        seqs: List<Long>,
        hashes: List<String>
    ): Boolean {
        val anchor = anchor(context, name) ?: return true
        if (seqs.isEmpty()) return false // log apagado inteiro
        val lastSeq = seqs.last()
        if (lastSeq < anchor.first) return false // rabo truncado
        // Se a entrada da âncora ainda está retida, o hash dela
        // tem que ser o da âncora. Se já saiu pela cabeça (teto
        // de 1000), o HMAC encadeado + seq contíguo cobrem.
        val idx = seqs.indexOf(anchor.first)
        if (idx >= 0 && hashes[idx] != anchor.second) return false
        // Seq das entradas novas é contíguo: buraco = entrada
        // removida do meio (o HMAC do vizinho também quebraria,
        // mas o seq denuncia mesmo com reescrita caprichada do
        // trecho antigo).
        var expected = -1L
        for (seq in seqs) {
            if (seq == 0L) continue
            if (expected >= 0 && seq != expected) return false
            expected = seq + 1
        }
        return true
    }
}

/** Agregação de eventos repetidos (F-08, Fase B): blob inválido,
 *  troca de chaves recusada e afins não geram mais uma linha de
 *  auditoria + uma de Histórico POR blob. O primeiro evento de cada
 *  categoria numa janela é registrado na hora; os seguintes só
 *  contam. Ao fim da janela, um resumo com o contador é registrado
 *  (pollSummaries) — o ataque não fica escondido: o contador vai
 *  para a auditoria e para o Histórico resumido, e o total
 *  acumulado é persistido pelo chamador.
 *
 *  Política pura com relógio injetado (ms monotônicos), para o
 *  espelho em Python provar o desenho. Thread-safe: onRelayBlob
 *  roda nas threads do OkHttp e o resumo, no handler da main. */
class InvalidBlobAggregator(
    private val windowMs: Long = WINDOW_MS
) {
    companion object {
        const val WINDOW_MS = 60_000L
    }

    enum class Decision { LOG_FIRST, SUPPRESSED }

    data class Summary(val category: String, val suppressed: Int)

    private class Window(val startMs: Long) {
        var suppressed: Int = 0
    }

    private val windows = mutableMapOf<String, Window>()

    /** Resumos de janelas que venceram sem poll: o chamador agenda
     *  a varredura por janela compartilhada entre categorias, então
     *  uma categoria pode vencer antes da varredura e receber um
     *  evento novo (offer) antes do pollSummaries. Sem guardar o
     *  contador aqui, ele sumia sem resumo — justamente o número
     *  que a agregação promete não esconder. */
    private val pendingSummaries = mutableListOf<Summary>()

    @Synchronized
    fun offer(category: String, nowMs: Long): Decision {
        val current = windows[category]
        if (current == null || nowMs - current.startMs >= windowMs) {
            if (current != null && current.suppressed > 0) {
                pendingSummaries.add(
                    Summary(category, current.suppressed)
                )
            }
            windows[category] = Window(nowMs)
            return Decision.LOG_FIRST
        }
        current.suppressed++
        return Decision.SUPPRESSED
    }

    /** Resumos vencidos (janela fechada com suprimidos > 0), mais
     *  os pendentes de janelas vencidas sem poll. Cada resumo sai
     *  uma vez; a categoria volta a registrar o próximo evento
     *  como primeiro de uma janela nova. */
    @Synchronized
    fun pollSummaries(nowMs: Long): List<Summary> {
        val out = pendingSummaries.toList()
        pendingSummaries.clear()
        val due = windows.entries
            .filter { nowMs - it.value.startMs >= windowMs }
            .map { it.key to it.value.suppressed }
        for ((category, _) in due) windows.remove(category)
        return out + due.filter { it.second > 0 }
            .map { Summary(it.first, it.second) }
    }

    /** Há janela aberta ou resumo pendente esperando varredura?
     *  O chamador usa para agendar só enquanto precisar. */
    @Synchronized
    fun hasOpenWindow(): Boolean =
        windows.isNotEmpty() || pendingSummaries.isNotEmpty()

    /** Suprimidos acumulados na janela aberta (diagnóstico). */
    @Synchronized
    fun suppressedNow(category: String): Int =
        windows[category]?.suppressed ?: 0
}

/** Log de auditoria da sessão (Fase 0, V-E). Separado do ActivityLog
 *  comum: append-only com cadeia assinada, SEM botão de limpar.
 *
 *  Cada entrada guarda `hash` = HMAC encadeado (ver AuditChain) e
 *  `seq` monotônico; `prev` é o hash da entrada anterior. Editar,
 *  apagar do meio ou truncar o rabo quebra a verificação.
 *
 *  O log guarda eventos de segurança (troca de chaves, recusas,
 *  replay, rate limit, blobs inválidos agregados) E, desde a Fase B
 *  (F-07), cada comando de arquivo com resultado e tamanho — nome
 *  reduzido no máximo (LogNames), nunca caminho completo, nunca
 *  conteúdo, nunca token/chave/dump. Antes, comando bem-sucedido
 *  (inclusive apagar/mover/enviar) só existia no Histórico
 *  apagável de 100 linhas. O limite é 1000 entradas; o seq e a
 *  âncora denunciam o que saiu pela cabeça.
 *
 *  verifyChain tem chamadores reais: o snapshot de diagnóstico
 *  (P1-2) e a abertura do RelayService, que registra no Histórico
 *  e na própria auditoria se a cadeia estiver quebrada. */
object SessionAuditLog {
    private const val PREFS = "muse_bridge_session_audit"
    private const val KEY = "entries"
    private const val ANCHOR_NAME = "session"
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
        val hash: String,
        val seq: Long = 0L
    )

    private fun payload(
        prev: String, ts: Long, seq: Long, event: String, detail: String
    ): String = "$prev|$ts|$seq|$event|$detail"

    private const val KEY_CORRUPT = "entries_corrupt_backup"

    @Synchronized
    fun log(context: Context, event: String, detail: String = "") {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, null)
        var corruptRaw: String? = null
        val arr = if (raw == null) {
            JSONArray()
        } else {
            try {
                val parsed = JSONArray(raw)
                // Valida cada elemento: um item não-objeto no meio
                // tornaria entries() ilegível para sempre se só
                // anexássemos por cima.
                for (i in 0 until parsed.length()) {
                    parsed.getJSONObject(i)
                }
                parsed
            } catch (_: Exception) {
                corruptRaw = raw
                JSONArray()
            }
        }
        if (corruptRaw != null) {
            // Entries ilegível (corrupção/adulteração): NÃO apagar
            // em silêncio recomeçando de GENESIS — era o caminho
            // para a evidência sumir e verifyChain passar limpo.
            // O raw fica preservado (primeira corrupção, com teto)
            // e a cadeia nova abre com audit_chain_corrupt
            // amarrado ao hash do raw.
            if (!prefs.contains(KEY_CORRUPT)) {
                prefs.edit()
                    .putString(KEY_CORRUPT, corruptRaw.take(65_536))
                    .commit()
            }
            append(
                context, prefs, arr, "audit_chain_corrupt",
                "prev_log_unparseable sha256=" +
                    sha256Hex(corruptRaw).take(16),
                prevOverride = "CORRUPT"
            )
        } else if (arr.length() == 0) {
            // entries=[] com âncora existente = log apagado: sem
            // marca, o próximo append sobrescrevia a âncora e a
            // verificação passava limpa (o salto de seq não tem
            // vizinho retido para denunciar).
            AuditChain.anchor(context, ANCHOR_NAME)?.let { anchor ->
                append(
                    context, prefs, arr, "audit_chain_corrupt",
                    "entries_empty_with_anchor anchor_seq=${anchor.first}",
                    prevOverride = "CORRUPT"
                )
            }
        }
        append(context, prefs, arr, event, detail, prevOverride = null)
    }

    private fun append(
        context: Context,
        prefs: android.content.SharedPreferences,
        arr: JSONArray,
        event: String,
        detail: String,
        prevOverride: String?
    ) {
        val last = if (arr.length() == 0) null
            else arr.getJSONObject(arr.length() - 1)
        val prev = prevOverride
            ?: last?.optString("hash", "GENESIS") ?: "GENESIS"
        val seq = AuditChain.nextSeq(
            context, ANCHOR_NAME, last?.optLong("seq", 0L) ?: 0L
        )
        val ts = System.currentTimeMillis()
        val hash = AuditChain.mac(
            context, payload(prev, ts, seq, event, detail)
        )
        arr.put(JSONObject().apply {
            put("ts", ts)
            put("event", event)
            put("detail", detail)
            put("prev", prev)
            put("hash", hash)
            put("seq", seq)
        })
        while (arr.length() > MAX) arr.remove(0)
        // Âncora só depois do commit das entradas CONFIRMADO: se a
        // escrita falha (disco cheio) e a âncora avança, a
        // verificação acusa adulteração falsa para sempre.
        val committed =
            prefs.edit().putString(KEY, arr.toString()).commit()
        if (committed) {
            AuditChain.setAnchor(context, ANCHOR_NAME, seq, hash)
        }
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
                    o.optString("hash", ""), o.optLong("seq", 0L)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Verifica a cadeia inteira: HMAC de cada entrada nova (SHA
     *  antigo nas anteriores à migração), encadeamento prev/hash e
     *  a âncora (truncamento do rabo, log apagado, buraco de seq).
     *  A primeira entrada guardada pode ter a cabeça truncada pelo
     *  teto de 1000, por isso o prev dela não é conferido contra
     *  nada — mas o seq dela denuncia quantas saíram. */
    fun verifyChain(context: Context): Boolean {
        val list = entries(context)
        for (i in list.indices) {
            val e = list[i]
            val recomputed = if (e.seq > 0) {
                AuditChain.mac(
                    context, payload(e.prev, e.ts, e.seq, e.event, e.detail)
                )
            } else {
                sha256Hex("${e.prev}|${e.ts}|${e.event}|${e.detail}")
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
