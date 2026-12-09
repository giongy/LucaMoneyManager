package com.example.luca_wallet

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Coda pendenti Android → desktop.
 *
 * L'app Android NON scrive più le transazioni nel DB SQLite condiviso su OneDrive (operazione
 * fragile: lock, corruzione, conflitti). Ogni transazione inserita fuori casa viene accodata in
 * un file JSON-lines `pending.jsonl` su OneDrive. Il desktop, all'avvio, importa le righe non
 * ancora applicate, le scrive nel DB vero e le marca `applied:true`.
 *
 * Formato: una riga = una transazione, es.
 *   {"id":"a3f1-…","device":"android","created":"…Z","applied":false,
 *    "date":"2026-07-11","amount":1000.0,"type":"expense","category_id":42,
 *    "account_id":3,"to_account_id":null,"description":"pranzo"}
 *
 * `id` (UUID) è la chiave con cui il desktop de-duplica e marca lo stato → nessun doppio conteggio
 * del saldo nella finestra di sincronizzazione OneDrive.
 *
 * Il file coda è un singolo documento SAF che l'utente SELEZIONA (OpenDocument), non crea: OneDrive
 * non lascia creare documenti ad app esterne via SAF né espone alberi navigabili. Il file lo crea
 * il DESKTOP (vuoto, accanto al DB) al primo avvio; Android lo seleziona e ci scrive. DB e coda
 * sono due documenti scelti separatamente, entrambi nella cartella del DB su OneDrive.
 */
object PendingQueue {

    data class Entry(
        val id: String,
        val date: LocalDate,
        val amount: Double,
        val type: String,
        val categoryId: Int?,
        val accountId: Int,
        val toAccountId: Int?,
        val description: String,
        val applied: Boolean,
        val created: String,
        /** true se annullata dal telefono prima dell'import (vedi [cancel]). */
        val cancelled: Boolean = false
    )

    // ── Preferenze: URI del file coda ────────────────────────────────────────────

    fun saveQueueUri(context: Context, queueUri: String?) {
        context.getSharedPreferences("luca_wallet", Context.MODE_PRIVATE).edit().apply {
            if (queueUri != null) putString("queue_uri", queueUri) else remove("queue_uri")
            apply()
        }
    }

    fun getQueueUri(context: Context): String? =
        context.getSharedPreferences("luca_wallet", Context.MODE_PRIVATE)
            .getString("queue_uri", null)

    /** True se il file coda è stato scelto/creato → la coda è utilizzabile. */
    fun isAvailable(context: Context): Boolean = getQueueUri(context) != null

    /** URI del documento coda, o null se non ancora configurato. */
    private fun queueUri(context: Context): Uri? =
        getQueueUri(context)?.let { Uri.parse(it) }

    // ── Scrittura (append) ───────────────────────────────────────────────────────

    /**
     * Aggiunge una transazione alla coda. Append reale: rilegge il contenuto esistente e riscrive
     * il tutto con la nuova riga in fondo (SAF non ha modalità "append" affidabile sui provider
     * cloud; il file è piccolo → costo trascurabile).
     *
     * La lettura preliminare NON maschera gli errori: se fallisse e scrivessimo comunque,
     * riscriveremmo la coda con la sola riga nuova perdendo quelle precedenti. Meglio far fallire
     * l'inserimento: l'utente vede l'errore e riprova.
     */
    fun append(
        context: Context,
        date: LocalDate,
        amount: Double,
        type: String,
        categoryId: Int?,
        accountId: Int,
        toAccountId: Int?,
        description: String
    ) {
        val uri = queueUri(context)
            ?: throw Exception("File coda non configurato: impossibile scrivere la coda")

        val entry = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("device", "android")
            put("created", Instant.now().toString())
            put("applied", false)
            put("date", date.format(DateTimeFormatter.ISO_LOCAL_DATE))
            put("amount", amount)
            put("type", type)
            if (categoryId != null) put("category_id", categoryId) else put("category_id", JSONObject.NULL)
            put("account_id", accountId)
            if (toAccountId != null) put("to_account_id", toAccountId) else put("to_account_id", JSONObject.NULL)
            put("description", description)
        }

        // Lettura strict: eccezione se il file non è leggibile (vedi KDoc sopra).
        val existing = context.contentResolver.openInputStream(uri)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw Exception("File coda non leggibile")

        val sb = StringBuilder(existing)
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
        sb.append(entry.toString()).append('\n')

