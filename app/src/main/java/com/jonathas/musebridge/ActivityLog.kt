package com.jonathas.musebridge

import android.content.Context
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Nome reduzido para registros (Histórico e auditoria, F-07): só o
 *  último segmento do caminho, truncado e sem caracteres que possam
 *  injetar texto no registro. O nome do arquivo ajuda o dono a
 *  reconhecer o que aconteceu; a árvore de pastas completa não
 *  diagnostica nada e expõe a organização pessoal dele a quem ler
 *  o Histórico, o snapshot ou uma captura de tela. Nunca devolve
 *  caminho, nunca devolve conteúdo. */
object LogNames {
    private const val MAX_NAME_CHARS = 60

    fun reduced(pathOrName: String): String {
        val base = pathOrName.trim().trimEnd('/')
            .substringAfterLast('/')
            .replace(Regex("[\\r\\n|]"), " ")
            .trim()
        if (base.isEmpty()) return "(sem nome)"
        return if (base.length > MAX_NAME_CHARS) {
            base.take(MAX_NAME_CHARS - 1) + "…"
        } else {
            base
        }
    }
}

/** Histórico detalhado de atividades do app (conexões, comandos
 *  recebidos do Muse, uploads, pareamento e Drive), mostrado na aba
 *  Início. Guarda as 100 entradas mais recentes com data e hora.
 *
 *  Todos os métodos são @Synchronized no monitor do objeto (P0-4):
 *  log() é um ler-modificar-escrever sobre a lista inteira, e é
 *  chamado de várias threads ao mesmo tempo (main, thread de
 *  comandos, threads do OkHttp). Sem o lock, dois registros
 *  simultâneos liam a mesma lista e o segundo sobrescrevia o
 *  primeiro — justamente os registros de falha da fila de saída,
 *  que acontecem em rajada quando o canal cai, se perdiam na
 *  corrida. entries()/clear() entram no mesmo lock para uma
 *  limpeza não ressuscitar entradas nem uma leitura ver a lista
 *  no meio de uma escrita; a chamada interna log() -> entries() é
 *  reentrante no mesmo monitor, sem deadlock.
 *
 *  Redação central (F-07): toda linha passa por redact() antes de
 *  gravar — caminho completo do armazenamento vira "…/nome" e
 *  e-mail vira marcador. É defesa em profundidade no ponto único
 *  de escrita: mesmo um chamador que monte a frase com caminho
 *  completo ou com o e-mail da conta (ex.: "Drive conectado
 *  (fulano@…)") não grava a exposição. O e-mail continua visível
 *  onde ele é a informação (aba Drive), só não fica repetido no
 *  Histórico apagável e no snapshot gerado a partir dele. A
 *  redação é idempotente com o sanitize() do snapshot.
 *
 *  O Histórico continua apagável pelo dono de propósito: ele é a
 *  vista amigável. A trilha íntegra é o SessionAuditLog (F-07). */
object ActivityLog {
    private const val PREFS = "muse_bridge_activity"
    private const val KEY = "entries"
    private const val MAX = 100

    private val emailRegex =
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    // Segmentos não-finais aceitam espaço DENTRO do nome da pasta
    // ("Minha Pasta/…") e espaço no fim ("Emulador /Roms/…", caso
    // real do aparelho): sem isso a regex parava no espaço e o
    // resto da árvore vazava ("…/Minha Pasta/segredo.txt"). O
    // lookahead (?=/) limita os espaços a segmentos que ainda têm
    // outro segmento depois — a frase após o caminho não é
    // engolida. O segmento final é o nome do arquivo, sem espaço.
    private val storagePathRegex = Regex(
        "/storage/emulated/0" +
            "(?:/[^\\s(),;\"'/]+(?: [^\\s(),;\"'/]+)* ?(?=/))*" +
            "(?:/[^\\s(),;\"'/]+)?"
    )
    private val otherAbsPathRegex = Regex(
        "/(?:data|sdcard|mnt)" +
            "(?:/[^\\s(),;\"'/]+(?: [^\\s(),;\"'/]+)* ?(?=/))*" +
            "(?:/[^\\s(),;\"'/]+)?"
    )
    // UUID (ID de monitoramento/sessão) e sequência longa com cara
    // de chave (a chave de pareamento tem 43 caracteres): a chave
    // nunca pode ficar registrada, nem por um chamador descuidado.
    private val uuidRegex = Regex(
        "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    )
    private val longSecretRegex = Regex("[A-Za-z0-9_\\-]{40,}")
    private val lineBreakRegex = Regex("[\\r\\n\\t\\u2028\\u2029]+")
    // Resto de caminho com espaço numa pasta ("Emulador /Roms/…"):
    // a regex do caminho absoluto para no espaço e sobraria a
    // árvore a partir dali. Sequência com 2+ barras vira nome
    // reduzido; data "12/12" (uma barra) não é caminho e fica.
    private val relativePathRegex =
        Regex("(?:[^\\s(),;\"'/]+/){2,}[^\\s(),;\"']*")

    /** Redige caminho completo, e-mail e segredo de uma linha
     *  livre. Quebra de linha vira espaço: uma entrada do
     *  Histórico é UMA linha — sem isso, nome de arquivo ou ação
     *  com "\n" injetava uma linha falsa com cara de registro. */
    fun redact(message: String): String {
        var text = lineBreakRegex.replace(message, " ")
        text = uuidRegex.replace(text, "[id oculto]")
        text = longSecretRegex.replace(text, "[oculto]")
        text = emailRegex.replace(text, "[e-mail oculto]")
        text = storagePathRegex.replace(text) { m ->
            val trimmed = m.value.trimEnd('/')
            if (trimmed == "/storage/emulated/0") {
                "armazenamento do celular"
            } else {
                "…/" + LogNames.reduced(trimmed)
            }
        }
        text = otherAbsPathRegex.replace(text) { m ->
            "…/" + LogNames.reduced(m.value)
        }
        text = relativePathRegex.replace(text) { m ->
            "…/" + LogNames.reduced(m.value)
        }
        return text
    }

    @Synchronized
    fun log(context: Context, message: String) {
        write(context, message, commit = false)
    }

    /** Como log(), mas grava de forma síncrona (commit). Só para o
     *  registro final antes de o processo morrer de propósito
     *  (Desligar, F-10): com apply() a escrita assíncrona podia
     *  perder a corrida com o killProcess e a última linha — a que
     *  diz que a transferência foi interrompida — sumia. */
    @Synchronized
    fun logSync(context: Context, message: String) {
        write(context, message, commit = true)
    }

    private fun write(context: Context, message: String, commit: Boolean) {
        val entries = entries(context).toMutableList()
        val time = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR")).format(Date())
        entries.add(0, "$time — ${redact(message)}")
        while (entries.size > MAX) entries.removeAt(entries.size - 1)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, JSONArray(entries).toString())
        if (commit) editor.commit() else editor.apply()
    }

    @Synchronized
    fun entries(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }
}
