package com.example.luca_wallet

import android.app.Activity
import android.content.Context
import com.microsoft.identity.client.AcquireTokenParameters
import com.microsoft.identity.client.AcquireTokenSilentParameters
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.ISingleAccountPublicClientApplication
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.SignInParameters
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.exception.MsalUiRequiredException

/**
 * Login Microsoft per scrivere la coda su OneDrive via Graph (docs/DISEGNO_CODA_GRAPH.md).
 *
 * MSAL in modalità account singolo, solo account personali (res/raw/auth_config.json). Il login
 * si fa una volta nel browser; poi il token si rinnova in silenzio, anche da un worker.
 *
 * ⚠️ Tutto tranne [signIn] è BLOCCANTE, e MSAL lo rifiuta sul main thread: si chiama da
 * Dispatchers.IO o da un worker.
 */
object OneDriveAuth {

    /** Permesso Graph delegato registrato sul portale Entra: lettura e scrittura dei propri file. */
    val SCOPES = listOf("Files.ReadWrite")

    @Volatile private var istanza: ISingleAccountPublicClientApplication? = null

    /** Istanza unica di MSAL, creata alla prima richiesta (legge auth_config.json). Bloccante. */
    @Synchronized
    fun app(context: Context): ISingleAccountPublicClientApplication =
        istanza ?: PublicClientApplication.createSingleAccountPublicClientApplication(
            context.applicationContext, R.raw.auth_config
        ).also { istanza = it }

    /** Account collegato, o null se non c'è. Bloccante. */
    fun account(context: Context): IAccount? = app(context).currentAccount.currentAccount

    /**
     * Login interattivo nel browser. Va chiamato sul main thread, con l'istanza già creata su IO
     * (vedi [app]). [onDone] riceve null se il login è riuscito, altrimenti il motivo.
     */
    fun signIn(activity: Activity, app: ISingleAccountPublicClientApplication, onDone: (String?) -> Unit) {
        app.signIn(
            SignInParameters.builder()
                .withActivity(activity)
                .withScopes(SCOPES)
                .withCallback(object : AuthenticationCallback {
                    override fun onSuccess(result: IAuthenticationResult) = onDone(null)
                    override fun onError(e: MsalException) = onDone(e.message ?: e.errorCode)
                    override fun onCancel() = onDone("Accesso annullato")
                })
                .build()
        )
    }

    /**
     * Rifà l'accesso quando il token non si rinnova più da sé (password cambiata, mesi senza
     * usare l'app). Con un account ancora collegato non si può usare [signIn] (in modalità
     * account singolo lo rifiuta): si chiede un token interattivo per quell'account. Senza
     * account, è un login normale. Main thread; [account] letto prima su IO.
     */
    fun accedi(
        activity: Activity,
        app: ISingleAccountPublicClientApplication,
        account: IAccount?,
        onDone: (String?) -> Unit
    ) {
        if (account == null) { signIn(activity, app, onDone); return }
        app.acquireToken(
            AcquireTokenParameters.Builder()
                .startAuthorizationFromActivity(activity)
                .forAccount(account)
                .withScopes(SCOPES)
                .withCallback(object : AuthenticationCallback {
                    override fun onSuccess(result: IAuthenticationResult) = onDone(null)
                    override fun onError(e: MsalException) = onDone(e.message ?: e.errorCode)
                    override fun onCancel() = onDone("Accesso annullato")
                })
                .build()
        )
    }

    /** Scollega l'account (toglie anche i token dalla cache). Bloccante. */
    fun signOut(context: Context) {
        app(context).signOut()
    }

    /**
     * "Serve rifare il login": non è un guasto, e chi lo riceve lo deve dire così (notifica o
     * messaggio che rimanda a Impostazioni), senza perdere niente di ciò che aspetta l'invio.
     */
    class LoginRichiesto(msg: String) : Exception(msg)

    /** Token di accesso a Graph, in silenzio (cache o refresh token). Bloccante. */
    fun token(context: Context): String {
        val app = app(context)
        val acc = app.currentAccount.currentAccount
            ?: throw LoginRichiesto("OneDrive non collegato: collegalo da Impostazioni")
        return try {
            app.acquireTokenSilent(
                AcquireTokenSilentParameters.Builder()
                    .forAccount(acc)
                    .fromAuthority(acc.authority)
                    .withScopes(SCOPES)
                    .build()
            ).accessToken
        } catch (_: MsalUiRequiredException) {
            throw LoginRichiesto("Serve accedere di nuovo a OneDrive: apri l'app e tocca Ricollega")
        }
    }
}