        writeAll(context, uri, sb.toString())
    }

    /**
     * Riscrive l'intero file coda in modalità "w" (fallback "wt" se il provider la rifiuta).
     *
     * Perché "w" e non "wt": col DocumentsProvider di OneDrive le scritture in "wt" finivano
     * nella cache locale ma l'upload automatico non partiva mai — né fsync, né notifyChange, né
     * riletture lo sbloccavano, solo la sync manuale (swipe) nell'app OneDrive. "w" è la modalità
     * standard di DocumentsProvider.openDocument, quella su cui i provider agganciano il
     * "documento modificato → carica". Senza truncate è sicura SOLO perché da Android il file non
     * si accorcia mai: si scrive sempre l'esistente più una riga (append) o l'identico (touch).
     *
     * Il ripiego scatta sulla SCRITTURA, non solo sull'apertura. Il caso che l'ha imposto: il
     * provider accetta "w" ma restituisce un descrittore non aperto in scrittura, e l'errore
     * arriva solo alla write ("write failed: EBADF"). Prima il ripiego guardava solo l'apertura,
     * quindi non scattava mai. Ritentare è sicuro: ogni tentativo riscrive il contenuto INTERO
     * da inizio file, e il contenuto non è mai più corto di quello già presente. "rw" viene
     * prima di "wt" perché non tronca, come "w"; "wt" resta l'ultima risorsa.
     */
    private fun writeAll(context: Context, uri: Uri, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val errori = mutableListOf<String>()
        for (mode in listOf("w", "rw", "wt")) {
            // Cosa ha restituito il provider, letto PRIMA di scrivere: se la scrittura fallisce è
            // l'unico modo di sapere se il descrittore era in sola lettura, una pipe, ecc.
            var fdInfo = "non aperto"
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, mode)
                    ?: throw Exception("il provider non ha restituito un descrittore")
                pfd.use { p ->
                    fdInfo = descriviFd(p)
                    java.io.FileOutputStream(p.fileDescriptor).use { out ->
                        out.write(bytes)
                        out.flush()
                        try { p.fileDescriptor.sync() } catch (_: Exception) {}
                    }
                }
                // Best-effort: notifica gli observer locali (widget/UI); non influenza l'upload OneDrive.
                try { context.contentResolver.notifyChange(uri, null) } catch (_: Exception) {}
                return
            } catch (e: Exception) {
                errori += "• \"$mode\" ($fdInfo): ${e.javaClass.simpleName}: ${e.message}"
            }
        }
        // Tutte e tre le modalità rifiutate: il messaggio le elenca con lo stato del documento,
        // così l'errore a schermo dice quale strada il provider ha chiuso e come, invece di un
        // solo EBADF opaco.
        throw Exception("Scrittura della coda non riuscita.\n\n" +
                        descriviDocumento(context, uri) + "\n\n" + errori.joinToString("\n"))
    }

    // ── Diagnostica della scrittura ──────────────────────────────────────────────

    /**
     * Descrive il descrittore che il provider ha restituito: in che modo è aperto davvero (letto
     * da /proc/self/fdinfo, che riporta i flag effettivi, non quelli chiesti) e su cosa punta
     * (/proc/self/fd: un file nella cache del provider, una pipe, un file proxy). Serve a capire
     * un "EBADF" in scrittura, che vuol dire proprio "descrittore non aperto in scrittura".
     */
    private fun descriviFd(pfd: android.os.ParcelFileDescriptor): String {
        val n = pfd.fd
        val accesso = try {
            val flags = java.io.File("/proc/self/fdinfo/$n").readLines()
                .firstOrNull { it.startsWith("flags:") }
                ?.substringAfter(':')?.trim()?.toInt(8)
            when (flags?.and(3)) {
                0 -> "sola lettura"
                1 -> "sola scrittura"
                2 -> "lettura+scrittura"
                else -> "accesso ignoto"
            }
        } catch (_: Exception) { "accesso ignoto" }
        val bersaglio = try { android.system.Os.readlink("/proc/self/fd/$n") }
                        catch (_: Exception) { "?" }
        return "$accesso, $bersaglio"
    }

    /**
     * Stato del documento lato SAF: se il provider lo dichiara scrivibile (FLAG_SUPPORTS_WRITE)
     * e quali permessi persistenti l'app tiene su quell'URI. Separa "OneDrive non lo considera
     * scrivibile" da "l'app non ha il permesso" da "OneDrive dice sì ma poi non scrive".
     */
    private fun descriviDocumento(context: Context, uri: Uri): String {
        val flags = try {
            context.contentResolver.query(
                uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_FLAGS),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getInt(0) else null }
        } catch (_: Exception) { null }
        val scrivibile = when (flags?.and(android.provider.DocumentsContract.Document.FLAG_SUPPORTS_WRITE)) {
            null -> "flag non leggibili"
            0    -> "dichiarato NON scrivibile"
            else -> "dichiarato scrivibile"
        }
        val perm = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        val permessi = if (perm == null) "nessun permesso persistente"
                       else "permessi " + (if (perm.isReadPermission) "lettura " else "") +
                            (if (perm.isWritePermission) "scrittura" else "(niente scrittura)")
        return "Documento: $scrivibile · $permessi · provider ${uri.authority}"
    }

    /**
     * Sollecita OneDrive a sincronizzare il file coda.
     *
     * ContentResolver.refresh() è l'equivalente programmatico dello swipe nel picker SAF: chiede
     * al DocumentsProvider di risincronizzare il documento (se il provider lo gestisce, include
     * l'upload delle modifiche locali pendenti). La rilettura successiva è best-effort: da sola
     * NON fa partire l'upload (verificato: dopo ogni inserimento la coda viene già riletta subito
     * e dopo 2s senza effetto), ma tiene vivo il processo OneDrive qualche istante ed è gratis.
     * Sola lettura, idempotente; ogni eccezione è ignorata.
     *
     * @return true se il provider dichiara di gestire la richiesta di refresh.
     */
    fun kickUpload(context: Context): Boolean {
        val uri = queueUri(context) ?: return false
        val refreshed = try { context.contentResolver.refresh(uri, null, null) }
                        catch (_: Exception) { false }
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                while (input.read(buf) != -1) { /* scarta: serve solo a tenere sveglio OneDrive */ }
            }
        } catch (_: Exception) {}
        return refreshed
    }

    /** Esito del sollecito manuale di upload (bottone "Forza upload" in PendingActivity). */
    data class KickResult(val touched: Boolean, val refreshSupported: Boolean)

    /**
     * Sollecito manuale: "ritocca" il file riscrivendone il contenuto identico in modalità "w"
     * (nuovo evento di modifica per il provider → rimette in coda di upload anche righe scritte
     * in passato con "wt" e mai caricate), poi chiede il refresh esplicito con kickUpload().
     * Il touch è saltato se la lettura fallisce (mai riscrivere ciò che non si è letto) o se il
     * file è vuoto (niente da caricare).
     *
     * @return null se la coda non è configurata.
     */
    fun forceUploadNow(context: Context): KickResult? {
        val uri = queueUri(context) ?: return null
        val content = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Exception) { null }
        val touched = if (!content.isNullOrEmpty()) {
            try { writeAll(context, uri, content); true } catch (_: Exception) { false }
        } else false
        return KickResult(touched, kickUpload(context))
    }

    // ── Lettura ──────────────────────────────────────────────────────────────────

    private fun readRaw(context: Context, uri: Uri): String = try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
    } catch (_: Exception) { "" }

    /** Tutte le entry della coda (applicate e non). Lista vuota se la coda non esiste. */
    fun readAll(context: Context): List<Entry> {
        val uri = queueUri(context) ?: return emptyList()
        val raw = readRaw(context, uri)
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parseLine(it) }
            .toList()
    }

    /** Solo le pendenti NON ancora importate dal desktop. */
    fun readPending(context: Context): List<Entry> = readAll(context).filter { !it.applied }

    private fun parseLine(line: String): Entry? = try {
        val o = JSONObject(line)
        Entry(
            id          = o.optString("id"),
            date        = LocalDate.parse(o.getString("date")),
            amount      = o.getDouble("amount"),
            type        = o.getString("type"),
            categoryId  = if (o.isNull("category_id")) null else o.getInt("category_id"),
            accountId   = o.getInt("account_id"),
            toAccountId = if (o.isNull("to_account_id")) null else o.getInt("to_account_id"),
            description = o.optString("description", ""),
            applied     = o.optBoolean("applied", false),
            created     = o.optString("created", ""),
            cancelled   = o.optBoolean("cancelled", false)
        )
    } catch (_: Exception) { null }

    // ── Annullamento di una pendente ─────────────────────────────────────────────

    /**
     * Annulla una transazione ancora in coda (inserimento sbagliato dal telefono).
     *
     * NON cancella fisicamente la riga, di proposito. Due motivi, entrambi seri:
     *
     * 1. [writeAll] apre il documento in modalità "w" SENZA truncate — scelta obbligata perché
     *    con OneDrive la modalità "wt" non fa mai partire l'upload. È sicura solo finché il file
     *    non si accorcia: rimuovendo una riga, la coda diventerebbe più corta del contenuto
     *    precedente e in fondo resterebbero i byte vecchi, cioè una riga JSON troncata a metà.
     * 2. La riga potrebbe essere già stata scaricata dal desktop mentre la si annulla; una riga
     *    sparita e poi ri-sincronizzata da OneDrive potrebbe riapparire e venire importata.
     *
     * Si marca invece la riga come `applied:true` + `cancelled:true`. `applied` è ciò che il
     * desktop già guarda per saltare le righe (nessuna modifica lato desktop necessaria perché
     * l'annullamento funzioni), `cancelled` distingue "annullata dall'utente" da "importata" nei
     * log e nella UI. La riga resta nel file finché la pulizia dei 30 giorni del desktop non la
     * rimuove insieme alle altre già applicate.
     *
     * Il file cresce di ~20 byte per annullamento, quindi l'invariante "da Android non si
     * accorcia mai" resta intatta.
     *
     * @return true se la riga è stata trovata e marcata, false se non esiste o era già applicata.
     * @throws Exception se la coda non è configurata o non è leggibile (mai riscrivere alla cieca).
     */
    fun cancel(context: Context, entryId: String): Boolean {
        val uri = queueUri(context)
            ?: throw Exception("File coda non configurato: impossibile annullare")

        // Lettura strict come in append(): se non riusciamo a leggere non riscriviamo nulla,
        // altrimenti sovrascriveremmo la coda perdendo le righe che non abbiamo visto.
        val existing = context.contentResolver.openInputStream(uri)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw Exception("File coda non leggibile")

        var found = false
        val out = StringBuilder(existing.length + 32)
        for (line in existing.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            var toWrite = trimmed
            if (!found) {
                try {
                    val o = JSONObject(trimmed)
                    // Solo le righe non ancora applicate sono annullabili: se il desktop l'ha
                    // già importata, la transazione va eliminata da lì, non dalla coda.
                    if (o.optString("id") == entryId && !o.optBoolean("applied", false)) {
                        o.put("applied", true)
                        o.put("cancelled", true)
                        o.put("cancelled_at", Instant.now().toString())
                        toWrite = o.toString()
                        found = true
                    }
                } catch (_: Exception) {
                    // riga illeggibile: si conserva identica, non si perde nulla
                }
            }
            out.append(toWrite).append('\n')
        }

        if (!found) return false
        writeAll(context, uri, out.toString())
        // Sollecita subito l'upload: l'annullamento deve arrivare al desktop almeno quanto
        // l'inserimento, altrimenti la riga verrebbe importata prima che il marker si sincronizzi.
        kickUpload(context)
        return true
    }

    // ── Delta saldo ──────────────────────────────────────────────────────────────

    /**
     * Variazione di saldo, con segno, prodotta dalle pendenti NON applicate su un conto.
     * Stessa logica del CASE income/expense/transfer usato in DbHelper.getFavoriteAccounts,
     * così Android mostra il saldo già scalato prima che il desktop importi la coda.
     */
    fun deltaForAccount(context: Context, accountId: Int): Double =
        deltasByAccount(context)[accountId] ?: 0.0

    /**
     * Delta di saldo per TUTTI i conti in un'unica lettura della coda (evita di rileggere il file
     * OneDrive una volta per conto e garantisce che i saldi siano coerenti tra loro).
     * Chiave = account_id, valore = variazione con segno delle pendenti non applicate.
     */
    fun deltasByAccount(context: Context): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        for (e in readPending(context)) {
            when (e.type) {
                "income"  -> out.merge(e.accountId,  e.amount, Double::plus)
                "expense" -> out.merge(e.accountId, -e.amount, Double::plus)
                "transfer" -> {
                    out.merge(e.accountId, -e.amount, Double::plus)          // esce dal sorgente
                    e.toAccountId?.let { out.merge(it, e.amount, Double::plus) } // entra nel dest.
                }
            }
        }
        return out
    }
}
