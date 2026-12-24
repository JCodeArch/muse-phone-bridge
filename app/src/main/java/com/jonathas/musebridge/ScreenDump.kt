package com.jonathas.musebridge

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Monta o dump da janela ativa (Frente A, Fase 2).
 *
 * Só a janela em primeiro plano, só nós visíveis, no máximo 200 nós
 * e 8 KB no total (AssistPolicy). Cada nó tem um id = índice na
 * travessia em pré-ordem (DFS) dos nós visíveis (a raiz não entra na
 * lista); o mesmo id é usado pelo assist_tap / assist_type para
 * achar o nó de novo — por isso a coleta e a busca usam a MESMA
 * travessia (collect()).
 *
 * Redação (§3.5): nó com isPassword nunca tem texto nem
 * contentDescription; códigos de 6 dígitos são redigidos em todo
 * texto/descrição (AssistPolicy.redactSixDigitCodes, Q4: bloquear
 * sempre); cada texto é truncado em 100 caracteres. Nunca inclui
 * texto de notificação nem de janelas em segundo plano: a fonte é
 * só getRootInActiveWindow().
 *
 * Reciclagem: todo AccessibilityNodeInfo obtido via getChild() é
 * recurso do sistema e precisa ser reciclado. collect() devolve só
 * os nós visíveis (quem chamou recicla com recycleAll() depois de
 * usar); os invisíveis já são reciclados aqui dentro. A RAIZ não é
 * reciclada por este arquivo: quem chamou getRootInActiveWindow()
 * recicla ela.
 */
object ScreenDump {

    private const val MAX_TEXT_LEN = 100
    /** Teto de nós visitados na travessia (para uma árvore patológica
     *  não travar a coleta); só os 200 primeiros visíveis viram dump. */
    private const val MAX_VISITED = 1000

    /** Coleta os nós visíveis da janela ativa em pré-ordem (DFS), sem
     *  a raiz. O índice na lista é o id do nó no dump. Reciclar com
     *  recycleAll() depois de usar. */
    fun collect(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        if (root == null) return out
        var visited = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (visited >= MAX_VISITED || out.size >= AssistPolicy.MAX_DUMP_NODES) return
            visited++
            val count = node.childCount
            for (i in 0 until count) {
                if (visited >= MAX_VISITED || out.size >= AssistPolicy.MAX_DUMP_NODES) break
                val child = node.getChild(i) ?: continue
                val visible = child.isVisibleToUser
                // Dump enxuto (2026-12-24): nó visível mas vazio e
                // inerte (sem texto/descrição, não clicável, não
                // rolável, não editável, não senha) é só ruído —
                // ocupava o teto de nós/bytes e empurrava o
                // conteúdo útil para fora do dump. A travessia é
                // a mesma para coleta e busca por id, então os
                // ids continuam consistentes.
                val meaningful = visible && (
                    !child.text.isNullOrEmpty() ||
                        !child.contentDescription.isNullOrEmpty() ||
                        child.isClickable || child.isScrollable ||
                        child.isEditable || child.isPassword)
                if (meaningful) out.add(child)
                walk(child)
                if (!meaningful) {
                    try {
                        child.recycle()
                    } catch (_: Exception) { /* já reciclado */ }
                }
            }
        }
        walk(root)
        return out
    }

    fun recycleAll(nodes: List<AccessibilityNodeInfo>) {
        for (n in nodes) {
            try {
                n.recycle()
            } catch (_: Exception) { /* já reciclado */ }
        }
    }

    /** Acha o nó com o id do dump (mesma travessia de collect()).
     *  Devolve null se o id não existe (a tela mudou desde o dump).
     *  Quem chamou recicla o nó devolvido depois de usar. */
    fun findNodeById(root: AccessibilityNodeInfo?, id: Int): AccessibilityNodeInfo? {
        if (root == null || id < 0) return null
        val nodes = collect(root)
        val found = nodes.getOrNull(id)
        for (n in nodes) {
            if (n !== found) {
                try {
                    n.recycle()
                } catch (_: Exception) { /* já reciclado */ }
            }
        }
        return found
    }

    /** Monta o JSON do dump. Recebe a raiz da janela ativa e o nome
     *  da activity (do último TYPE_WINDOW_STATE_CHANGED). NÃO recicla
     *  a raiz: quem chamou faz isso. */
    fun build(root: AccessibilityNodeInfo?, packageName: String?, activity: String?): JSONObject {
        val nodes = collect(root)
        val nodeObjs = ArrayList<JSONObject>(nodes.size)
        val rect = Rect()
        try {
            for ((index, node) in nodes.withIndex()) {
                node.getBoundsInScreen(rect)
                val password = node.isPassword
                val rawText = node.text?.toString() ?: ""
                val rawDesc = node.contentDescription?.toString() ?: ""
                val text = if (password) "" else redact(rawText)
                val desc = if (password) "" else redact(rawDesc)
                nodeObjs.add(JSONObject().apply {
                    put("id", index)
                    put("text", text)
                    put("desc", desc)
                    put("class", node.className?.toString() ?: "")
                    put("bounds", JSONArray().apply {
                        put(rect.left); put(rect.top)
                        put(rect.right); put(rect.bottom)
                    })
                    put("package", node.packageName?.toString() ?: "")
                    put("clickable", node.isClickable)
                    put("scrollable", node.isScrollable)
                    put("editable", node.isEditable)
                    put("password", password)
                    put("visible", node.isVisibleToUser)
                })
            }
        } finally {
            recycleAll(nodes)
        }
        // Teto de 8 KB: corta nós do fim até caber. O dump nunca é
        // vazio por causa do corte (o primeiro nó sempre fica, mesmo
        // que sozinho passe um pouco — na prática um nó tem < 1 KB).
        val arr = JSONArray()
        var size = 0
        for (o in nodeObjs) {
            val s = o.toString().length
            if (arr.length() > 0 && size + s > AssistPolicy.MAX_DUMP_BYTES) break
            arr.put(o)
            size += s
        }
        return JSONObject().apply {
            put("package", packageName ?: "")
            put("activity", activity ?: "")
            put("nodes", arr)
        }
    }

    private fun redact(text: String): String {
        val cut = if (text.length > MAX_TEXT_LEN) text.take(MAX_TEXT_LEN) else text
        return AssistPolicy.redactSixDigitCodes(cut)
    }
}
