package com.example.luca_wallet

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private val intervalOptions = listOf(1, 2, 4, 6, 12, 24)
    private val intervalLabels  = listOf("1 ora", "2 ore", "4 ore", "6 ore", "12 ore", "24 ore")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val switchSync      = findViewById<SwitchMaterial>(R.id.switchSync)
        val rowInterval     = findViewById<View>(R.id.rowInterval)
        val spinnerInterval = findViewById<Spinner>(R.id.spinnerInterval)

        val prefs        = getSharedPreferences("luca_wallet", MODE_PRIVATE)
        val syncEnabled  = prefs.getBoolean("sync_enabled", false)
        val syncInterval = prefs.getInt("sync_interval_hours", 6)

        spinnerInterval.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, intervalLabels
        )
        spinnerInterval.setSelection(intervalOptions.indexOf(syncInterval).coerceAtLeast(0))
        switchSync.isChecked = syncEnabled
        rowInterval.visibility = if (syncEnabled) View.VISIBLE else View.GONE

        switchSync.setOnCheckedChangeListener { _, checked ->
            rowInterval.visibility = if (checked) View.VISIBLE else View.GONE
            applySettings(checked, intervalOptions[spinnerInterval.selectedItemPosition])
        }

        spinnerInterval.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, pos: Int, id: Long) {
                if (switchSync.isChecked) applySettings(true, intervalOptions[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }

        tvOdAccount  = findViewById(R.id.tvOdAccount)
        tvOdCartella = findViewById(R.id.tvOdCartella)
        tvOdEsito    = findViewById(R.id.tvOdEsito)
        btnOdCollega = findViewById(R.id.btnOdCollega)
        btnOdDb      = findViewById(R.id.btnOdCartella)
        btnOdCollega.setOnClickListener { collegaOScollega() }
        btnOdDb.setOnClickListener { scegliDb() }
        aggiornaOneDrive()
    }

    // ── OneDrive: account, e la cartella del DB e della coda ──────────────────────
    //
    // Un posto solo. Si collega l'account, poi si sceglie il DB navigando le cartelle di OneDrive
    // dentro l'app (il selettore di file di Android non le mostra): la cartella del DB è anche
    // quella in cui il telefono scrive pending.jsonl, perché è lì che il desktop la cerca.

    private lateinit var tvOdAccount: TextView
    private lateinit var tvOdCartella: TextView
    private lateinit var tvOdEsito: TextView
    private lateinit var btnOdCollega: MaterialButton
    private lateinit var btnOdDb: MaterialButton

    private fun esito(msg: String) { tvOdEsito.text = msg }

    /** Ridisegna la sezione: account, DB scelto, quali pulsanti hanno senso adesso. */
    private fun aggiornaOneDrive() {
        lifecycleScope.launch {
            val utente = withContext(Dispatchers.IO) {
                try { OneDriveAuth.account(this@SettingsActivity)?.username }
                catch (e: Exception) { esitoDaIo("MSAL non si avvia: ${e.message}"); null }
            }
            val collegato = utente != null
            val cartella = CodaOneDrive.cartella(this@SettingsActivity)
            val nome = DbOneDrive.nome(this@SettingsActivity)
            tvOdAccount.text = if (collegato) "Collegato come $utente" else "Non collegato"
            tvOdCartella.text = if (cartella != null && nome != null) {
                "DB: ${unisci(cartella.percorso, nome)}\nLa coda pending.jsonl sta nella stessa cartella."
            } else {
                "Nessun DB scelto"
            }
            btnOdCollega.text = if (collegato) "Scollega" else "Collega OneDrive"
            btnOdDb.isEnabled = collegato
        }
    }

    private fun esitoDaIo(msg: String) = runOnUiThread { esito(msg) }

    /** Login nel browser se non collegato, altrimenti scollega (e dimentica la scelta del DB). */
    private fun collegaOScollega() {
        lifecycleScope.launch {
            try {
                val app = withContext(Dispatchers.IO) { OneDriveAuth.app(this@SettingsActivity) }
                val account = withContext(Dispatchers.IO) { OneDriveAuth.account(this@SettingsActivity) }
                if (account != null) {
                    withContext(Dispatchers.IO) { OneDriveAuth.signOut(this@SettingsActivity) }
                    DbOneDrive.dimentica(this@SettingsActivity)
                    esito("Scollegato")
                    aggiornaOneDrive()
                } else {
                    OneDriveAuth.signIn(this@SettingsActivity, app) { errore ->
                        runOnUiThread {
                            esito(errore?.let { "Accesso non riuscito: $it" } ?: "Collegato")
                            aggiornaOneDrive()
                            // Appena collegati si apre il navigatore: scegliere il DB è il passo
                            // successivo obbligato, e chiederlo con un altro tocco non aggiunge niente.
                            if (errore == null && !DbOneDrive.configurato(this@SettingsActivity)) scegliDb()
                        }
                    }
                }
            } catch (e: Exception) {
                esito("Errore: ${e.message}")
            }
        }
    }

    /**
     * Navigatore delle cartelle di OneDrive. Si entra nelle cartelle e si tocca il file `.db`:
     * quella cartella diventa la cartella del DB e della coda. Si mostrano solo cartelle e file
     * `.db`, così l'elenco resta corto e non si può scegliere un file sbagliato.
     */
    private fun scegliDb() {
        val righe = mutableListOf<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, righe)
        val lista = ListView(this).apply { this.adapter = adapter }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("OneDrive")
            .setView(lista)
            .setNegativeButton("Annulla", null)
            .show()

        val pila = mutableListOf<Graph.Voce>()      // dalla radice alla cartella aperta
        var azioni = listOf<(() -> Unit)?>()         // per riga: cosa fa il tocco (null = niente)
        var inCarico = false

        fun percorso(p: List<Graph.Voce>): String = "/" + p.drop(1).joinToString("/") { it.nome }

        // Carica il contenuto dell'ultima cartella di `nuova` (vuota = radice) e, se riesce,
        // la rende la cartella aperta. Se non riesce resta dov'era.
        fun apri(nuova: List<Graph.Voce>) {
            if (inCarico) return
            inCarico = true
            dialog.setTitle("Carico…")
            lifecycleScope.launch {
                try {
                    val (percorsoPila, figli) = withContext(Dispatchers.IO) {
                        val token = OneDriveAuth.token(this@SettingsActivity)
                        val p = nuova.ifEmpty { listOf(Graph.radice(token)) }
                        p to Graph.figli(token, p.last())
                    }
                    pila.clear(); pila += percorsoPila
                    val cartelle = figli.filter { it.cartella }
                    val db = figli.filter { !it.cartella && it.nome.endsWith(".db", ignoreCase = true) }
                    val nuoveAzioni = mutableListOf<(() -> Unit)?>()
                    righe.clear()
                    if (pila.size > 1) {
                        righe.add("⬆   ..")
                        nuoveAzioni.add { apri(pila.dropLast(1)) }
                    }
                    for (c in cartelle) {
                        righe.add("📁   ${c.nome}")
                        nuoveAzioni.add { apri(pila + c) }
                    }
                    for (f in db) {
                        righe.add("🗄   ${f.nome}")
                        nuoveAzioni.add {
                            val qui = pila.last()
                            dialog.dismiss()
                            sceglie(Graph.Cartella(qui.driveId, qui.id, percorso(pila)), f.nome)
                        }
                    }
                    if (cartelle.isEmpty() && db.isEmpty()) {
                        righe.add("(nessuna cartella e nessun file .db qui)")
                        nuoveAzioni.add(null)
                    }
                    azioni = nuoveAzioni
                    adapter.notifyDataSetChanged()
                    lista.setSelection(0)
                    dialog.setTitle(percorso(pila))
                } catch (e: Exception) {
                    dialog.setTitle(if (pila.isEmpty()) "OneDrive" else percorso(pila))
                    esito("Non riesco a leggere OneDrive: ${e.message}")
                    if (pila.isEmpty()) dialog.dismiss()
                } finally {
                    inCarico = false
                }
            }
        }

        lista.setOnItemClickListener { _, _, pos, _ -> azioni.getOrNull(pos)?.invoke() }
        apri(emptyList())
    }

    private fun sceglie(cartella: Graph.Cartella, nomeDb: String) {
        DbOneDrive.salvaScelta(this, cartella, nomeDb)
        esito("Scelto: ${unisci(cartella.percorso, nomeDb)}. Il DB si scarica tornando alla schermata principale.")
        aggiornaOneDrive()
        // Primo giro della coda subito: allinea la copia locale e manda ciò che aspettava.
        InvioCodaWorker.enqueue(this)
    }

    private fun unisci(percorso: String, nome: String) = (if (percorso.endsWith("/")) percorso else "$percorso/") + nome

    private fun applySettings(enabled: Boolean, intervalHours: Int) {
        getSharedPreferences("luca_wallet", MODE_PRIVATE).edit()
            .putBoolean("sync_enabled", enabled)
            .putInt("sync_interval_hours", intervalHours)
            .apply()
        if (enabled) SyncWorker.schedule(this, intervalHours)
        else SyncWorker.cancel(this)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
