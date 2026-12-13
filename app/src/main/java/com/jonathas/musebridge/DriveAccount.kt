package com.jonathas.musebridge

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes

/**
 * Google Drive account for direct uploads from the phone.
 *
 * The user connects their Google account once, in the app menu
 * ("Conectar ao Google Drive"), granting only the DRIVE_FILE scope:
 * the app can only touch files it creates or the user opens with it.
 * Muse then commands an upload over the relay by naming the source
 * file and the destination Drive folder — the app uploads straight
 * to Drive, without routing the file through Muse.
 */
object DriveAccount {

    private const val PREFS = "drive_account"
    private const val KEY_EMAIL = "email"

    fun signInClient(context: Context): GoogleSignInClient {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DriveScopes.DRIVE_FILE))
            .build()
        return GoogleSignIn.getClient(context, options)
    }

    fun signInIntent(context: Context): Intent = signInClient(context).signInIntent

    fun signedInAccount(context: Context): GoogleSignInAccount? =
        GoogleSignIn.getLastSignedInAccount(context)

    fun rememberEmail(context: Context, email: String?) {
        if (email == null) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_EMAIL, email).apply()
    }

    fun savedEmail(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EMAIL, null)

    /** Desconecta revogando a concessão (F-14). Antes era só
     *  signOut(): a sessão local caía, mas a permissão concedida
     *  ao app continuava valendo na conta Google. Agora
     *  revokeAccess() revoga a concessão e encerra a sessão;
     *  signOut() roda ao final de qualquer forma. A revogação é
     *  assíncrona e precisa da conta ainda presente, por isso vem
     *  antes do signOut — a tela pode mostrar "conectado" por
     *  instantes até concluir. O resultado é registrado no
     *  Histórico e na auditoria: se a revogação falhar (sem rede,
     *  por exemplo), o registro diz isso honestamente em vez de
     *  fingir que a concessão caiu. */
    fun signOut(context: Context) {
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_EMAIL).apply()
        val client = signInClient(appContext)
        client.revokeAccess().addOnCompleteListener { task ->
            // O listener roda na main thread e o registro de
            // auditoria faz parse de até 1000 entradas + commit()
            // síncrono: fora da main, para não travar a tela.
            val auditEvent = if (task.isSuccessful) {
                "drive_access_revoked"
            } else {
                "drive_access_revoke_failed"
            }
            val historyText = if (task.isSuccessful) {
                "Permissão do Google Drive revogada na conta."
            } else {
                "Sessão do Drive encerrada, mas a revogação da " +
                    "permissão na conta falhou (sem rede?). " +
                    "Confira em myaccount.google.com/permissions."
            }
            Thread {
                SessionAuditLog.log(appContext, auditEvent)
                ActivityLog.log(appContext, historyText)
            }.start()
            client.signOut()
        }
    }

    /** Drive service for the signed-in account, or null when not connected. */
    fun driveService(context: Context): Drive? {
        val account = signedInAccount(context) ?: return null
        val credential = GoogleAccountCredential.usingOAuth2(
            context, listOf(DriveScopes.DRIVE_FILE)
        ).apply { selectedAccount = account.account }
        // Timeouts explícitos (F-10/F-14): sem eles, uma rede que
        // morre no meio do upload segura a fila única de comandos
        // pelo tempo que a biblioteca decidir insistir. 30 s para
        // conectar e 120 s por bloco de 256 KB é folga ampla para
        // rede lenta sem virar espera infinita; o aborto por
        // expiração/rede é conferido entre blocos pelo stream
        // guardado do DriveUpload.
        val initializer = HttpRequestInitializer { request ->
            credential.initialize(request)
            request.connectTimeout = 30_000
            request.readTimeout = 120_000
        }
        return Drive.Builder(NetHttpTransport(), GsonFactory(), initializer)
            .setApplicationName("Muse Bridge")
            .build()
    }
}
