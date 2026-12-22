package com.jonathas.musebridge

import org.json.JSONArray
import org.json.JSONObject

/**
 * Modo guiado passo a passo (pedido do Jonathas, 2026-12-21):
 * quando o Muse não pode fazer direto (ação só do sistema, PIN,
 * bloqueio), ele identifica o aparelho (device-info), monta o
 * caminho inteiro específico do modelo e GUIA o usuário na tela,
 * indicando onde tocar — como um app ensinando o uso — em vez de
 * jogar um passo a passo em texto e encerrar.
 *
 * Este arquivo é a política pura + o estado do guia:
 * - [AssistGuidePolicy.parse] valida/sanitiza os passos que chegam
 *   no comando assinado assist_guide (tetos, textos limpos).
 * - [AssistGuideState] guarda o passo atual e avisa quem escuta
 *   (RelayService manda o evento ao Muse; MuseAssistService
 *   desenha o cartão/destaque; a aba Ajuda mostra o passo e os
 *   botões quando não há acessibilidade para overlay).
 *
 * Segurança: o guia é só EXIBIÇÃO. Ele nunca toca por si, nunca
 * bloqueia o toque do usuário (o destaque é NOT_TOUCHABLE e o
 * cartão cobre só o próprio retângulo) e os textos são os que o
 * Muse escreveu — exibidos, nunca executados. Avanço automático
 * só observa pacote/texto esperado; quem toca é sempre o usuário.
 */
object AssistGuidePolicy {

    /** Indicador do alvo: CÍRCULO pulsante (Jonathas,
     *  2026-12-22: "Melhor no indicador ser um círculo
     *  pulsando") — contorno animado expandindo/contraindo ao
     *  redor do ponto de toque, com ponto central pequeno.
     *  Raios mínimo/máximo do círculo e do ponto central. */
    const val CIRCLE_MIN_DP = 16f
    const val CIRCLE_MAX_DP = 36f
    const val CENTER_DOT_DP = 4f

    /** Centro da bolinha = centro do alvo conhecido. Retangulo
     *  invalido/vazio devolve null: sem alvo conhecido, nenhuma
     *  posicao e inventada (so o cartao do passo aparece). */
    fun dotCenter(
        left: Float, top: Float, right: Float, bottom: Float
    ): Pair<Float, Float>? {
        if (right <= left || bottom <= top) return null
        return (left + right) / 2f to (top + bottom) / 2f
    }

    /** Margem de segurança (dp) entre cartão e alvo/bolinha. */
    const val CARD_SAFETY_DP = 24f
    /** Reserva inferior (dp) p/ pílula PARAR + respiro. */
    const val CARD_BOTTOM_RESERVE_DP = 88f
    /** Margem superior (dp): abaixo da barra de status/recorte. */
    const val CARD_TOP_MARGIN_DP = 56f

    /**
     * Posição vertical (topo, px) do cartão do guia calculada
     * a partir do indicador/alvo (Jonathas, 2026-12-22:
     * "Sobrepondo o menu. Não dá para ver. Tem que reajustar a
     * posição da mensagem. Use o indicador como parâmetro").
     * O cartão fixo no rodapé cobria o alvo na metade inferior.
     *
     * Regra: alvo na metade inferior → cartão no topo; alvo na
     * metade superior → cartão abaixo do alvo; se o lado
     * preferido não couber, usa o lado com mais espaço. Sempre
     * com margem de segurança ao redor dos bounds do alvo, sem
     * cobrir alvo nem bolinha, e sem cobrir a pílula PARAR
     * (reserva inferior). Sem alvo conhecido: rodapé (acima do
     * PARAR), sem cobrir o centro da tela. Se nenhum lado
     * couber (alvo/cartão enormes), escolhe o maior espaço e
     * limita à tela — sobreposição só nesse caso extremo.
     */
    fun cardTop(
        screenHeight: Int, cardHeight: Int,
        targetTop: Int?, targetBottom: Int?,
        safety: Int, topMargin: Int, bottomReserve: Int
    ): Int {
        val maxTop = (screenHeight - bottomReserve - cardHeight)
            .coerceAtLeast(topMargin)
        if (targetTop == null || targetBottom == null ||
            targetBottom <= targetTop
        ) {
            return maxTop
        }
        val spaceAbove = targetTop - safety - topMargin
        val spaceBelow =
            screenHeight - bottomReserve - targetBottom - safety
        val fitsAbove = cardHeight <= spaceAbove
        val fitsBelow = cardHeight <= spaceBelow
        val center = (targetTop + targetBottom) / 2
        val preferAbove = center > screenHeight / 2
        return when {
            preferAbove && fitsAbove -> topMargin
            !preferAbove && fitsBelow -> targetBottom + safety
            fitsAbove && fitsBelow ->
                if (spaceAbove >= spaceBelow) topMargin
                else targetBottom + safety
            fitsAbove -> topMargin
            fitsBelow -> targetBottom + safety
            spaceAbove >= spaceBelow -> topMargin
            else -> maxTop
        }.coerceIn(topMargin, maxTop)
    }

    const val MAX_STEPS = 12
    const val MAX_STEP_CHARS = 200
    const val MAX_TARGET_CHARS = 80
    const val MAX_TITLE_CHARS = 80

