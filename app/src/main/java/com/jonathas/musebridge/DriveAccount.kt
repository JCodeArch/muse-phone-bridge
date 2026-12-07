package com.jonathas.musebridge

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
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

    fun signOut(context: Context) {
        signInClient(context).signOut()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_EMAIL).apply()
    }

    /** Drive service for the signed-in account, or null when not connected. */
    fun driveService(context: Context): Drive? {
        val account = signedInAccount(context) ?: return null
        val credential = GoogleAccountCredential.usingOAuth2(
            context, listOf(DriveScopes.DRIVE_FILE)
        ).apply { selectedAccount = account.account }
        return Drive.Builder(NetHttpTransport(), GsonFactory(), credential)
            .setApplicationName("Muse Bridge")
            .build()
    }
}
