package com.jonathas.musebridge

/**
 * Snapshot de diagnóstico exportável (P1-2): texto puro estruturado
 * que o Jonathas gera no menu do app e compartilha pelo seletor do
 * Android (colar no chat com o Muse), em vez de mandar foto da
 * tela. Sem conta, sem upload, sem comando remoto: quem gera é o
 * usuário, no aparelho, e ele vê o texto antes de enviar.
 *
 * Formato: texto puro com seções e "campo: valor", não JSON. Quem
 * lê é o Muse no chat e o próprio Jonathas conferindo antes de
 * colar; JSON escapado seria ilegível para ele e não daria nada a
 * mais para o diagnóstico. Os nomes de campo são estáveis de
 * propósito (dá para comparar dois snapshots linha a linha).
 *
 * O que entra, campo a campo, e por quê:
 *  - Versão/build e Android/modelo: rastreabilidade (P0-0) e
 *    comportamento de segundo plano varia por fabricante/versão.
 *  - Estado da conexão agora (status, socket, Muse na sala,
 *    canal pronto, última troca de chaves completa, reenvio em
 *    andamento, fila de saída, mensagens não entregues): é o
 *    coração do diagnóstico de "não conecta / não responde" —
 *    separa socket, presença e canal, que era a confusão do
 *    defeito P0-4.
 *  - Validade da chave (só tempo restante/duração): chave
 *    expirada é uma causa comum de "parou de funcionar". O VALOR
 *    da chave nunca entra, nem hash dela: hash de um segredo de
 *    256 bits não ajuda força bruta na prática, mas também não
 *    diagnostica nada — sem valor diagnóstico, não entra.
 *  - Bateria, espaço livre, rede (só o tipo), isenção de
 *    otimização de bateria, acesso a arquivos (sim/não e quantas
 *    pastas, nunca quais), Drive conectado (sim/não, nunca o
 *    e-mail), acessibilidade ativa e sessão de ajuda ativa com
 *    tempo restante (nunca o objetivo): condições do aparelho que
 *    explicam queda em segundo plano, upload recusado e ajuda
 *    que não inicia.
 *  - Histórico (até 100 linhas, as que o app já guarda),
 *    auditoria de sessão (últimas 50) e auditoria de ajuda
 *    (últimas 30), com total e integridade da cadeia de hash:
 *    a linha do tempo do problema. Os hashes da cadeia NÃO
 *    entram (não diagnosticam; só o "cadeia íntegra: sim/não").
 *
 * O que NUNCA entra, mesmo que exista no aparelho:
 *  - chave de pareamento (valor ou hash), ID de monitoramento
 *    (permitiria consultar a presença do aparelho), IDs de
 *    sessão, e-mail da conta Drive;
 *  - conteúdo de mensagens, dump/texto de tela (o node_text da
 *    auditoria de ajuda é omitido; entram só comando, pacote e
 *    resultado), objetivo da sessão de ajuda;
 *  - caminhos completos de arquivo: o Histórico guarda alguns
 *    (comando recebido, upload recusado), então toda linha livre
 *    passa por [sanitize], que reduz caminho a "…/nome-do-arquivo"
 *    — o nome basta para diagnosticar, a pasta inteira não.
 *
 * [sanitize] é defesa em profundidade sobre TODA linha livre
 * (histórico, detalhe de status, detalhe de auditoria, último
 * comando): mesmo que um registro futuro guarde algo que não
 * devia, o snapshot redige e-mail, link, caminho, UUID, código
 * de 6 dígitos, par chave=valor sensível e qualquer sequência
 * longa com cara de segredo (32+ caracteres de token/hash/ID).
 * Quem monta o snapshot (MainActivity) também não lê esses
 * valores — a redação é a segunda barreira, não a única.
 *
 * Tamanho: histórico cheio (100 linhas de até 240 caracteres)
 * mais as auditorias limitadas dão um teto de ~35 KB e um
 * típico de 5–15 KB — cabe numa colagem de chat e muito abaixo
 * do limite de texto de um intent de compartilhamento.
 *
 * Como RelayWatchdog.kt, é política pura: sem Android, sem
 * relógio próprio, sem I/O. Quem coleta os fatos (serviço,
 * PairingStore, logs, bateria) é a MainActivity/RelayService;
 * aqui só entram valores prontos e sai o texto.
 */