    /** Um passo do guia. [targetText] é o texto do elemento a
     *  destacar (procurado na tela atual); [bounds] são as
     *  coordenadas do dump que o Muse leu (fallback quando o
     *  texto não é encontrado); [expectPackage]/[expectText]
     *  permitem avanço automático quando a tela muda para o
     *  esperado. Todos opcionais: passo sem alvo é só instrução. */
    data class Step(
        val text: String,
        val targetText: String = "",
        val bounds: IntArray? = null,
        val expectPackage: String = "",
        val expectText: String = ""
    )

    data class Guide(val title: String, val steps: List<Step>)

    private fun clean(raw: String, max: Int): String =
        raw.map { c -> if (c.isISOControl()) ' ' else c }
            .joinToString("").trim().replace(Regex(" +"), " ")
            .take(max)

    /** Valida o payload do assist_guide. null = recusar
     *  (invalid_guide), sessão intacta. */
    fun parse(cmd: JSONObject): Guide? {
        val arr = cmd.optJSONArray("steps") ?: return null
        if (arr.length() == 0 || arr.length() > MAX_STEPS) return null
        val steps = mutableListOf<Step>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: return null
            val text = clean(o.optString("text", ""), MAX_STEP_CHARS)
            if (text.isEmpty()) return null
            var bounds: IntArray? = null
            val b = o.optJSONArray("bounds")
            if (b != null && b.length() == 4) {
                val vals = IntArray(4) { b.optInt(it, -1) }
                if (vals.all { it >= 0 } && vals[2] > vals[0] &&
                    vals[3] > vals[1]
                ) {
                    bounds = vals
                }
            }
            steps.add(
                Step(
                    text = text,
                    targetText = clean(
                        o.optString("target_text", ""), MAX_TARGET_CHARS
                    ),
                    bounds = bounds,
                    expectPackage = clean(
                        o.optString("expect_package", ""), MAX_TARGET_CHARS
                    ),
                    expectText = clean(
                        o.optString("expect_text", ""), MAX_TARGET_CHARS
                    )
                )
            )
        }
        return Guide(
            title = clean(cmd.optString("title", ""), MAX_TITLE_CHARS),
            steps = steps
        )
    }

    /** Rótulo do passo para cartão/linha do tempo/notificação. */
    fun stepLabel(index: Int, total: Int, text: String): String =
        "Passo ${index + 1} de $total: $text"

    /** O passo atual espera esta tela? Avanço automático só com
     *  expectativa declarada e casada — nunca por chute. */
    fun expects(step: Step, pkg: String?, visibleText: String?): Boolean {
        if (step.expectPackage.isNotEmpty() &&
            step.expectPackage == pkg
        ) return true
        if (step.expectText.isNotEmpty() && visibleText != null &&
            visibleText.contains(step.expectText, ignoreCase = true)
        ) return true
        return false
    }
}

/**
 * Estado do guia ativo (um por sessão). Quem avança/cancela:
 * botão do cartão (overlay), botão da aba Ajuda (sem
 * acessibilidade) ou avanço automático por tela esperada. Cada
 * mudança avisa o listener (RelayService → evento ao Muse +
 * linha do tempo) e o desenhista (MuseAssistService, se vivo).
 */
object AssistGuideState {

    interface Listener {
        /** event: started|advanced|completed|cancelled */
        fun onGuideEvent(event: String, index: Int, total: Int)
    }

    private val listeners = mutableSetOf<Listener>()
    private var guide: AssistGuidePolicy.Guide? = null
    private var index = 0

    fun addListener(l: Listener) {
        synchronized(this) { listeners.add(l) }
    }

    fun removeListener(l: Listener) {
        synchronized(this) { listeners.remove(l) }
    }

    val isActive: Boolean
        @Synchronized get() = guide != null

    @Synchronized
    fun current(): Pair<AssistGuidePolicy.Guide, Int>? =
        guide?.let { it to index }

    fun start(newGuide: AssistGuidePolicy.Guide) {
        val snapshot: List<Listener>
        synchronized(this) {
            guide = newGuide
            index = 0
            snapshot = listeners.toList()
        }
        snapshot.forEach {
            it.onGuideEvent("started", 0, newGuide.steps.size)
        }
    }

    /** Avança um passo; no último, conclui e limpa o guia. */
    fun next(auto: Boolean = false) {
        val event: String
        val idx: Int
        val total: Int
        val snapshot: List<Listener>
        synchronized(this) {
            val g = guide ?: return
            total = g.steps.size
            if (index >= total - 1) {
                guide = null
                idx = total - 1
                event = "completed"
            } else {
                index++
                idx = index
                event = if (auto) "advanced_auto" else "advanced"
            }
            snapshot = listeners.toList()
        }
        snapshot.forEach { it.onGuideEvent(event, idx, total) }
    }

    fun cancel() {
        val idx: Int
        val total: Int
        val snapshot: List<Listener>
        synchronized(this) {
            val g = guide ?: return
            idx = index
            total = g.steps.size
            guide = null
            snapshot = listeners.toList()
        }
        snapshot.forEach { it.onGuideEvent("cancelled", idx, total) }
    }

    /** Limpa sem evento (fim de sessão). */
    @Synchronized
    fun clear() {
        guide = null
        index = 0
    }

    /** Espelho simples para a aba Ajuda (mesmo processo lê o
     *  estado; o espelho cobre a leitura via prefs). */
    @Synchronized
    fun mirrorJson(): String {
        val g = guide ?: return ""
        val arr = JSONArray()
        for (s in g.steps) {
            arr.put(JSONObject().put("text", s.text))
        }
        return JSONObject()
            .put("title", g.title)
            .put("index", index)
            .put("steps", arr)
            .toString()
    }
}
