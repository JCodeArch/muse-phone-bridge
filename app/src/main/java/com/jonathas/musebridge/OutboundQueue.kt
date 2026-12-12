package com.jonathas.musebridge

/**
 * Fila de saída das mensagens do app para o Muse (P0-4).
 *
 * O defeito que isto corrige: sendBlobJson descartava a mensagem
 * quando o canal E2E não estava pronto (só registrava
 * "send_no_e2e" no audit e uma linha no Histórico) — foi assim que
 * o assist-start de 2026-12-09 se perdeu. Pior: se o RelayClient
 * era null ou o send() do socket devolvia false, o descarte era
 * totalmente silencioso, porque o retorno do send era ignorado.
 * Resultado de comando, upload-done, assist-ended: tudo podia
 * sumir sem deixar rastro proporcional, e o Muse ficava esperando
 * uma resposta que nunca vinha.
 *
 * A fila guarda a mensagem em TEXTO PURO (o JSON interno) e só
 * cifra na descarga, com as chaves e o seq da época em que ela
 * finalmente sai. Cifrar na entrada quebraria no re-handshake:
 * chaves novas e contadores zerados tornam o envelope velho
 * indecifrável (e o seq velho seria replay na época nova). Texto
 * puro em memória, por no máximo o TTL, é o preço — a fila nunca
 * é persistida em disco (um dump de tela de assistência esperando
 * em SharedPreferences seria um vazamento esperando acontecer; se
 * o processo morrer com a fila cheia, as mensagens morrem com ele,
 * e o TTL curto limita o estrago a respostas recentes).
 *
 * Nem toda mensagem pode ou deve esperar na fila — a classificação
 * por cmd ([classify]) é o coração da política:
 *
 *  - REGENERABLE (muse-instructions, device-info): são geradas de
 *    novo a cada conclusão do canal em sendMuseInstructions.
 *    Enfileirar guardaria uma cópia velha (bateria/espaço de
 *    minutos atrás) para entregar depois da cópia nova.
 *  - DEFERRED_RESEND (assist-start): sendMuseInstructions já
 *    reenvia na conclusão do canal se a sessão estiver ativa.
 *    Enfileirar duplicaria o aviso.
 *  - NEVER_QUEUE (send-chunk): 320 KB por chunk, fluxo com ack e
 *    janela de 5 em voo. Enfileirar inundaria a fila (5 chunks =
 *    1,6 MB) e quebraria o protocolo de janela — o ack que o
 *    sendFile espera é do chunk enviado, não de um chunk guardado.
 *    Chunk que não sai aborta a transferência (ver sendFile).
 *  - SUPERSEDE (upload-progress): progresso velho não interessa a
 *    ninguém; só o mais novo de cada arquivo vale. Uma entrada
 *    nova substitui a anterior de mesma chave (cmd+name).
 *  - QUEUE (todo o resto): resultados de comando, upload-start/
 *    done/error, send-start/done/error, assist-ended, respostas
 *    assist_*, rate_limited etc. São fatos que aconteceram e que
 *    o Muse precisa saber, mesmo que com atraso.
 *
 * TTL: 120 s para QUEUE — tempo de sobra para um reconnect com
 * backoff (5–30 s) + troca de chaves, e curto o bastante para um
 * resultado velho não ser entregue a um processo Muse novo como
 * se fosse atual. Respostas assist_* (dump de tela) e
 * upload-progress têm TTL de 30 s: tela de 1 minuto atrás é pior
 * que nenhuma tela, porque o Muse tocaria onde a tela ESTAVA.
 * (assist-ended é QUEUE comum, 120 s: o fim da sessão continua
 * verdade depois de 30 s, e o Muse precisa saber que ela acabou.)
 *
 * Limites: no máximo 64 entradas e 2 MiB de texto puro. Fila cheia
 * REJEITA a mensagem nova (com registro de quem chamou) e nunca
 * expulsa a antiga em silêncio — expulsar seria o descarte
 * silencioso de volta, só que com outro nome. Uma entrada única
 * acima de 700.000 bytes de texto puro também é rejeitada: o
 * envelope (JSON externo com o texto escapado, cifra e base64,
 * que expande 4/3) passaria do limite de frame de ~1 MiB do
 * relay e a mensagem sumiria lá, sem registro nenhum aqui. 700 KB
 * de texto puro viram no máximo ~940 KB de frame — margem para o
 * escape do JSON interno sem encostar no limite. Na prática, o
 * que enfileira é muito menor (página de list de 100 itens, dump
 * de tela limitado).
 *
 * Como RelayWatchdog.kt, a política é pura e testável: o relógio
 * entra por parâmetro ([nowMs] = SystemClock.elapsedRealtime() de
 * quem chama, monotônico e imune a troca de relógio de parede) e
 * esta classe não conhece Android, socket nem criptografia. Quem
 * cifra, envia e registra é o RelayService. A thread-safety é
 * interna (lock próprio em todos os métodos): sendBlobJson é
 * chamado da thread de comandos, da thread do OkHttp (conclusão
 * do canal) e da main (listener de assistência), e nenhum chamador
 * precisa saber disso. Contrato de lock: nenhum método chama
 * código de fora segurando o lock, então não há inversão com os
 * locks do RelayClient/CryptoChannel.
 */
