package com.example.luca_wallet

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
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
import org.json.JSONObject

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
        btnOdCartella = findViewById(R.id.btnOdCartella)
        btnOdProva   = findViewById(R.id.btnOdProva)
        btnOdCollega.setOnClickListener { collegaOScollega() }
        btnOdCartella.setOnClickListener { trovaCartella() }
        btnOdProva.setOnClickListener { provaLettura() }
        aggiornaOneDrive()
    }

    // ── OneDrive (coda via Graph, docs/DISEGNO_CODA_GRAPH.md) ──────────────────────

    private lateinit var tvOdAccount: TextView
    private lateinit var tvOdCartella: TextView
    private lateinit var tvOdEsito: TextView
    private lateinit var btnOdCollega: MaterialButton
    private lateinit var btnOdCartella: MaterialButton
    private lateinit var btnOdProva: MaterialButton

    private fun esito(msg: String) { tvOdEsito.text = msg }

    /** Ridisegna la sezione: account, cartella, quali pulsanti hanno senso adesso. */
    private fun aggiornaOneDrive() {
        lifecycleScope.launch {
            val utente = withContext(Dispatchers.IO) {
                try { OneDriveAuth.account(this@SettingsActivity)?.username }
                catch (e: Exception) { esitoDaIo("MSAL non si avvia: ${e.message}"); null }
            }
            val collegato = utente != null
            val cartella = CodaOneDrive.cartella(this@SettingsActivity)
            tvOdAccount.text = if (collegato) "Collegato come $utente" else "Non collegato"
            tvOdCartella.text = cartella?.let { "Cartella: ${it.percorso}" } ?: "Cartella del DB non ancora trovata"
            btnOdCollega.text = if (collegato) "Scollega" else "Collega OneDrive"
            btnOdCartella.isEnabled = collegato
            btnOdProva.isEnabled = collegato && cartella != null
        }
    }

    private fun esitoDaIo(msg: String) = runOnUiThread { esito(msg) }

    /** Login nel browser se non collegato, altrimenti scollega (e dimentica la cartella). */
    private fun collegaOScollega() {
        lifecycleScope.launch {
            try {
                val app = withContext(Dispatchers.IO) { OneDriveAuth.app(this@SettingsActivity) }
                val account = withContext(Dispatchers.IO) { OneDriveAuth.account(this@SettingsActivity) }
                if (account != null) {
                    withContext(Dispatchers.IO) { OneDriveAuth.signOut(this@SettingsActivity) }
                    CodaOneDrive.salvaCartella(this@SettingsActivity, null)
                    esito("Scollegato")
                    aggiornaOneDrive()
                } else {
                    OneDriveAuth.signIn(this@SettingsActivity, app) { errore ->
                        runOnUiThread {
                            esito(errore?.let { "Accesso non riuscito: $it" } ?: "Collegato")
                            aggiornaOneDrive()
                            // Appena collegati, la cartella si cerca da sola: è il passo successivo
                            // obbligato, e chiederlo con un altro tocco non aggiunge niente.
                            if (errore == null && CodaOneDrive.cartella(this@SettingsActivity) == null) trovaCartella()
                        }
                    }
                }
            } catch (e: Exception) {
                esito("Errore: ${e.message}")
            }
        }
    }

    /** Cerca su OneDrive il file del DB aperto: la coda va nella sua cartella. */
    private fun trovaCartella() {
        val nome = CodaOneDrive.nomeDb(this)
        if (nome == null) { esito("Apri prima il DB dalla schermata principale"); return }
        esito("Cerco \"$nome\" su OneDrive…")
        lifecycleScope.launch {
            try {
                val trovate = withContext(Dispatchers.IO) { CodaOneDrive.cercaCartelle(this@SettingsActivity, nome) }
                when (trovate.size) {
                    0 -> esito("Nessun file \"$nome\" trovato su OneDrive. Se l'hai appena creato, riprova fra qualche minuto: la ricerca di OneDrive arriva in ritardo.")
                    1 -> sceglieCartella(trovate[0])
                    else -> MaterialAlertDialogBuilder(this@SettingsActivity)
                        .setTitle("In quale cartella sta il DB?")
                        .setItems(trovate.map { it.percorso }.toTypedArray()) { _, i -> sceglieCartella(trovate[i]) }
                        .show()
                }
            } catch (e: Exception) {
                esito("Ricerca non riuscita: ${e.message}")
            }
        }
    }

    private fun sceglieCartella(c: Graph.Cartella) {
        CodaOneDrive.salvaCartella(this, c)
        esito("Cartella trovata: ${c.percorso}")
        aggiornaOneDrive()
        // Primo giro subito: allinea la copia locale e recupera le righe della vecchia coda.
        InvioCodaWorker.enqueue(this)
    }

    /** FASE 1: legge pending.jsonl via Graph e dice cosa c'è, senza scrivere niente. */
    private fun provaLettura() {
        esito("Leggo pending.jsonl da OneDrive…")
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val f = CodaOneDrive.leggi(this@SettingsActivity)
                    if (f == null) {
                        "pending.jsonl non c'è in quella cartella: lo creerà il telefono al primo invio."
                    } else {
                        val righe = f.testo.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                        val daImportare = righe.count { r ->
                            try { !JSONObject(r).optBoolean("applied", false) } catch (_: Exception) { false }
                        }
                        "Letto pending.jsonl: ${righe.size} righe, $daImportare da importare · " +
                        "${f.dimensione} byte · modificato ${f.modificato}"
                    }
                } catch (e: Exception) {
                    "Lettura non riuscita: ${e.message}"
                }
            }
            esito(msg)
        }
    }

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