/** Fatos de conexão no instante do snapshot (RelayService). */
data class ConnectionDiagnostic(
    /** O serviço rodou neste processo? Falso = os fatos abaixo
     *  são o último status gravado, não o estado vivo. */
    val serviceRunning: Boolean,
    val statusKey: String,
    val statusDetail: String,
    /** Idade do status gravado, em ms; null se desconhecida. */
    val statusAgeMs: Long?,
    val serverConnected: Boolean,
    val museOnline: Boolean,
    val channelReady: Boolean,
    /** Relógio de parede da última troca de chaves completa
     *  neste processo; null = nenhuma desde que o app abriu. */
    val lastKeyExchangeWallMs: Long?,
    val keyExchangeRetryActive: Boolean,
    val keyExchangeRetryAttempt: Int,
    val keyExchangeNextDelayMs: Long,
    val outboundQueueSize: Int,
    val outboundQueueBytes: Int,
    /** Mensagens que não foram entregues e não são regeneráveis
     *  (rejeitadas, expiradas na fila, limpas sem entrega, chunk
     *  abortado), acumulado no aparelho. Instruções/device-info
     *  adiados não contam: eles são regenerados na conclusão do
     *  canal, não perdidos. */
    val undeliveredTotal: Int,
    val undeliveredLastReason: String?,
    val undeliveredLastWallMs: Long?,
    /** Eventos repetidos/inválidos resumidos pelo agregador
     *  anti-inundação (F-08), acumulado no aparelho: ataque não
     *  some do diagnóstico só porque o registro foi resumido. */
    val floodSuppressedTotal: Int,
    val floodLastWallMs: Long?,
    val lastCommand: String?,
    val working: Boolean
)

/** Validade da chave — só metadados, nunca o valor. */
data class PairingDiagnostic(
    val expired: Boolean,
    /** Duração escolhida; 0 = sem expiração. */
    val expiryDurationMs: Long,
    val countdownStarted: Boolean,
    val remainingMs: Long
)

/** Condições do aparelho que afetam o Bridge. */
data class DeviceDiagnostic(
    val appVersionName: String,
    val appVersionCode: Int,
    val androidRelease: String,
    val androidSdk: Int,
    val deviceModel: String,
    val batteryPct: Int?,
    val freeBytes: Long?,
    val totalBytes: Long?,
    /** "Wi-Fi", "dados móveis", "sem conexão", "outra rede". */
    val networkLabel: String,
    val batteryOptimizationExempt: Boolean,
    val allFilesAccess: Boolean,
    val grantedFolderCount: Int,
    val driveConnected: Boolean,
    val assistServiceEnabled: Boolean,
    val assistSessionActive: Boolean,
    val assistSessionRemainingMs: Long
)

/** Uma entrada da auditoria de sessão, sem os hashes da cadeia. */
data class SessionAuditDiagnostic(
    val wallMs: Long,
    val event: String,
    val detail: String
)

/**
 * Uma entrada da auditoria de ajuda, SEM o texto do nó tocado e
 * SEM o ID da sessão: comando, pacote e resultado bastam para
 * diagnosticar recusa (pacote bloqueado, tela travada etc.) sem
 * expor conteúdo de tela.
 */
data class AssistAuditDiagnostic(
    val wallMs: Long,
    val cmd: String,
    val packageName: String,
    val result: String
)

object DiagnosticSnapshot {

    /** Linhas do Histórico no snapshot (o app guarda 100). */
    const val MAX_HISTORY_LINES = 100

    /** Entradas da auditoria de sessão no snapshot. */
    const val MAX_SESSION_AUDIT_LINES = 50

    /** Entradas da auditoria de ajuda no snapshot. */
    const val MAX_ASSIST_AUDIT_LINES = 30

    /** Teto por linha livre, depois da redação. */
    const val MAX_LINE_CHARS = 240