enum class OutboundKind {
    /** Regenerada a cada conclusão do canal; nunca enfileira. */
    REGENERABLE,

    /** Reenviada na conclusão do canal se ainda valer; nunca enfileira. */
    DEFERRED_RESEND,

    /** Fluxo com ack (send-chunk); nunca enfileira. */
    NEVER_QUEUE,

    /** Só a mais nova de cada chave vale (upload-progress). */
    SUPERSEDE,

    /** Fato que o Muse precisa saber; espera na fila até o TTL. */
    QUEUE
}

class OutboundQueue {

    /**
     * Uma mensagem esperando envio, em texto puro. [sizeBytes] é o
     * tamanho do texto em UTF-8 (o que a fila conta contra o
     * limite de bytes — caracteres não são bytes, e um dump de
     * tela em pt-BR tem acento de sobra para a diferença importar).
     */
    data class Entry(
        val text: String,
        val cmd: String,
        val enqueuedAtMs: Long,
        val ttlMs: Long,
        val supersedeKey: String?,
        val sizeBytes: Int
    ) {
        /**
         * Vencida em [nowMs]? O limite é inclusivo (idade >= TTL):
         * uma mensagem de exatamente 120 s já não é "recente", e o
         * inclusivo evita ela sobreviver um ciclo de varredura a
         * mais por um milissegundo. Idade negativa (relógio
         * monotônico não produz) não vence: na dúvida, entrega.
         */
        fun isExpired(nowMs: Long): Boolean =
            nowMs - enqueuedAtMs >= ttlMs
    }

    /**
     * Resultado de um [offer]. Nada some sem aparecer aqui:
     * [expired] são as entradas vencidas removidas antes da
     * tentativa (quem chamou registra, agrupado), [superseded] as
     * substituídas pela nova (progresso substituído é o normal,
     * não um erro: quem chamou conta e audita agregado, sem
     * inundar o Histórico), e [rejectReason] diz por que a nova
     * não entrou quando [accepted] é falso.
     */
    data class OfferResult(
        val accepted: Boolean,
        val expired: List<Entry>,
        val superseded: List<Entry>,
        val rejectReason: String?
    )

    // ArrayDeque como fila FIFO: offer no fim, poll da cabeça,
    // requeueHead de volta na cabeça. No máximo 64 entradas, então
    // varreduras lineares (expiração, supersessão, soma de bytes)
    // são triviais e não vale manter índices/contadores paralelos
    // que poderiam dessincronizar.
    private val lock = Any()
    private val entries = ArrayDeque<Entry>()

