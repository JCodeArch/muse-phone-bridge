package com.jonathas.musebridge

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Pastas escolhidas no seletor do Android (SAF), exibidas na aba
 * Arquivos como atalhos/organização.
 *
 * NÃO é fronteira de acesso (F-05): os comandos do Muse chegam pelo
 * canal autenticado e alcançam o armazenamento compartilhado inteiro
 * quando o acesso a todos os arquivos está liberado — decisão do
 * dono, dita honestamente na UI. Este registro só alimenta a tela;
 * remover uma pasta libera a permissão persistente que o Android deu
 * ao app para ela.
 */
class FolderGrantStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("muse_bridge_folders", Context.MODE_PRIVATE)

    fun add(uri: Uri) {
        val granted = all().toMutableSet()
        granted.add(uri.toString())
        prefs.edit().putStringSet("folders", granted).apply()
    }

    fun all(): Set<String> = prefs.getStringSet("folders", emptySet()) ?: emptySet()

    fun remove(uri: Uri) {
        // Prefs primeiro: releasePersistableUriPermission lança
        // SecurityException se a permissão não estiver mais
        // retida (liberada pelo sistema, concessão antiga) e,
        // lançando antes, a pasta ficava presa na lista para
        // sempre, com crash a cada tentativa de remover.
        val granted = all().toMutableSet()
        granted.remove(uri.toString())
        prefs.edit().putStringSet("folders", granted).apply()
        try {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Permissão já não retida: nada a liberar.
        }
    }
}