    // Ordem da redação importa: primeiro os pares chave=valor e
    // links (que podem conter o resto), depois e-mail, caminho,
    // UUID, sequência longa e código de 6 dígitos.
    private val secretPair = Regex(
        "(?i)\\b(token|chave|senha|password|secret|device_id|" +
            "watch_id|session_id|goal|objetivo)\\s*[:=]\\s*\\S+"
    )
    private val url = Regex("(?i)https?://\\S+")
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    // Segmentos não-finais aceitam espaço dentro do nome da pasta
    // ("Minha Pasta/…") e no fim ("Emulador /Roms/…"): sem isso a
    // regex parava no espaço e o resto da árvore vazava. O
    // lookahead (?=/) impede engolir a frase depois do caminho.
    private val absolutePath = Regex(
        "/(?:storage|sdcard|data|mnt|system|proc|dev|etc|var|home|root|emulated)" +
            "(?:/[^\\s(),;\"'/]+(?: [^\\s(),;\"'/]+)* ?(?=/))*" +
            "(?:/[^\\s(),;\"'/]+)?"
    )
    private val contentUri = Regex("content://\\S+")
    private val relativePath = Regex(
        "(?:[A-Za-z0-9._~%+\\-]+/){2,}[A-Za-z0-9._~%+\\-]*"
    )
    private val uuid = Regex(
        "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    )
    private val longSecretLike = Regex("[A-Za-z0-9_\\-]{32,}")
    private val sixDigitCode = Regex("\\b\\d{6}\\b")

    /**
     * Redige uma linha livre para o snapshot. Caminho vira
     * "…/último-segmento" (o nome do arquivo diagnostica; a
     * árvore de pastas, não); o resto vira marcador explícito,
     * para quem lê saber que algo foi omitido e não que o campo
     * estava vazio. Datas do Histórico ("12/12 23:04") não são
     * caminho (uma barra só) e sobrevivem.
     */
    fun sanitize(raw: String): String {
        var text = raw
        text = secretPair.replace(text) { m ->
            val key = m.value.substringBefore('=').substringBefore(':').trim()
            "$key=[redigido]"
        }
        text = url.replace(text, "[link redigido]")
        text = email.replace(text, "[e-mail redigido]")
        text = contentUri.replace(text, "[caminho redigido]")
        text = absolutePath.replace(text) { m ->
            "…/" + m.value.trimEnd('/').substringAfterLast('/')
        }
        text = relativePath.replace(text) { m ->
            "…/" + m.value.trimEnd('/').substringAfterLast('/')
        }
        text = uuid.replace(text, "[id redigido]")
        text = longSecretLike.replace(text, "[redigido]")
        text = sixDigitCode.replace(text, "[código redigido]")
        text = text.replace(Regex("\\s+"), " ").trim()
        if (text.length > MAX_LINE_CHARS) {
            text = text.take(MAX_LINE_CHARS - 1) + "…"
        }
        return text
    }

    /** Duração legível curta: "45s", "3min 20s", "2h 5min", "3d 4h". */
    fun humanDuration(ms: Long): String {
        if (ms < 0) return "desconhecido"
        val totalSeconds = ms / 1000
        val days = totalSeconds / 86_400
        val hours = (totalSeconds % 86_400) / 3_600
        val minutes = (totalSeconds % 3_600) / 60
        val seconds = totalSeconds % 60
        return when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${minutes}min"
            minutes > 0 -> "${minutes}min ${seconds}s"
            else -> "${seconds}s"
        }
    }

    private fun yesNo(value: Boolean): String = if (value) "sim" else "não"

