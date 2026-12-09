package com.jonathas.musebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Religa o RelayService quando o app é arrastado dos Recentes: o
 * onTaskRemoved do serviço agenda um alarme de 1 s para cá, e o
 * receiver reinicia o serviço em primeiro plano para a conexão com
 * o Muse voltar sozinha, sem o usuário precisar reabrir o app.
 */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            context.startForegroundService(
                Intent(context, RelayService::class.java)
            )
        } catch (_: Exception) {
            // O sistema recusou o reinício (ex.: app parado à força);
            // nada a fazer aqui — o usuário reabre o app.
        }
    }
}
