package com.jonathas.musebridge

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.util.UUID

/**
 * ID de monitoramento (watch_id): identifica este aparelho para
 * a consulta de presença (GET /presence/<id>), que responde
 * apenas online/assist. Ele NÃO dá acesso a arquivos nem
 * substitui a chave de pareamento — mas quem o conhece consegue
 * sondar o padrão online/offline do aparelho (F-15), então fica
 * oculto na UI e pode ser trocado manualmente (rotate).
 *
 * POR QUE ELE MUDOU A CADA INSTALAÇÃO (investigado 2026-12-20):
 * o ID era um UUID aleatório guardado só no armazenamento do
 * app (prefs criptografadas). Instalação POR CIMA preserva esse
 * armazenamento — mas o ID mudou nas #233 e #234 mesmo assim, e
 * a chave de pareamento também era nova a cada vez (o Jonathas
 * colou uma chave diferente em 14, 19 e 20/12). As duas coisas
 * juntas só acontecem quando os dados do app são apagados:
 * desinstalar antes de instalar (o fluxo do Play Protect empurra
 * para isso) ou limpar dados. Sem dados, não há onde um UUID
 * aleatório sobreviver — e os vigias do Muse apontavam para um
 * ID morto até serem atualizados à mão.
 *
 * CORREÇÃO: o ID passa a ser DERIVADO, não sorteado:
 *
 *   watch_id = UUID(SHA-256("muse-bridge-watch-v1:<época>:<ANDROID_ID>"))
 *
 * O ANDROID_ID (Settings.Secure) sobrevive a desinstalar e
 * reinstalar com a mesma chave de assinatura no mesmo usuário
 * (desde o Android 8 ele é por app+assinatura+usuário), então o
 * watch_id volta igual depois de instalação limpa e os vigias
 * continuam funcionando sem atualização manual. Ele muda em
 * restauração de fábrica, troca de usuário do aparelho ou troca
 * da chave de assinatura — nesses casos é outro aparelho, para
 * todos os efeitos.
 *
 * Segurança: o ID derivado continua sendo um valor de 122 bits
 * efetivos que ninguém adivinha sem o ANDROID_ID (que outros
 * apps não leem: cada app vê um ANDROID_ID diferente). O custo
 * é a persistência: se o ID vazar, reinstalar NÃO o troca mais.
 * Para isso existe o rotate: ele incrementa a ÉPOCA guardada
 * nas prefs criptografadas e o ID derivado muda na hora. Limite
 * declarado: a época mora nos dados do app; uma instalação
 * limpa DEPOIS de rotacionar volta à época 0 e ao ID original —
 * quem rotacionou por vazamento e depois desinstalou deve
 * rotacionar de novo. Pareamento/revogação não são afetados:
 * o watch_id nunca foi credencial de acesso.
 *
 * Fallback: sem ANDROID_ID utilizável (raro; alguns emuladores
 * devolvem vazio ou o valor conhecido 9774d56d682e549c), volta
 * ao comportamento antigo — UUID aleatório persistido nas prefs
 * criptografadas (com migração do legado), que muda em
 * instalação limpa. Disponibilidade da presença vence.
 *
 * Troca única declarada: quem tinha o ID aleatório antigo passa
 * ao derivado na primeira leitura desta versão — os vigias
 * precisam do ID novo UMA vez (device-info o entrega ao Muse
 * na conexão, como sempre).
 */
object WatchId {
    private const val KEY = "watch_id"
    private const val EPOCH_KEY = "watch_epoch"
    private const val LEGACY_PREFS = "bridge_prefs"
    private const val ENCRYPTED_PREFS = "muse_bridge_watch"
    private const val DOMAIN = "muse-bridge-watch-v1"
    /** ANDROID_ID defeituoso conhecido (emuladores antigos). */
    private const val BROKEN_ANDROID_ID = "9774d56d682e549c"

    private fun encryptedPrefs(context: Context): SharedPreferences? =
        try {
            EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_PREFS,
                MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            null
        }

