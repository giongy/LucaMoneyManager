package com.example.luca_wallet

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Elenco delle transazioni ancora in coda (pending.jsonl) non ancora importate dal desktop.
 *
 * Da qui si può ANNULLARE una pendente inserita per sbaglio (✕ sulla riga): la transazione non
 * verrà mai importata dal desktop e sparisce subito dal saldo mostrato. Non si aggiunge nulla —
 * l'inserimento resta in AddTransactionActivity — e non si modifica: per correggere un importo si
 * annulla e si reinserisce.
 *
 * "Invia ora" fa subito un giro di invio a OneDrive (CodaOneDrive.sincronizza), invece di
 * aspettare il worker; in testa alla pagina c'è l'esito dell'ultimo giro.
 */
class PendingActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnInvia: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pending)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        recycler = findViewById(R.id.recyclerPending)
        tvEmpty  = findViewById(R.id.tvEmpty)
        tvHint   = findViewById(R.id.tvHint)
        btnInvia = findViewById(R.id.btnForceUpload)
        recycler.layoutManager = LinearLayoutManager(this)
        btnInvia.isEnabled = PendingQueue.isAvailable(this)
        btnInvia.setOnClickListener { inviaOra() }

        load()
    }

    /** Un giro di invio adesso, con l'esito in un toast; poi ricarica l'elenco. */
    private fun inviaOra() {
        btnInvia.isEnabled = false
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try { "OneDrive: " + CodaOneDrive.sincronizza(this@PendingActivity).descrizione() }
                catch (e: Exception) { "Invio non riuscito: ${e.message}" }
            }
            Toast.makeText(this@PendingActivity, msg, Toast.LENGTH_LONG).show()
            btnInvia.isEnabled = true
            load()
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun load() {
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                DbHelper.apriSeServe(this@PendingActivity)
                val pending = PendingQueue.readPending(this@PendingActivity)
                // Risolvi i nomi di conti e categorie (in coda ci sono solo gli ID).
                val accountNames = DbHelper.getAllAccounts().associate { it.id to it.name }
                val categoryNames = DbHelper.getAllCategoryNames()
                pending.map { e ->
                    PendingAdapter.Row(
                        type        = e.type,
                        amount      = e.amount,
                        date        = e.date.toString(),
                        description = e.description.ifBlank {
                            when (e.type) {
                                "transfer" -> "Trasferimento"
                                else       -> categoryNames[e.categoryId] ?: "—"
                            }
                        },
                        accountName = accountNames[e.accountId] ?: "?",
                        id          = e.id,
                        inAttesa    = e.inAttesa
                    )
                }
            }
            val esito = CodaOneDrive.ultimoEsito(this@PendingActivity)
            tvHint.text = "Movimenti inseriti dal telefono, non ancora importati dal desktop." +
                (esito?.let { "\nUltimo invio a OneDrive: $it" } ?: "")
            if (rows.isEmpty()) {
                tvEmpty.visibility = View.VISIBLE
                recycler.visibility = View.GONE
            } else {
                tvEmpty.visibility = View.GONE
                recycler.visibility = View.VISIBLE
                recycler.adapter = PendingAdapter(rows) { row -> confirmCancel(row) }
            }
        }
    }

    /**
     * Chiede conferma prima di annullare: è un'azione che tocca la coda su OneDrive e non ha
     * un "annulla l'annullamento", quindi meglio un passaggio in più che una ✕ premuta per sbaglio.
     */
    private fun confirmCancel(row: PendingAdapter.Row) {
        val segno = if (row.type == "income") "+" else if (row.type == "expense") "-" else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("Annullare la transazione?")
            .setMessage("${row.description}\n$segno${"%.2f".format(row.amount)} · ${row.date} · ${row.accountName}" +
                        "\n\nNon verrà importata sul desktop e sparirà dal saldo mostrato.")
            .setNegativeButton("No", null)
            .setPositiveButton("Annulla transazione") { _, _ -> doCancel(row) }
            .show()
    }

    /**
     * Annulla sul telefono (outbox, scrittura locale) e accoda l'invio: su OneDrive la riga
     * verrà marcata annullata al prossimo giro. Dal saldo sparisce subito.
     */
    private fun doCancel(row: PendingAdapter.Row) {
        lifecycleScope.launch {
            val esito = withContext(Dispatchers.IO) {
                try {
                    if (PendingQueue.cancel(this@PendingActivity, row.id)) "ok" else "assente"
                } catch (e: Exception) {
                    e.message ?: "errore sconosciuto"
                }
            }
            if (esito == "ok") InvioCodaWorker.enqueue(this@PendingActivity)
            val msg = when (esito) {
                "ok"      -> "Transazione annullata"
                // Se non è più fra le non-applicate, il desktop l'ha importata nel frattempo:
                // va eliminata da lì, non dalla coda.
                "assente" -> "Non annullabile: risulta già importata sul desktop"
                else      -> "Annullamento fallito: $esito"
            }
            Toast.makeText(this@PendingActivity, msg, Toast.LENGTH_LONG).show()
            load()   // ricarica: la riga annullata sparisce dall'elenco
        }
    }
}
