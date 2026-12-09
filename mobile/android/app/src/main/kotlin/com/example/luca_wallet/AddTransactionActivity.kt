package com.example.luca_wallet

import android.app.Activity
import android.app.DatePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Inserimento di un movimento. L'importo si scrive col tastierino dell'app, sempre a schermo; le
 * categorie preferite (marcate 📱 nella pagina Categorie del desktop) sono chip a un tocco; conto
 * e data sono pulsanti, già impostati sul caso comune (il conto toccato, oggi). Il gesto tipico —
 * cifre, una categoria, Salva — non apre mai la tastiera di sistema, che compare solo per la nota.
 *
 * Il movimento non va nel DB (sul telefono è in sola lettura) ma nell'outbox di [PendingQueue],
 * da cui [InvioCodaWorker] lo manda nella coda su OneDrive.
 */
class AddTransactionActivity : AppCompatActivity() {

    private var txType = "expense"
    private var date: LocalDate = LocalDate.now()
    private var accounts = listOf<DbHelper.Account>()
    private var conto: DbHelper.Account? = null
    private var contoArrivo: DbHelper.Account? = null
    private var categoria: DbHelper.Category? = null

    /** Le cifre come le ha battute l'utente, con la virgola ("34,5"). Vuoto = nessun importo. */
    private var cifre = ""
    private var nota = ""

    /** Il chip di una categoria scelta da "Altre…": uno solo, sostituito alla scelta successiva. */
    private var chipExtra: Chip? = null