    private fun androidId(context: Context): String? = try {
        Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID
        )?.takeIf { it.isNotBlank() && it != BROKEN_ANDROID_ID }
    } catch (_: Exception) {
        null
    }

    /** UUID v4-formatado a partir do hash (versão/variante nos
     *  bits certos, para o formato ser o mesmo UUID de sempre
     *  no hello e na URL de presença). */
    private fun derive(androidId: String, epoch: Int): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("$DOMAIN:$epoch:$androidId".toByteArray(Charsets.UTF_8))
        val bytes = hash.copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        return UUID(
            bytes.foldIndexed(0L) { i, acc, b ->
                if (i < 8) (acc shl 8) or (b.toLong() and 0xFF) else acc
            },
            bytes.foldIndexed(0L) { i, acc, b ->
                if (i >= 8) (acc shl 8) or (b.toLong() and 0xFF) else acc
            }
        ).toString()
    }

    /** Época de rotação persistida (0 = nunca rotacionou). Leitura
     *  cifrada que falha cai para 0: o ID volta ao derivado
     *  original em vez de quebrar a presença. */
    private fun epoch(context: Context): Int = try {
        encryptedPrefs(context)?.getInt(EPOCH_KEY, 0) ?: 0
    } catch (_: Exception) {
        0
    }

    /** ID aleatório persistido (fallback sem ANDROID_ID): o
     *  existente nas prefs criptografadas, migrado do legado, ou
     *  um novo. Mesmo comportamento de antes da derivação. */
    private fun storedRandomId(context: Context): String {
        val legacy = context.getSharedPreferences(
            LEGACY_PREFS, Context.MODE_PRIVATE
        )
        val encrypted = encryptedPrefs(context)
        if (encrypted != null) {
            try {
                encrypted.getString(KEY, null)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
                val migrated = legacy.getString(KEY, null)
                    ?.takeIf { it.isNotBlank() }
                val id = migrated ?: UUID.randomUUID().toString()
                // commit(), não apply(): este valor precisa
                // sobreviver a um kill imediato do processo.
                encrypted.edit().putString(KEY, id).commit()
                if (migrated != null) legacy.edit().remove(KEY).commit()
                return id
            } catch (_: Exception) {
                // Cai para as prefs comuns abaixo.
            }
        }
        return legacy.getString(KEY, null)?.takeIf { it.isNotBlank() }
            ?: run {
                val fresh = UUID.randomUUID().toString()
                legacy.edit().putString(KEY, fresh).commit()
                fresh
            }
    }

    @Synchronized
    fun get(context: Context): String {
        val id = androidId(context) ?: return storedRandomId(context)
        return derive(id, epoch(context))
    }

    /** Troca o ID (rotação manual, F-15): incrementa a época e o
     *  derivado muda; no fallback aleatório, sorteia outro. Vale
     *  a partir do próximo hello — a tela orienta tocar em
     *  Reconectar e atualizar o monitoramento com o ID novo. */
    @Synchronized
    fun rotate(context: Context): String {
        val id = androidId(context)
        if (id == null) {
            val fresh = UUID.randomUUID().toString()
            val legacy = context.getSharedPreferences(
                LEGACY_PREFS, Context.MODE_PRIVATE
            )
            try {
                val encrypted = encryptedPrefs(context)
                if (encrypted != null) {
                    encrypted.edit().putString(KEY, fresh).commit()
                    legacy.edit().remove(KEY).commit()
                } else {
                    legacy.edit().putString(KEY, fresh).commit()
                }
            } catch (_: Exception) {
                legacy.edit().putString(KEY, fresh).commit()
            }
            return fresh
        }
        val next = epoch(context) + 1
        try {
            // commit(): se o processo morrer antes do flush, a
            // rotação se perderia e o ID "trocado" voltaria.
            encryptedPrefs(context)?.edit()
                ?.putInt(EPOCH_KEY, next)?.commit()
        } catch (_: Exception) {
            // Sem persistir a época, o ID novo vale só até o
            // processo morrer; a tela já orienta atualizar o
            // monitoramento, e o device-info entrega o vigente.
        }
        return derive(id, next)
    }
}
