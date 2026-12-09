package com.example.luca_wallet

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.work.WorkManager
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.microsoft.identity.client.exception.MsalException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Schermata principale: i conti preferiti con il saldo, dalla copia locale del DB.
 *
 * A ogni avvio (e a ogni swipe) controlla che OneDrive risponda: login ancora valido, rete, DB
 * ancora nella cartella scelta. L'esito sta sempre nel sottotitolo, sotto il nome del DB; se il
 * login è scaduto lo si rifà da qui, senza passare da Impostazioni. Il DB si riscarica solo se è
 * cambiato ([DbOneDrive]), poi si allinea la coda ([CodaOneDrive]).
 */
class MainActivity : AppCompatActivity() {

    private val addTransactionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // Il movimento è nell'outbox del telefono (non nel DB), e l'invio l'ha già accodato
        // AddTransactionActivity: qui si ridisegna solo il saldo, che somma le pendenti.
        if (result.resultCode == RESULT_OK) {
            lifecycleScope.launch { loadAccounts() }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* l'utente ha risposto: continua normalmente in entrambi i casi */ }

    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var fab: ExtendedFloatingActionButton
    private lateinit var fabPending: ExtendedFloatingActionButton
    private lateinit var vuoto: View
    private lateinit var tvVuoto: TextView
    private lateinit var btnVuoto: MaterialButton
    private val accounts = mutableListOf<DbHelper.Account>()
    private lateinit var adapter: AccountAdapter

    /** Il controllo in corso: avvio, swipe e ritorno da Impostazioni non ne lanciano due insieme. */
    private var controllo: Job? = null
    private var ultimoControllo = 0L
    /** Tornando da Impostazioni si ricontrolla subito: lì si sceglie il DB o si cambia account. */
    private var daImpostazioni = false
    private var dialogAperto: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)

        swipeRefresh = findViewById(R.id.swipeRefresh)
        recyclerView = findViewById(R.id.recyclerView)
        fab          = findViewById(R.id.fabAdd)
        fabPending   = findViewById(R.id.fabPending)
        vuoto        = findViewById(R.id.vuoto)
        tvVuoto      = findViewById(R.id.tvVuoto)
        btnVuoto     = findViewById(R.id.btnVuoto)

        adapter = AccountAdapter(accounts) { account ->
            val intent = Intent(this, AddTransactionActivity::class.java)
            intent.putExtra("account_id", account.id)
            addTransactionLauncher.launch(intent)
        }
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        swipeRefresh.setOnRefreshListener {
            lifecycleScope.launch {
                controlla().join()
                swipeRefresh.isRefreshing = false
            }
        }

        fab.setOnClickListener {
            addTransactionLauncher.launch(
                Intent(this, AddTransactionActivity::class.java)
            )
        }

        fabPending.setOnClickListener {
            startActivity(Intent(this, PendingActivity::class.java))
        }

        NotifHelper.createChannel(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        SyncWorker.ensureScheduled(this)
        // Il vecchio sollecito all'app OneDrive non esiste più: toglie un eventuale lavoro
        // rimasto in coda da una versione precedente, che fallirebbe a ogni tentativo.
        WorkManager.getInstance(this).cancelUniqueWork("onedrive_upload_kick")
    }

    /**
     * "A ogni avvio" comprende anche Android che riporta in primo piano l'app rimasta in memoria:
     * per chi la usa è un avvio come un altro. Non il ritorno da una schermata dell'app stessa
     * (inserimento, Da importare), che arriva entro pochi minuti e non ha niente da verificare.
     */
    override fun onStart() {
        super.onStart()
        if (daImpostazioni || System.currentTimeMillis() - ultimoControllo > RICONTROLLO_MS) controlla()
    }

