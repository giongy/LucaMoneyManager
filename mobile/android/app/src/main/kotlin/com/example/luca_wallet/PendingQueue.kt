package com.example.luca_wallet

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Coda pendenti Android → desktop, vista dal telefono. TUTTO LOCALE: qui non si va mai in rete.
 *
 * Il telefono non scrive nel DB condiviso: ogni movimento inserito diventa una riga del file
 * `pending.jsonl` su OneDrive, che il desktop importa marcandola `applied:true`. Formato:
 *   {"id":"a3f1-…","device":"android","created":"…Z","applied":false,
 *    "date":"2026-07-11","amount":1000.0,"type":"expense","category_id":42,
 *    "account_id":3,"to_account_id":null,"description":"pranzo"}
 *
 * Dal 2026-12-09 il file si scrive via Microsoft Graph ([CodaOneDrive]), perché l'app OneDrive lo
 * dichiara non scrivibile. Il disegno è in docs/DISEGNO_CODA_GRAPH.md. Qui stanno tre file privati
 * dell'app, in `filesDir`:
 *
 *  - `outbox.jsonl`     ciò che aspetta di partire: movimenti nuovi e annullamenti
 *                       (`{"op":"cancel","id":…}`). Salvare scrive qui, quindi non può fallire per
 *                       colpa della rete o di OneDrive.
 *  - `inviate.jsonl`    i movimenti già arrivati su OneDrive, per 60 giorni: servono a rimandare
 *                       quelli che sparissero dal file (vedi la riconciliazione in [CodaOneDrive]).
 *  - `coda-cache.jsonl` l'ultima copia letta del file su OneDrive.
 *
 * Tutte le letture e scritture di questi file passano da [lock]: l'interfaccia (salva, annulla) e
 * il worker di invio li toccano da thread diversi.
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
        val cancelled: Boolean = false,
        /** true se è ancora nell'outbox: salvata sul telefono, non ancora arrivata su OneDrive. */
        val inAttesa: Boolean = false
    )

    private const val OUTBOX  = "outbox.jsonl"
    private const val INVIATE = "inviate.jsonl"
    private const val CACHE   = "coda-cache.jsonl"

    /** Quanto si ricorda un movimento inviato: ben oltre i 30 giorni di potatura del desktop. */
    private const val GIORNI_INVIATE = 60L

    private val lock = Any()

    /** La coda è utilizzabile se il telefono sa dove scriverla: la cartella del DB scelta in Impostazioni. */
    fun isAvailable(context: Context): Boolean = CodaOneDrive.cartella(context) != null

    // ── File locali ──────────────────────────────────────────────────────────────

    private fun atomico(context: Context, nome: String) = AtomicFile(File(context.filesDir, nome))

    private fun leggiTesto(context: Context, nome: String): String = try {
        atomico(context, nome).readFully().toString(Charsets.UTF_8)
    } catch (_: FileNotFoundException) { "" }

    private fun scriviTesto(context: Context, nome: String, testo: String) {
        val f = atomico(context, nome)
        val out = f.startWrite()
        try {
            out.write(testo.toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    private fun leggiRighe(context: Context, nome: String): List<JSONObject> =
        leggiTesto(context, nome).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { try { JSONObject(it) } catch (_: Exception) { null } }
            .toList()

    private fun scriviRighe(context: Context, nome: String, righe: List<JSONObject>) =
        scriviTesto(context, nome, righe.joinToString("") { it.toString() + "\n" })

    private fun isOp(o: JSONObject) = o.has("op")
    private fun idDi(o: JSONObject): String? = o.optString("id").takeIf { it.isNotEmpty() }

    // ── Inserimento e annullamento (dall'interfaccia) ────────────────────────────

    /**
     * Aggiunge un movimento all'outbox. Solo una scrittura locale: l'invio lo fa il worker
     * ([InvioCodaWorker]), che il chiamante deve accodare.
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
        val entry = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("device", "android")
            put("created", Instant.now().toString())
            put("applied", false)
            put("date", date.format(DateTimeFormatter.ISO_LOCAL_DATE))
            put("amount", amount)
            put("type", type)
            put("category_id", categoryId ?: JSONObject.NULL)
            put("account_id", accountId)
            put("to_account_id", toAccountId ?: JSONObject.NULL)
            put("description", description)
        }
        synchronized(lock) { scriviRighe(context, OUTBOX, leggiRighe(context, OUTBOX) + entry) }
    }

    /**
     * Annulla un movimento ancora da importare (inserimento sbagliato dal telefono).
     *
     * Nel file su OneDrive la riga NON si cancella: si marca `applied:true` + `cancelled:true`,
     * che il desktop già capisce — `applied` gliela fa saltare, `cancelled` la distingue da una
     * importata. Cancellarla davvero rischierebbe di vederla ricomparire: il desktop potrebbe
     * averla già scaricata.
     *
     * L'annullamento entra nell'outbox come operazione, e la applica il worker. Se il movimento
     * era ancora nell'outbox lo si toglie anche da lì, ma l'operazione si accoda lo stesso: il
     * worker potrebbe averlo già preso per inviarlo, e allora l'operazione lo annulla al giro dopo.
     *
     * @return false se il movimento non risulta fra quelli da importare (il desktop l'ha già
     *         importato: va eliminato da lì).
     */
    fun cancel(context: Context, entryId: String): Boolean {
        if (readPending(context).none { it.id == entryId }) return false
        synchronized(lock) {
            val outbox = leggiRighe(context, OUTBOX).filterNot { !isOp(it) && idDi(it) == entryId }
            val op = JSONObject()
                .put("op", "cancel")
                .put("id", entryId)
                .put("at", Instant.now().toString())
            scriviRighe(context, OUTBOX, outbox + op)
            val inviate = leggiRighe(context, INVIATE)
            if (inviate.any { idDi(it) == entryId }) {
                scriviRighe(context, INVIATE, inviate.onEach { if (idDi(it) == entryId) it.put("cancelled", true) })
            }
        }
        return true
    }

    // ── Per il worker di invio ([CodaOneDrive.sincronizza]) ──────────────────────

    /** Fotografia dell'outbox presa in un colpo solo: è ciò che un giro di invio spedisce. */
    class Foto(val voci: List<JSONObject>, val annullamenti: List<JSONObject>)

    fun fotoOutbox(context: Context): Foto = synchronized(lock) {
        val righe = leggiRighe(context, OUTBOX)
        Foto(
            voci         = righe.filter { !isOp(it) && idDi(it) != null },
            annullamenti = righe.filter { isOp(it) && it.optString("op") == "cancel" && idDi(it) != null }
        )
    }

    fun inviate(context: Context): List<JSONObject> = synchronized(lock) { leggiRighe(context, INVIATE) }

    /**
     * Dopo un giro riuscito: toglie dall'outbox SOLO ciò che stava nella fotografia (quello che
     * si è aggiunto nel frattempo resta per il giro dopo), registra gli inviati e pota quelli
     * più vecchi di [GIORNI_INVIATE].
     */
    fun confermaInvio(context: Context, foto: Foto, inviateOra: List<JSONObject>) = synchronized(lock) {
        val idVoci = foto.voci.mapNotNull { idDi(it) }.toSet()
        val idAnnullati = foto.annullamenti.mapNotNull { idDi(it) }.toSet()
        val outbox = leggiRighe(context, OUTBOX).filterNot { o ->
            if (isOp(o)) idDi(o) in idAnnullati else idDi(o) in idVoci
        }
        scriviRighe(context, OUTBOX, outbox)

        val adesso = Instant.now()
        val soglia = adesso.minus(GIORNI_INVIATE, ChronoUnit.DAYS)
        val annullatiInAttesa = outbox.filter { isOp(it) }.mapNotNull { idDi(it) }.toSet()
        val inviate = leggiRighe(context, INVIATE).filter { o ->
            try { Instant.parse(o.optString("sent_at")).isAfter(soglia) } catch (_: Exception) { false }
        }.toMutableList()
        val presenti = inviate.mapNotNull { idDi(it) }.toMutableSet()
        for (o in inviateOra) {
            val id = idDi(o) ?: continue
            if (!presenti.add(id)) continue
            inviate += JSONObject(o.toString()).put("sent_at", adesso.toString())
        }
        inviate.forEach { o -> if (idDi(o) in idAnnullati || idDi(o) in annullatiInAttesa) o.put("cancelled", true) }
        scriviRighe(context, INVIATE, inviate)
    }

    /** Salva l'ultima copia letta del file su OneDrive. */
    fun salvaCache(context: Context, testo: String) = synchronized(lock) { scriviTesto(context, CACHE, testo) }

    /**
     * Dimentica ciò che il telefono sa della coda di una cartella (copia letta e movimenti
     * inviati), quando la cartella cambia o si scollega l'account: descrivono un altro file. Non
     * tocca l'outbox, cioè i movimenti mai partiti.
     */
    fun dimenticaCoda(context: Context) = synchronized(lock) {
        atomico(context, CACHE).delete()
        atomico(context, INVIATE).delete()
    }

    /**
     * Mette nell'outbox una riga venuta da fuori (la vecchia coda SAF, una volta sola), se il
     * telefono non la conosce già.
     */
    fun adotta(context: Context, voce: JSONObject): Boolean = synchronized(lock) {
        val id = idDi(voce) ?: return false
        val noti = (leggiRighe(context, OUTBOX) + leggiRighe(context, INVIATE) + leggiRighe(context, CACHE))
            .mapNotNull { idDi(it) }.toSet()
        if (id in noti) return false
        scriviRighe(context, OUTBOX, leggiRighe(context, OUTBOX) + voce)
        true
    }

    // ── Lettura: cosa è ancora da importare ──────────────────────────────────────

    /**
     * I movimenti del telefono che la copia del DB sul telefono non contiene ancora.
     *
     * ⚠️ Il criterio è l'`id` contro `imported_pending` DEL DB CHE SI STA MOSTRANDO, non il flag
     * `applied` della coda. Coda e DB arrivano per strade diverse (Graph e SAF) e con freschezze
     * diverse: col flag, una riga già importata sul desktop ma non ancora nella copia del DB
     * sparirebbe dal saldo per un po'. Per id, ciò che il DB contiene si esclude e ciò che non
     * contiene si aggiunge, qualunque sia la freschezza dei due: saldo coerente per costruzione.
     *
     * Se `imported_pending` non si legge (DB non aperto, tabella assente) si ricade sul flag
     * `applied`, e le righe inviate non si contano: senza il DB non si sa quali siano già entrate.
     */
    fun readPending(context: Context): List<Entry> {
        val (cache, inviate, outbox) = synchronized(lock) {
            Triple(leggiRighe(context, CACHE), leggiRighe(context, INVIATE), leggiRighe(context, OUTBOX))
        }
        val importati = DbHelper.importati(context)

        val annullati = HashSet<String>()
        outbox.filter { isOp(it) }.mapNotNullTo(annullati) { idDi(it) }
        (cache + inviate).filter { it.optBoolean("cancelled", false) }.mapNotNullTo(annullati) { idDi(it) }

        // Per id, la prima fonte vince; l'outbox sovrascrive perché lì la riga è "in attesa".
        val voci = LinkedHashMap<String, Pair<JSONObject, Boolean>>()
        for (o in cache) idDi(o)?.let { voci.putIfAbsent(it, o to false) }
        if (importati != null) for (o in inviate) idDi(o)?.let { voci.putIfAbsent(it, o to false) }
        for (o in outbox) if (!isOp(o)) idDi(o)?.let { voci[it] = o to true }

        return voci.entries
            .filter { (id, v) ->
                id !in annullati &&
                (if (importati != null) id !in importati else !v.first.optBoolean("applied", false))
            }
            .mapNotNull { (_, v) -> parse(v.first, v.second) }
    }

    private fun parse(o: JSONObject, inAttesa: Boolean): Entry? = try {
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
            cancelled   = o.optBoolean("cancelled", false),
            inAttesa    = inAttesa
        )
    } catch (_: Exception) { null }

    // ── Delta saldo ──────────────────────────────────────────────────────────────

    /**
     * Delta di saldo per tutti i conti in un'unica lettura (saldi coerenti fra loro), con lo
     * stesso CASE income/expense/transfer di DbHelper.getFavoriteAccounts: Android mostra il
     * saldo come sarà dopo l'import.
     */
    fun deltasByAccount(context: Context): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        for (e in readPending(context)) {
            when (e.type) {
                "income"   -> out.merge(e.accountId,  e.amount, Double::plus)
                "expense"  -> out.merge(e.accountId, -e.amount, Double::plus)
                "transfer" -> {
                    out.merge(e.accountId, -e.amount, Double::plus)              // esce dal sorgente
                    e.toAccountId?.let { out.merge(it, e.amount, Double::plus) } // entra nel destinatario
                }
            }
        }
        return out
    }
}
