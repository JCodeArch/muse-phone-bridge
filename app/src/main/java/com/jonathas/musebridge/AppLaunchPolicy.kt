package com.jonathas.musebridge

import java.text.Normalizer

/**
 * Resolução de "abrir app" por nome amigável ou pacote
 * (2026-12-23: `open com.shopee.br` falhou com no_launch_intent
 * mesmo com a Shopee instalada; o Jonathas corrigiu que o Muse
 * deve procurar o app no celular, abrir e mexer na tela — não
 * guiar ele a abrir).
 *
 * Causa raiz do episódio: visibilidade de pacotes do Android
 * 11+ — sem <queries> MAIN/LAUNCHER no manifest, o sistema
 * esconde os outros apps e getLaunchIntentForPackage devolve
 * null para app instalado. O manifest agora declara a query;
 * esta política decide QUAL app abrir entre os visíveis.
 *
 * Política pura (sem Android), espelhada em
 * test_app_launch.py. Pontuação, da mais forte para a mais
 * fraca: pacote exato > rótulo exato > rótulo começa com a
 * busca > rótulo contém a busca > pacote contém a busca.
 * Empate no topo entre pacotes diferentes = ambíguo: recusa
 * nomeando os candidatos, nunca chuta (abrir o app errado na
 * frente do usuário é pior que perguntar).
 */
object AppLaunchPolicy {

    data class Candidate(
        val label: String,
        val packageName: String,
        val activityName: String
    )

    sealed class Resolution {
        data class Found(val candidate: Candidate) : Resolution()
        data class Ambiguous(val labels: List<String>) : Resolution()
        object NotFound : Resolution()
    }

    /** Minúsculas, sem acento, espaços colapsados. */
    fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(
            text.trim().lowercase(), Normalizer.Form.NFD
        )
        return decomposed
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Busca parece nome de pacote (com.shopee.br)? */
    fun looksLikePackage(query: String): Boolean =
        Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
            .matches(query.trim())

    private fun score(query: String, c: Candidate): Int {
        val q = normalize(query)
        if (q.isEmpty()) return 0
        val label = normalize(c.label)
        val pkg = c.packageName.lowercase()
        return when {
            pkg == q -> 100
            label == q -> 90
            label.startsWith(q) -> 70
            label.contains(q) -> 50
            pkg.contains(q.replace(" ", "")) -> 30
            else -> 0
        }
    }

    fun resolve(query: String, candidates: List<Candidate>): Resolution {
        val scored = candidates
            .map { it to score(query, it) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
        if (scored.isEmpty()) return Resolution.NotFound
        val top = scored.first().second
        val winners = scored.filter { it.second == top }
            .distinctBy { it.first.packageName }
        if (winners.size > 1) {
            return Resolution.Ambiguous(
                winners.map { it.first.label }.distinct().take(5)
            )
        }
        return Resolution.Found(winners.first().first)
    }

    /** Mensagem amigável (tela + fala) quando não dá para abrir.
     *  Nunca silêncio nem código cru para o usuário. */
    fun friendlyFailure(query: String, reason: String): String =
        when (reason) {
            "app_not_found" ->
                "Não encontrei o aplicativo $query instalado " +
                    "neste celular. Confira o nome ou instale o " +
                    "aplicativo e me peça de novo."
            "app_ambiguous" ->
                "Encontrei mais de um aplicativo parecido com " +
                    "$query. Me diga o nome exato que eu abro."
            "package_not_allowed" ->
                "Por segurança, eu não abro esse aplicativo " +
                    "durante a assistência."
            else ->
                "Não consegui abrir o aplicativo $query agora. " +
                    "Tente me pedir de novo em instantes."
        }
}