    private lateinit var toggleType: MaterialButtonToggleGroup
    private lateinit var tvAmount: TextView
    private lateinit var tvNote: TextView
    private lateinit var chipsCategorie: ChipGroup
    private lateinit var btnToAccount: MaterialButton
    private lateinit var btnAccount: MaterialButton
    private lateinit var btnDate: MaterialButton
    private lateinit var btnSave: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_transaction)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Nuovo movimento"

        toggleType     = findViewById(R.id.toggleType)
        tvAmount       = findViewById(R.id.tvAmount)
        tvNote         = findViewById(R.id.tvNote)
        chipsCategorie = findViewById(R.id.chipsCategorie)
        btnToAccount   = findViewById(R.id.btnToAccount)
        btnAccount     = findViewById(R.id.btnAccount)
        btnDate        = findViewById(R.id.btnDate)
        btnSave        = findViewById(R.id.btnSave)

        coloraTipi()
        toggleType.check(R.id.btnExpense)
        toggleType.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            txType = when (checkedId) {
                R.id.btnExpense  -> "expense"
                R.id.btnIncome   -> "income"
                R.id.btnTransfer -> "transfer"
                else -> return@addOnButtonCheckedListener
            }
            contoArrivo = null
            aggiornaTipo()
            lifecycleScope.launch { caricaCategorie() }
        }

        tastierino()
        tvNote.setOnClickListener { chiediNota() }
        btnAccount.setOnClickListener { scegliConto(arrivo = false) }
        btnToAccount.setOnClickListener { scegliConto(arrivo = true) }
        btnDate.setOnClickListener { scegliData() }
        btnSave.setOnClickListener { lifecycleScope.launch { save() } }

        aggiornaTipo()
        mostraData()
        lifecycleScope.launch { loadAll() }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private suspend fun loadAll() {
        // Dal widget questa schermata può essere la prima di un processo nuovo: la copia locale
        // del DB non è ancora aperta da nessuno.
        accounts = withContext(Dispatchers.IO) {
            DbHelper.apriSeServe(this@AddTransactionActivity)
            DbHelper.getAllAccounts()
        }
        val preselezionato = intent.getIntExtra("account_id", -1)
        conto = accounts.firstOrNull { it.id == preselezionato }
            ?: accounts.firstOrNull { it.isFavorite }
            ?: accounts.firstOrNull()
        mostraConti()
        mostraImporto()
        caricaCategorie()
    }

    // ── Tipo ─────────────────────────────────────────────────────────────────────

    /** Ogni pulsante del tipo, quando è scelto, prende il colore del suo tipo: rosso, verde, blu. */
    private fun coloraTipi() {
        val spento = ContextCompat.getColor(this, R.color.text_dim)
        val stati = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val tipi = listOf(
            R.id.btnExpense  to R.color.negative,
            R.id.btnIncome   to R.color.positive,
            R.id.btnTransfer to R.color.accent
        )
        for ((id, coloreRes) in tipi) {
            val b = findViewById<MaterialButton>(id)
            val c = ContextCompat.getColor(this, coloreRes)
            b.backgroundTintList = ColorStateList(stati, intArrayOf(trasparente(c, 0x33), Color.TRANSPARENT))
            b.setTextColor(ColorStateList(stati, intArrayOf(c, spento)))
        }
    }

    private fun trasparente(colore: Int, alpha: Int): Int = (colore and 0x00FFFFFF) or (alpha shl 24)

    private fun coloreTipo(): Int = when (txType) {
        "income"   -> R.color.positive
        "transfer" -> R.color.accent
        else       -> R.color.negative
    }

    /** Il giroconto non ha categoria: al suo posto il conto di arrivo. */
    private fun aggiornaTipo() {
        val giroconto = txType == "transfer"
        chipsCategorie.visibility = if (giroconto) View.GONE else View.VISIBLE
        btnToAccount.visibility = if (giroconto) View.VISIBLE else View.GONE
        mostraConti()
        mostraImporto()
    }

    // ── Importo e tastierino ─────────────────────────────────────────────────────

    private fun tastierino() {
        val tasti = mapOf(
            R.id.k0 to "0", R.id.k1 to "1", R.id.k2 to "2", R.id.k3 to "3", R.id.k4 to "4",
            R.id.k5 to "5", R.id.k6 to "6", R.id.k7 to "7", R.id.k8 to "8", R.id.k9 to "9",
            R.id.kVirgola to ",", R.id.kCanc to "⌫"
        )
        for ((id, tasto) in tasti) {
            findViewById<View>(id).setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                premi(tasto)
            }
        }
        // ⌫ tenuto premuto: si ricomincia da zero.
        findViewById<View>(R.id.kCanc).setOnLongClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            cifre = ""
            mostraImporto()
            true
        }
    }

    private fun premi(tasto: String) {
        val virgola = cifre.contains(',')
        cifre = when (tasto) {
            "⌫" -> cifre.dropLast(1)
            "," -> when {
                virgola          -> cifre
                cifre.isEmpty()  -> "0,"
                else             -> "$cifre,"
            }
            else -> when {
                virgola && cifre.substringAfter(',').length >= 2 -> cifre   // due decimali bastano
                !virgola && cifre.length >= 9                    -> cifre   // e nove cifre intere
                cifre == "0"                                     -> tasto   // niente zeri in testa
                else                                             -> cifre + tasto
            }
        }
        mostraImporto()
    }

    /** "1234,5" → "1.234,5 €", nel colore del tipo; grigio finché non c'è niente. */
    private fun mostraImporto() {
        val intera = cifre.substringBefore(',').ifEmpty { "0" }
        val migliaia = intera.reversed().chunked(3).joinToString(".").reversed()
        val testo = if (cifre.contains(',')) "$migliaia,${cifre.substringAfter(',')}" else migliaia
        tvAmount.text = "$testo ${Money.symbolFor(conto?.currency ?: "EUR")}"
        val colore = if (cifre.isEmpty()) R.color.text_dim else coloreTipo()
        tvAmount.setTextColor(ContextCompat.getColor(this, colore))
    }

    // ── Nota ─────────────────────────────────────────────────────────────────────

    /** La nota in un dialog: è l'unico campo che chiede la tastiera, e lì non copre niente. */
    private fun chiediNota() {
        val margine = (20 * resources.displayMetrics.density).toInt()
        val til = TextInputLayout(this).apply {
            hint = "Nota (facoltativa)"
            setPadding(margine, margine / 2, margine, 0)
        }
        val et = TextInputEditText(til.context).apply {
            setText(nota)
            setSelection(nota.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        til.addView(et)
        val builder = MaterialAlertDialogBuilder(this)
            .setView(til)
            .setPositiveButton("OK") { _, _ -> impostaNota(et.text?.toString()) }
            .setNegativeButton("Annulla", null)
        if (nota.isNotEmpty()) builder.setNeutralButton("Togli") { _, _ -> impostaNota("") }
        val dialog = builder.create()
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                impostaNota(et.text?.toString())
                dialog.dismiss()
                true
            } else false
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        et.requestFocus()
    }

    private fun impostaNota(testo: String?) {
        nota = testo?.trim().orEmpty()
        tvNote.text = if (nota.isEmpty()) "✎ aggiungi una nota" else "✎ $nota"
        tvNote.setTextColor(ContextCompat.getColor(this, if (nota.isEmpty()) R.color.text_dim else R.color.text))
    }

    // ── Categorie ────────────────────────────────────────────────────────────────

    private suspend fun caricaCategorie() {
        val tipo = txType
        if (tipo == "transfer") { categoria = null; return }
        val (preferite, tutte) = withContext(Dispatchers.IO) {
            DbHelper.getSubCategories(tipo) to DbHelper.getAllSubCategories(tipo)
        }
        if (tipo != txType) return   // il tipo è cambiato durante la lettura: ci pensa l'altro giro
        chipsCategorie.removeAllViews()
        chipExtra = null
        categoria = null
        val etichette = etichette(preferite)
        preferite.forEachIndexed { i, c -> chipsCategorie.addView(chipCategoria(c, etichette[i])) }
        if (tutte.size > preferite.size) {
            val altre = layoutInflater.inflate(R.layout.chip_scelta, chipsCategorie, false) as Chip
            altre.text = "Altre…"
            altre.isCheckable = false
            altre.setOnClickListener { scegliAltra(tutte) }
            chipsCategorie.addView(altre)
        }
    }

    /**
     * Sul chip basta il nome della sottocategoria; se due preferite si chiamano uguale (una
     * "Varie" sotto due macro diverse) si aggiunge la macro, o non si saprebbe quale delle due.
     */
    private fun etichette(cats: List<DbHelper.Category>): List<String> {
        val nomi = cats.map { it.displayName.substringAfter(":").trim() }
        val doppi = nomi.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        return cats.mapIndexed { i, c ->
            if (nomi[i] in doppi) "${nomi[i]} · ${c.displayName.substringBefore(":").trim()}" else nomi[i]
        }
    }

    private fun chipCategoria(c: DbHelper.Category, etichetta: String): Chip {
        val chip = layoutInflater.inflate(R.layout.chip_scelta, chipsCategorie, false) as Chip
        chip.id = View.generateViewId()
        chip.text = etichetta
        chip.tag = c.id
        chip.setOnCheckedChangeListener { _, scelto -> if (scelto) categoria = c }
        return chip
    }

    /** Una categoria non preferita, dall'elenco completo: compare come chip prima di "Altre…". */
    private fun scegliAltra(tutte: List<DbHelper.Category>) {
        CategoryBottomSheet(tutte) { idx, _ ->
            val c = tutte[idx]
            val esistente = (0 until chipsCategorie.childCount)
                .map { chipsCategorie.getChildAt(it) }
                .firstOrNull { it.tag == c.id }
            if (esistente != null) {
                chipsCategorie.check(esistente.id)
            } else {
                chipExtra?.let { chipsCategorie.removeView(it) }
                val chip = chipCategoria(c, c.displayName.substringAfter(":").trim())
                chipsCategorie.addView(chip, chipsCategorie.childCount - 1)
                chipExtra = chip
                chipsCategorie.check(chip.id)
            }
        }.show(supportFragmentManager, "cat_picker")
    }

    // ── Conti e data ─────────────────────────────────────────────────────────────

    private fun mostraConti() {
        val giroconto = txType == "transfer"
        btnAccount.text = (if (giroconto) "Da: " else "") +
            (conto?.let { "${it.icon} ${it.name}" } ?: "Scegli il conto") + "  ▾"
        btnToAccount.text = "A: " + (contoArrivo?.let { "${it.icon} ${it.name}" } ?: "scegli il conto") + "  ▾"
    }

    private fun scegliConto(arrivo: Boolean) {
        val scelte = if (arrivo) accounts.filter { it.id != conto?.id } else accounts
        if (scelte.isEmpty()) return
        val titolo = when {
            arrivo               -> "Verso il conto"
            txType == "transfer" -> "Dal conto"
            else                 -> "Conto"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titolo)
            .setItems(scelte.map { "${it.icon}   ${it.name}${if (it.isFavorite) "  ⭐" else ""}" }.toTypedArray()) { _, i ->
                if (arrivo) {
                    contoArrivo = scelte[i]
                } else {
                    conto = scelte[i]
                    if (contoArrivo?.id == scelte[i].id) contoArrivo = null
                }
                mostraConti()
                mostraImporto()   // la valuta segue il conto
            }
            .show()
    }

    private fun scegliData() {
        val menu = PopupMenu(this, btnDate)
        menu.menu.add(0, 1, 0, "Oggi")
        menu.menu.add(0, 2, 1, "Ieri")
        menu.menu.add(0, 3, 2, "Altra data…")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { date = LocalDate.now(); mostraData() }
                2 -> { date = LocalDate.now().minusDays(1); mostraData() }
                else -> pickDate()
            }
            true
        }
        menu.show()
    }

    private fun pickDate() {
        DatePickerDialog(this, { _, y, m, d ->
            date = LocalDate.of(y, m + 1, d)
            mostraData()
        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }

    private fun mostraData() {
        val oggi = LocalDate.now()
        val testo = when (date) {
            oggi              -> "Oggi"
            oggi.minusDays(1) -> "Ieri"
            else              -> date.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.ITALIAN))
        }
        btnDate.text = "📅 $testo"
    }

    // ── Salvataggio ──────────────────────────────────────────────────────────────

    private fun avviso(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private suspend fun save() {
        val amount = cifre.replace(',', '.').toDoubleOrNull()
        if (amount == null || amount <= 0) { avviso("Scrivi l'importo"); return }
        val daConto = conto
        if (daConto == null) { avviso("Scegli il conto"); return }
        val giroconto = txType == "transfer"
        if (!giroconto && categoria == null) { avviso("Scegli una categoria"); return }
        if (giroconto && contoArrivo == null) { avviso("Scegli il conto di arrivo"); return }

        // La coda si scrive su OneDrive via Graph: serve il DB scelto in Impostazioni → OneDrive
        // (la coda sta nella sua cartella). Senza, il movimento resterebbe sul telefono per
        // sempre, quindi meglio dirlo subito.
        if (!PendingQueue.isAvailable(this)) {
            Toast.makeText(this,
                "Per inserire movimenti scegli prima il DB: Impostazioni → OneDrive",
                Toast.LENGTH_LONG).show()
            return
        }

        btnSave.isEnabled = false
        try {
            // NON scriviamo nel DB condiviso: il movimento va nell'outbox del telefono, e da lì
            // in pending.jsonl su OneDrive. Il desktop lo importerà all'avvio.
            val categoriaId = if (giroconto) null else categoria?.id
            val arrivoId = if (giroconto) contoArrivo?.id else null
            withContext(Dispatchers.IO) {
                PendingQueue.append(
                    context     = this@AddTransactionActivity,
                    date        = date,
                    amount      = amount,
                    type        = txType,
                    categoryId  = categoriaId,
                    accountId   = daConto.id,
                    toAccountId = arrivoId,
                    description = nota
                )
            }
            // L'invio lo accoda chi salva, non MainActivity al ritorno: dal widget questa
            // schermata si apre da sola, e lì nessuno raccoglierebbe il risultato.
            InvioCodaWorker.enqueue(this)
            setResult(Activity.RESULT_OK)
            finish()
        } catch (e: Exception) {
            mostraErrore(e.message ?: e.javaClass.simpleName)
            btnSave.isEnabled = true
        }
    }

    /**
     * Errore di salvataggio in un dialog, non in un toast: da Android 12 un toast si ferma a due
     * righe e taglierebbe proprio la diagnostica. "Copia" la mette negli appunti.
     */
    private fun mostraErrore(msg: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Movimento non salvato")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .setNeutralButton("Copia") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Errore coda", msg))
                Toast.makeText(this, "Errore copiato negli appunti", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
