package com.jonathas.musebridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Política da assistência remota (Fase 0: base pronta para as Fases
 * 1–4; nenhum comando de assistência existe ainda).
 *
 * Decisões do Jonathas (§8 do documento de segurança):
 * - NÃO há allowlist de apps/jogos: o usuário decide por pedido e o
 *   Muse julga se é possível fazer o que foi pedido. Por isso este
 *   arquivo NÃO tem allowlist.
 * - O que sustenta a segurança são as BLOCKLISTS DURAS abaixo, que
 *   valem sem exceção, nem por pedido do Muse: banco/pagamento,
 *   senha, telas de segurança, diálogos de permissão do sistema,
 *   instalar/desinstalar. E: sessão só começa com toque físico no
 *   aparelho, expira em 15 min, idle de 3 min, botão PARAR.
 * - Códigos 2FA: bloqueados sempre (redigidos nos dumps) — Q4.
 * - Sem envio de mensagens em nome dele na v1 — Q5.
 * - Sem screenshot nesta fase (só texto; foto da tela é futura) — Q6.
 * - Rede da sessão: mesma regra dos uploads, só Wi-Fi por padrão — Q7.
 */
object AssistPolicy {
    // Sessão (Q2: 15 min padrão, 3 min sem comando para encerrar).
    const val SESSION_MAX_MS = 15 * 60 * 1000L
    const val IDLE_TIMEOUT_MS = 3 * 60 * 1000L
    // Sem espera entre sessões (pedido do Jonathas, 2026-12-22:
    // "não deveria demorar tanto para eu poder iniciar outra
    // sessão"). O cooldown de 60 s recusava o novo Iniciar mesmo
    // com a tela já liberada. Quem limita abuso continua sendo:
    // sessão só com toque físico no aparelho, uma por vez,
    // expiração/idle, teto de ações e rate limit de ação.
    const val COOLDOWN_BETWEEN_SESSIONS_MS = 0L
    const val MAX_ACTIONS_PER_SESSION = 150
    // 600 ms (2026-12-24, "tempo de resposta tem que ser mais
    // rápido"): 2 s fazia cada sequência guiada (ler tela →
    // tocar → ler) custar 4 s+ só de espera artificial. 600 ms
    // mantém o anti-spam (teto de 150 ações/sessão, comunicação
    // com teto próprio e o limite global de 20 comandos/10 s
    // continuam) e deixa a sequência fluida.
    const val MIN_ACTION_INTERVAL_MS = 600L

    // Dumps de tela (v1: só texto; sem screenshot — Q6 é futuro).
    const val MAX_DUMP_NODES = 200
    const val MAX_DUMP_BYTES = 8 * 1024

    /** Pacotes que a sessão NUNCA toca. Por palavra-chave no nome do
     *  pacote (minúsculas), mais os pacotes exatos de sistema. */
    private val BLOCKED_PACKAGE_KEYWORDS = listOf(
        // Bancos e pagamentos.
        "bank", "banco", "pix", "pagseguro", "pagbank", "mercadopago",
        "picpay", "nubank", "itau", "bradesco", "santander", "caixa",
        "inter", "c6bank", "neon", "next", "original", "safra", "btg",
        "xp", "rico", "clear", "wallet", "carteira", "paypal", "venmo",
        "stone", "getnet", "rede", "cielo", "infinitepay", "ton",
        // Gerenciadores de senha e autenticadores (2FA).
        "1password", "bitwarden", "lastpass", "keepass", "dashlane",
        "authenticator", "authy", "googleauthenticator", "totp",
        // Instaladores e telas de permissão.
        "packageinstaller", "permissioncontroller"
    )
    private val BLOCKED_PACKAGES_EXACT = setOf(
        "com.android.vending", // Play Store
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.google.android.permissioncontroller"
    )

    fun isPackageBlocked(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        if (pkg in BLOCKED_PACKAGES_EXACT) return true
        return BLOCKED_PACKAGE_KEYWORDS.any { pkg.contains(it) }
    }

    /** Telas de Configurações que a sessão NUNCA abre. */
    private val BLOCKED_SETTINGS_ACTIONS = setOf(
        "android.settings.SECURITY_SETTINGS",
        "android.settings.DEVICE_ADMIN_SETTINGS",
        "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
        "android.settings.MANAGE_OVERLAY_PERMISSION",
        "android.settings.ACCESSIBILITY_SETTINGS",
        "android.settings.APPLICATION_DETAILS_SETTINGS",
        "android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS",
        "android.settings.MANAGE_APPLICATIONS_SETTINGS",
        "android.settings.ADD_ACCOUNT_SETTINGS",
        "android.settings.SYNC_SETTINGS",
        "android.settings.PRIVACY_SETTINGS",
        "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
    )

    fun isSettingsActionBlocked(action: String): Boolean =
        action in BLOCKED_SETTINGS_ACTIONS

    /** Diálogos de permissão do sistema: o usuário toca ele mesmo
     *  (Q3). O app nunca toca em "Permitir". */
    fun isSystemPermissionDialog(packageName: String): Boolean =
        packageName == "com.google.android.permissioncontroller" ||
            packageName == "com.android.packageinstaller" ||
            packageName == "com.google.android.packageinstaller"

    /** Palavras que indicam confirmação financeira ou exclusão de
     *  conta (pt-BR e inglês). O telefone recusa tocar nesses nós. */
    private val CONFIRMATION_WORDS = listOf(
        "confirmar", "pagar", "transferir", "enviar pix", "aprovar",
        "excluir conta", "apagar conta", "encerrar conta",
        "confirm", "pay", "transfer", "send pix", "approve",
        "delete account", "close account"
    )

    fun isConfirmationText(text: String): Boolean {
        val t = text.lowercase()
        return CONFIRMATION_WORDS.any { t.contains(it) }
    }

    /** Redige códigos de 6 dígitos (2FA) em texto de dump: Q4 manda
     *  bloquear sempre, sem interruptor para liberar. */
    fun redactSixDigitCodes(text: String): String =
        Regex("(?<!\\d)\\d{6}(?!\\d)").replace(text, "••••••")

    /** Rede da sessão: mesma regra dos uploads (Q7) — só Wi-Fi por
     *  padrão, liberável na aba Drive do app. */
    fun isSessionNetworkAllowed(context: Context): Boolean {
        val prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("allow_mobile_uploads", false)) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val onCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return onWifi || !onCellular
    }
}