    /**
     * Tenta enfileirar [text] (JSON interno em texto puro) do
     * comando [cmd]; [name] é o campo "name" da mensagem, usado só
     * na chave de supersessão do upload-progress.
     *
     * Ordem das decisões, e por quê:
     *  1. expira as vencidas primeiro — elas saem da conta de
     *     capacidade e são devolvidas para registro mesmo se a
     *     nova for rejeitada (vencida não pode ficar escondida
     *     atrás de uma rejeição);
     *  2. entrada única grande demais é rejeitada antes de
     *     qualquer supersessão — um progresso gigante não pode
     *     derrubar o progresso válido que já estava na fila;
     *  3. a capacidade é conferida já descontando a entrada que
     *     seria substituída, mas a substituição só acontece se a
     *     nova for aceita — rejeitar a nova e ainda assim apagar a
     *     antiga seria perda silenciosa;
     *  4. cheia (entradas ou bytes) rejeita a nova. Nunca expulsa.
     *
     * Só QUEUE e SUPERSEDE entram; oferecer outro tipo é erro de
     * quem chama e é rejeitado como "not_queueable" em vez de
     * enfileirar um send-chunk por engano.
     */
    fun offer(text: String, cmd: String, name: String?, nowMs: Long): OfferResult {
        synchronized(lock) {
            val expired = expireLocked(nowMs)
            val kind = classify(cmd)
            if (kind != OutboundKind.QUEUE && kind != OutboundKind.SUPERSEDE) {
                return OfferResult(false, expired, emptyList(), "not_queueable")
            }
            val sizeBytes = text.toByteArray(Charsets.UTF_8).size
            if (sizeBytes > MAX_ENTRY_BYTES) {
                return OfferResult(false, expired, emptyList(), "entry_too_large")
            }
            val supersedeKey = supersedeKeyFor(cmd, name)
            val replaced = if (supersedeKey == null) {
                emptyList()
            } else {
                entries.filter { it.supersedeKey == supersedeKey }
            }
            val sizeAfter = entries.size - replaced.size + 1
            val bytesAfter = totalBytesLocked() -
                replaced.sumOf { it.sizeBytes } + sizeBytes
            if (sizeAfter > MAX_ENTRIES) {
                return OfferResult(false, expired, emptyList(), "queue_full_entries")
            }
            if (bytesAfter > MAX_BYTES) {
                return OfferResult(false, expired, emptyList(), "queue_full_bytes")
            }
            if (replaced.isNotEmpty()) entries.removeAll(replaced.toSet())
            entries.addLast(
                Entry(
                    text = text,
                    cmd = cmd,
                    enqueuedAtMs = nowMs,
                    ttlMs = ttlFor(cmd, kind),
                    supersedeKey = supersedeKey,
                    sizeBytes = sizeBytes
                )
            )
            return OfferResult(true, expired, replaced, null)
        }
    }

    /**
     * Tira a entrada mais antiga da fila, ou null se vazia. Não
     * expira nada por conta própria: quem descarrega confere
     * [Entry.isExpired] e registra as vencidas que encontrar, para
     * nenhuma expiração passar sem registro.
     */
    fun poll(): Entry? = synchronized(lock) {
        if (entries.isEmpty()) null else entries.removeFirst()
    }

    /**
     * Devolve [entry] para a cabeça da fila (a descarga falhou no
     * meio: a ordem original se preserva e a próxima tentativa
     * começa por ela). Nunca rejeita por capacidade: a entrada já
     * tinha sido aceita, e recusar a devolução seria descartá-la —
     * a fila pode passar do limite por essa uma entrada até a
     * descarga ou a expiração, e os offers seguintes é que são
     * rejeitados enquanto isso.
     *
     * Exceção: se enquanto [entry] estava fora da fila (sendo
     * descarregada) entrou um upload-progress mais novo do mesmo
     * arquivo, devolver o velho entregaria progresso atrasado
     * antes do novo. Nesse caso [entry] não volta e é devolvida
     * ao chamador como substituída (para a contagem agregada);
     * null significa "voltou para a cabeça".
     */
    fun requeueHead(entry: Entry): Entry? = synchronized(lock) {
        val key = entry.supersedeKey
        if (key != null && entries.any { it.supersedeKey == key }) {
            entry
        } else {
            entries.addFirst(entry)
            null
        }
    }

