package com.jonathas.musebridge

import android.content.Context
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Histórico detalhado de atividades do app (conexões, comandos
 *  recebidos do Muse, uploads, pareamento e Drive), mostrado na aba
 *  Início. Guarda as 100 entradas mais recentes com data e hora. */
object ActivityLog {
    private const val PREFS = "muse_bridge_activity"
    private const val KEY = "entries"
    private const val MAX = 100

    fun log(context: Context, message: String) {
        val entries = entries(context).toMutableList()
        val time = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR")).format(Date())
        entries.add(0, "$time — $message")
        while (entries.size > MAX) entries.removeAt(entries.size - 1)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, JSONArray(entries).toString()).apply()
    }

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

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }
}