    private fun bytesHuman(bytes: Long?): String {
        if (bytes == null || bytes < 0) return "desconhecido"
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            "%.1f GB".format(java.util.Locale.US, gb)
        } else {
            "${bytes / (1024 * 1024)} MB"
        }
    }

    /**
     * Monta o texto do snapshot. [generatedAtText] e
     * [formatWallMs] vêm de quem chama (formatação de data é do
     * Android/locale, não desta política); [nowWallMs] é o
     * relógio de parede da geração, para as idades ("há X").
     * Idade negativa (relógio do aparelho ajustado para trás)
     * vira "desconhecido" em vez de um número sem sentido.
     */
    fun build(
        generatedAtText: String,
        nowWallMs: Long,
        formatWallMs: (Long) -> String,
        device: DeviceDiagnostic,
        connection: ConnectionDiagnostic,
        pairing: PairingDiagnostic,
        historyLines: List<String>,
        sessionAudit: List<SessionAuditDiagnostic>,
        sessionAuditTotal: Int,
        sessionAuditChainOk: Boolean,
        assistAudit: List<AssistAuditDiagnostic>,
        assistAuditTotal: Int,
        assistAuditChainOk: Boolean
    ): String {
        fun ageText(wallMs: Long?): String {
            if (wallMs == null || wallMs <= 0) return "nunca (neste processo)"
            val age = nowWallMs - wallMs
            val whenText = formatWallMs(wallMs)
            return if (age < 0) whenText
            else "$whenText (há ${humanDuration(age)})"
        }

        val out = StringBuilder()
        out.appendLine("Muse Bridge — diagnóstico")
        out.appendLine("Gerado em: $generatedAtText (no aparelho, pelo usuário)")
        out.appendLine(
            "Versão do app: ${sanitize(device.appVersionName)} " +
                "(build ${device.appVersionCode})"
        )
        out.appendLine(
            "Aparelho: ${sanitize(device.deviceModel)} — " +
                "Android ${sanitize(device.androidRelease)} " +
                "(API ${device.androidSdk})"
        )
        out.appendLine()
        out.appendLine("== Conexão agora ==")
        if (!connection.serviceRunning) {
            out.appendLine(
                "Serviço de conexão: não rodou neste processo " +
                    "(os fatos abaixo são o último status gravado)"
            )
        }
        out.appendLine("Status: ${sanitize(connection.statusKey)}")
        out.appendLine("Detalhe: ${sanitize(connection.statusDetail)}")
        if (connection.statusAgeMs != null) {
            out.appendLine(
                "Status atualizado há: " +
                    humanDuration(connection.statusAgeMs)
            )
        }
        // Sem serviço neste processo, os três fatos são o padrão
        // falso do espelho, não medição: dizer "não" ao lado de um
        // status gravado "connected" seria contradição. Desconhecido
        // é a verdade (o status gravado acima continua valendo).
        fun fact(value: Boolean): String =
            if (connection.serviceRunning) yesNo(value)
            else "desconhecido (serviço não rodou neste processo)"
        out.appendLine(
            "Socket com o servidor: ${fact(connection.serverConnected)}"
        )
        out.appendLine("Muse na sala: ${fact(connection.museOnline)}")
        out.appendLine(
            "Canal criptografado pronto: ${fact(connection.channelReady)}"
        )
        out.appendLine(
            "Última troca de chaves completa: " +
                ageText(connection.lastKeyExchangeWallMs)
        )
        out.appendLine(
            if (connection.keyExchangeRetryActive) {
                "Reenvio da troca de chaves: ativo " +
                    "(tentativa ${connection.keyExchangeRetryAttempt}; " +
                    "próxima em até " +
                    "${(connection.keyExchangeNextDelayMs / 1000).coerceAtLeast(1)}s)"
            } else {
                "Reenvio da troca de chaves: inativo"
            }
        )
        out.appendLine(
            "Fila de saída: ${connection.outboundQueueSize} " +
                "mensagem(ns), ${connection.outboundQueueBytes} bytes"
        )
        out.appendLine(
            "Mensagens não entregues (acumulado no aparelho): " +
                connection.undeliveredTotal
        )
        if (connection.undeliveredTotal > 0) {
            out.appendLine(
                "Última não entrega: " +
                    sanitize(connection.undeliveredLastReason ?: "?") +
                    " — " + ageText(connection.undeliveredLastWallMs)
            )
        }
        if (connection.floodSuppressedTotal > 0) {
            out.appendLine(
                "Mensagens inválidas/repetidas resumidas " +
                    "(acumulado no aparelho): " +
                    connection.floodSuppressedTotal +
                    " — última: " +
                    ageText(connection.floodLastWallMs)
            )
        }
        out.appendLine(
            "Executando comando agora: ${yesNo(connection.working)}"
        )
        if (!connection.lastCommand.isNullOrBlank()) {
            out.appendLine(
                "Último comando: ${sanitize(connection.lastCommand)}"
            )
        }
        out.appendLine()
        out.appendLine("== Pareamento (só validade, nunca a chave) ==")
        out.appendLine(
            when {
                pairing.expired ->
                    "Chave expirada (acesso cortado até revogar e " +
                        "gerar uma nova)"
                pairing.expiryDurationMs <= 0 ->
                    "Sem expiração"
                !pairing.countdownStarted ->
                    "Validade de ${humanDuration(pairing.expiryDurationMs)}; " +
                        "contagem ainda não começou " +
                        "(começa quando o Muse conectar)"
                else ->
                    "Expira em ${humanDuration(pairing.remainingMs)} " +
                        "(validade de " +
                        "${humanDuration(pairing.expiryDurationMs)})"
            }
        )
        out.appendLine()
        out.appendLine("== Aparelho ==")
        out.appendLine(
            "Bateria: " +
                (device.batteryPct?.let { "$it%" } ?: "desconhecida")
        )
        out.appendLine(
            "Espaço livre: ${bytesHuman(device.freeBytes)} de " +
                bytesHuman(device.totalBytes)
        )
        out.appendLine("Rede: ${sanitize(device.networkLabel)}")
        out.appendLine(
            "Protegido contra economia de bateria: " +
                yesNo(device.batteryOptimizationExempt)
        )
        out.appendLine(
            "Acesso a todos os arquivos: ${yesNo(device.allFilesAccess)}; " +
                "pastas escolhidas (atalhos, não são limite de " +
                "acesso): ${device.grantedFolderCount}"
        )
        out.appendLine(
            "Google Drive conectado: ${yesNo(device.driveConnected)}"
        )
        out.appendLine(
            "Serviço de acessibilidade (ajuda na tela): " +
                if (device.assistServiceEnabled) "ativo" else "inativo"
        )
        out.appendLine(
            if (device.assistSessionActive) {
                "Sessão de ajuda ativa: sim " +
                    "(restam ${humanDuration(device.assistSessionRemainingMs)}; " +
                    "objetivo omitido)"
            } else {
                "Sessão de ajuda ativa: não"
            }
        )
        out.appendLine()
        val history = historyLines.take(MAX_HISTORY_LINES)
        out.appendLine(
            "== Histórico (mais recente primeiro, ${history.size} linhas) =="
        )
        if (history.isEmpty()) {
            out.appendLine("(vazio)")
        } else {
            history.forEach { out.appendLine(sanitize(it)) }
        }
        out.appendLine()
        val session = sessionAudit.takeLast(MAX_SESSION_AUDIT_LINES)
        out.appendLine(
            "== Auditoria de sessão (últimas ${session.size} de " +
                "$sessionAuditTotal; cadeia íntegra: " +
                "${yesNo(sessionAuditChainOk)}) =="
        )
        if (session.isEmpty()) {
            out.appendLine("(vazia)")
        } else {
            session.forEach { entry ->
                val detail = sanitize(entry.detail)
                out.appendLine(
                    formatWallMs(entry.wallMs) + " — " +
                        sanitize(entry.event) +
                        if (detail.isEmpty()) "" else " ($detail)"
                )
            }
        }
        out.appendLine()
        val assist = assistAudit.takeLast(MAX_ASSIST_AUDIT_LINES)
        out.appendLine(
            "== Auditoria de ajuda na tela (últimas ${assist.size} de " +
                "$assistAuditTotal; cadeia íntegra: " +
                "${yesNo(assistAuditChainOk)}; " +
                "texto da tela e ID de sessão omitidos) =="
        )
        if (assist.isEmpty()) {
            out.appendLine("(vazia)")
        } else {
            assist.forEach { entry ->
                out.appendLine(
                    formatWallMs(entry.wallMs) + " — " +
                        sanitize(entry.cmd) + " em " +
                        sanitize(entry.packageName) + ": " +
                        sanitize(entry.result)
                )
            }
        }
        out.appendLine()
        out.appendLine(
            "Omitido de propósito: chave de pareamento, IDs, " +
                "e-mail, conteúdo de mensagens, texto/dump de tela, " +
                "objetivo da ajuda e caminhos completos de arquivo."
        )
        return out.toString()
    }
}