    /**
     * Remove e devolve todas as entradas vencidas em [nowMs],
     * para registro agrupado de quem chamou.
     */
    fun expire(nowMs: Long): List<Entry> = synchronized(lock) {
        expireLocked(nowMs)
    }

    /**
     * Esvazia a fila e devolve o que estava nela, para registro de
     * quem chamou (peer-offline, chave expirada, desligamento...).
     * Limpar sem devolver seria o descarte silencioso de volta.
     */
    fun clear(): List<Entry> = synchronized(lock) {
        val cleared = entries.toList()
        entries.clear()
        cleared
    }

    /** Quantas mensagens aguardam envio (para o status honesto). */
    val size: Int
        get() = synchronized(lock) { entries.size }

    /** Bytes de texto puro aguardando envio. */
    val totalBytes: Int
        get() = synchronized(lock) { totalBytesLocked() }

    private fun expireLocked(nowMs: Long): List<Entry> {
        val expired = entries.filter { it.isExpired(nowMs) }
        if (expired.isNotEmpty()) entries.removeAll(expired.toSet())
        return expired
    }

    private fun totalBytesLocked(): Int = entries.sumOf { it.sizeBytes }

    companion object {

        /** Máximo de mensagens aguardando envio. */
        const val MAX_ENTRIES = 64

        /** Máximo de texto puro aguardando envio: 2 MiB. */
        const val MAX_BYTES = 2 * 1024 * 1024

        /** Maior entrada única aceita (texto puro): acima disso o
         *  frame final (envelope escapado + cifra + base64 4/3)
         *  passaria do limite de ~1 MiB do relay e a mensagem
         *  sumiria lá, sem registro aqui. Ver o cabeçalho. */
        const val MAX_ENTRY_BYTES = 700_000

        /** TTL de um fato comum (resultado, upload-done...). */
        const val TTL_QUEUE_MS = 120_000L

        /** TTL de dump de tela (assist_*) e de upload-progress:
         *  dado de estado velho é pior que dado nenhum. */
        const val TTL_SHORT_MS = 30_000L

        /**
         * Classificação por cmd — ver o cabeçalho do arquivo para
         * o porquê de cada grupo. Cmd desconhecido é QUEUE: um
         * comando novo que o app aprenda a responder não pode
         * perder a resposta em silêncio só porque ninguém o
         * classificou ainda.
         */
        fun classify(cmd: String): OutboundKind = when (cmd) {
            "muse-instructions", "device-info" -> OutboundKind.REGENERABLE
            "assist-start" -> OutboundKind.DEFERRED_RESEND
            "send-chunk" -> OutboundKind.NEVER_QUEUE
            "upload-progress" -> OutboundKind.SUPERSEDE
            else -> OutboundKind.QUEUE
        }

        /**
         * TTL da entrada. Respostas assist_* (com sublinhado: são
         * as respostas aos comandos assist_*, incluindo o dump de
         * tela) vencem em 30 s; assist-ended (com hífen) é QUEUE
         * comum de 120 s — o fim da sessão não "envelhece".
         */
        fun ttlFor(cmd: String, kind: OutboundKind): Long = when {
            kind == OutboundKind.SUPERSEDE -> TTL_SHORT_MS
            cmd.startsWith("assist_") -> TTL_SHORT_MS
            else -> TTL_QUEUE_MS
        }

        /**
         * Chave de supersessão: só upload-progress tem, e é por
         * arquivo (cmd+name) — progresso de dois uploads
         * simultâneos não se substituem. Sem name, cai para a
         * chave só do cmd (um progresso sem nome substitui o
         * anterior sem nome, que é o comportamento seguro).
         */
        fun supersedeKeyFor(cmd: String, name: String?): String? =
            if (cmd == "upload-progress") "upload-progress:${name ?: ""}"
            else null
    }
}