    // Chiudi la connessione (sola lettura) quando l'app va in background.
    override fun onStop() {
        super.onStop()
        DbHelper.closeDb()
        // Un giro di invio anche andando in background: riprova ciò che è rimasto nell'outbox
        // (rete assente prima, errore passeggero) senza aspettare il prossimo salvataggio.
        if (PendingQueue.isAvailable(this)) InvioCodaWorker.enqueue(this)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_refresh  -> { controlla(); true }
            R.id.menu_pending  -> { startActivity(Intent(this, PendingActivity::class.java)); true }
            R.id.menu_settings -> { apriImpostazioni(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun apriImpostazioni() {
        daImpostazioni = true
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    // ── Il controllo di OneDrive ─────────────────────────────────────────────────

    private fun controlla(): Job {
        controllo?.let { if (it.isActive) return it }
        daImpostazioni = false
        ultimoControllo = System.currentTimeMillis()
        return lifecycleScope.launch { verificaOneDrive() }.also { controllo = it }
    }

    /** Com'è andato il controllo: decide cosa dire sotto il nome del DB e cosa proporre. */
    private sealed class Stato {
        class Ok(val esito: DbOneDrive.Esito) : Stato()
        data object Offline : Stato()
        class Login(val msg: String) : Stato()
        class NonTrovato(val msg: String) : Stato()
        class Errore(val msg: String) : Stato()
    }

    private suspend fun verificaOneDrive() {
        // Al primo giro i saldi della copia locale compaiono subito, senza aspettare la rete.
        if (!DbHelper.isConfigured) mostraCopiaLocale()

        if (!DbOneDrive.configurato(this)) {
            sottotitolo("OneDrive da configurare")
            if (!DbHelper.isConfigured) mostraVuoto(
                "Per cominciare collega OneDrive e scegli il file del DB.\n" +
                "Nella stessa cartella il telefono scriverà i movimenti da importare.",
                "Apri Impostazioni"
            ) { apriImpostazioni() }
            return
        }

        sottotitolo("verifico OneDrive…")
        if (!DbHelper.isConfigured) mostraVuoto("Scarico il DB da OneDrive…", null, null)

        when (val stato = withContext(Dispatchers.IO) { verifica() }) {
            is Stato.Ok -> {
                if (stato.esito != DbOneDrive.Esito.INVARIATO || !DbHelper.isConfigured) {
                    DbHelper.getSavedPath(this)?.let { openDbAndLoad(it) }
                }
                if (stato.esito == DbOneDrive.Esito.AGGIORNATO) showToast("DB aggiornato da OneDrive")
                sottotitolo("OneDrive ✓")
                aggiornaCoda()
            }
            is Stato.Offline -> {
                val verificato = DbOneDrive.ultimaVerifica(this)
                sottotitolo(if (verificato > 0) "offline · dati del ${quando(verificato)}" else "offline")
                if (!DbHelper.isConfigured) mostraVuoto(
                    "Serve la rete per scaricare il DB la prima volta.", "Riprova"
                ) { controlla() }
            }
            is Stato.Login -> {
                sottotitolo("⚠ accesso a OneDrive scaduto")
                if (!DbHelper.isConfigured) mostraVuoto(stato.msg, "Ricollega") { ricollega() }
                chiediRicollega(stato.msg)
            }
            is Stato.NonTrovato -> {
                sottotitolo("⚠ DB non trovato su OneDrive")
                if (!DbHelper.isConfigured) mostraVuoto(stato.msg, "Apri Impostazioni") { apriImpostazioni() }
                mostraDialog(
                    MaterialAlertDialogBuilder(this)
                        .setTitle("DB non trovato")
                        .setMessage(stato.msg)
                        .setPositiveButton("Impostazioni") { _, _ -> apriImpostazioni() }
                        .setNegativeButton("Chiudi", null)
                )
            }
            is Stato.Errore -> {
                sottotitolo("⚠ errore OneDrive")
                if (!DbHelper.isConfigured) mostraVuoto(stato.msg, "Riprova") { controlla() }
                else showToast("OneDrive: ${stato.msg}")
            }
        }
    }

    /** Il controllo vero e proprio, bloccante: rete, token, DB nella cartella (e download se cambiato). */
    private fun verifica(): Stato {
        if (!inRete()) return Stato.Offline
        return try {
            Stato.Ok(DbOneDrive.aggiorna(this))
        } catch (e: OneDriveAuth.LoginRichiesto) {
            Stato.Login(e.message ?: "Serve accedere di nuovo a OneDrive")
        } catch (e: DbOneDrive.NonTrovato) {
            Stato.NonTrovato(e.message ?: "DB non trovato")
        } catch (e: Exception) {
            if (diRete(e)) Stato.Offline else Stato.Errore(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun inRete(): Boolean {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return true
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true   // non si sa: si prova, e un errore di rete verrà riconosciuto come tale
        }
    }

    /** "OneDrive non raggiungibile adesso" (rete, timeout, Graph in difficoltà), non "qualcosa è rotto". */
    private fun diRete(e: Throwable): Boolean {
        var c: Throwable? = e
        while (c != null) {
            if (c is IOException) return true
            if (c is Graph.Errore && (c.codice == 408 || c.codice == 429 || c.codice >= 500)) return true
            if (c is MsalException && c.errorCode in ERRORI_RETE_MSAL) return true
            c = c.cause
        }
        return false
    }

    /** Login scaduto: lo si rifà da qui, un tocco, invece di mandare in Impostazioni. */
    private fun chiediRicollega(msg: String) {
        mostraDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Accesso a OneDrive scaduto")
                .setMessage("$msg\n\nI movimenti che salvi restano sul telefono e partono appena ti ricolleghi.")
                .setPositiveButton("Ricollega") { _, _ -> ricollega() }
                .setNegativeButton("Più tardi", null)
        )
    }

    private fun ricollega() {
        lifecycleScope.launch {
            try {
                val app = withContext(Dispatchers.IO) { OneDriveAuth.app(this@MainActivity) }
                val account = withContext(Dispatchers.IO) { OneDriveAuth.account(this@MainActivity) }
                OneDriveAuth.accedi(this@MainActivity, app, account) { errore ->
                    runOnUiThread {
                        if (errore != null) {
                            showToast("Accesso non riuscito: $errore")
                        } else {
                            controlla()
                            InvioCodaWorker.enqueue(this@MainActivity)
                        }
                    }
                }
            } catch (e: Exception) {
                showToast("Accesso non riuscito: ${e.message}")
            }
        }
    }

    /** Un dialog alla volta: due controlli di fila non ne impilano due uguali. */
    private fun mostraDialog(builder: MaterialAlertDialogBuilder) {
        if (dialogAperto?.isShowing == true || isFinishing) return
        dialogAperto = builder.show()
    }

    /**
     * Un giro di invio subito, dopo aver mostrato i saldi: allinea la copia locale della coda con
     * OneDrive (movimenti importati dal desktop, annullamenti) e rimanda ciò che aspetta. Lo swipe
     * aspetta anche questo, quindi la rotellina resta finché la coda non è allineata.
     */
    private suspend fun aggiornaCoda() {
        if (!PendingQueue.isAvailable(this)) return
        val errore = withContext(Dispatchers.IO) {
            try { CodaOneDrive.sincronizza(this@MainActivity); null }
            catch (e: Exception) { e }
        }
        if (errore == null) { loadAccounts(); return }
        // Rete o Graph giù: ci riproverà il worker, quando c'è rete.
        InvioCodaWorker.enqueue(this)
        if (errore is OneDriveAuth.LoginRichiesto) showToast(errore.message ?: "Serve accedere di nuovo a OneDrive")
    }

    // ── Cosa si vede ─────────────────────────────────────────────────────────────

    /** I saldi della copia locale, se c'è. */
    private suspend fun mostraCopiaLocale() {
        val path = DbHelper.getSavedPath(this) ?: return
        if (File(path).exists()) openDbAndLoad(path)
    }

    /** Sottotitolo della toolbar: nome del DB e, dopo, lo stato di OneDrive. */
    private fun sottotitolo(stato: String?) {
        val nome = DbOneDrive.nome(this) ?: DbHelper.currentFilename
        supportActionBar?.subtitle = listOfNotNull(nome, stato).joinToString(" · ")
    }

    /** Pannello al centro quando non c'è niente da mostrare: cosa manca e il pulsante per rimediare. */
    private fun mostraVuoto(testo: String, pulsante: String?, azione: (() -> Unit)?) {
        tvVuoto.text = testo
        btnVuoto.visibility = if (pulsante != null) View.VISIBLE else View.GONE
        btnVuoto.text = pulsante ?: ""
        btnVuoto.setOnClickListener { azione?.invoke() }
        vuoto.visibility = View.VISIBLE
    }

    private fun quando(ms: Long): String =
        DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    private suspend fun openDbAndLoad(path: String) {
        val err = withContext(Dispatchers.IO) { DbHelper.openDb(path) }
        if (err != null) showToast(err) else loadAccounts()
    }

    private suspend fun loadAccounts() {
        // Una lettura può cadere mentre il worker sostituisce la copia locale: si tengono i saldi
        // di prima, e il prossimo giro li ridisegna.
        val list = withContext(Dispatchers.IO) {
            try { DbHelper.getFavoriteAccounts(this@MainActivity) } catch (_: Exception) { null }
        } ?: return
        accounts.clear()
        accounts.addAll(list)
        adapter.notifyDataSetChanged()
        // Rilancia l'animazione di ingresso a cascata ad ogni ricarica (di default parte
        // solo al primo attach): fa "ricadere" le card ad ogni refresh/swipe.
        recyclerView.scheduleLayoutAnimation()
        if (DbHelper.isConfigured) vuoto.visibility = View.GONE
        fab.visibility = if (DbHelper.isConfigured) View.VISIBLE else View.GONE
        AccountsWidget.updateAll(this)
        updatePendingButton()
    }

    /**
     * Bottone "Da importare": sempre visibile (se il DB è configurato). Colorato e cliccabile con
     * il conteggio quando ci sono pendenti; grigio e disabilitato quando non c'è nulla da importare.
     * Colore ambra per distinguerlo dal FAB primario "Movimento".
     */
    private suspend fun updatePendingButton() {
        if (!DbHelper.isConfigured) {
            fabPending.visibility = View.GONE
            return
        }
        val count = withContext(Dispatchers.IO) { PendingQueue.readPending(this@MainActivity).size }
        fabPending.visibility = View.VISIBLE
        if (count > 0) {
            fabPending.text = "Da importare ($count)"
            fabPending.isEnabled = true
            fabPending.backgroundTintList = colorStateList(R.color.amber)     // ambra
            val fg = colorStateList(R.color.surface2)                          // testo scuro
            fabPending.setTextColor(fg)
            fabPending.iconTint = fg
        } else {
            fabPending.text = "Da importare"
            fabPending.isEnabled = false
            fabPending.backgroundTintList = colorStateList(R.color.stroke)    // grigio
            val fg = colorStateList(R.color.text_dim)                          // grigio chiaro
            fabPending.setTextColor(fg)
            fabPending.iconTint = fg
        }
    }

    private fun showToast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** ColorStateList da una risorsa colore (helper per i tint dei FAB). */
    private fun colorStateList(colorRes: Int): ColorStateList =
        ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))

    private companion object {
        /** Riportata in primo piano dopo almeno tanto, l'app ricontrolla OneDrive. */
        const val RICONTROLLO_MS = 2 * 60 * 1000L

        /** Codici MSAL che vogliono dire "niente rete", non "login da rifare". */
        val ERRORI_RETE_MSAL = setOf("device_network_not_available", "io_error", "no_network_connection_power_optimization")
    }
}
