package com.example.luca_wallet

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * La coda `pending.jsonl` su OneDrive, raggiunta via Microsoft Graph invece che attraverso l'app
 * OneDrive (che dal 2026-12-09 la dichiara non scrivibile: vedi docs/DISEGNO_CODA_GRAPH.md).
 *
 * Qui sta la parte che va in rete: dove sta la coda ([cartella]) e il giro di invio
 * ([sincronizza]). Ciò che aspetta di partire e ciò che il telefono sa della coda sta in
 * [PendingQueue], tutto locale.
 *
 * La cartella si ricorda per id (drive + cartella), non per id del file: se il desktop ricrea
 * `pending.jsonl`, l'indirizzo resta valido.
 */
object CodaOneDrive {

    private const val PREFS = "luca_wallet"

    /** Quante volte si riprova un giro se il file cambia fra lettura e scrittura. */
    private const val TENTATIVI = 3

    // ── Dove sta la coda ─────────────────────────────────────────────────────────

    /** Cartella OneDrive del DB (e quindi della coda), o null se non ancora trovata. */
    fun cartella(context: Context): Graph.Cartella? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val drive = p.getString("od_drive_id", null) ?: return null
        val folder = p.getString("od_folder_id", null) ?: return null
        return Graph.Cartella(drive, folder, p.getString("od_folder_path", null) ?: "?")
    }

    fun salvaCartella(context: Context, c: Graph.Cartella?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (c == null) {
                remove("od_drive_id"); remove("od_folder_id"); remove("od_folder_path")
            } else {
                putString("od_drive_id", c.driveId)
                putString("od_folder_id", c.folderId)
                putString("od_folder_path", c.percorso)
            }
            apply()
        }
    }

    /** Nome del file DB aperto sul telefono (es. `luca.db`): è quello che si cerca su OneDrive. */
    fun nomeDb(context: Context): String? =
        DbHelper.currentFilename ?: DbHelper.getSavedPath(context)?.substringAfterLast('/')

    /** Le cartelle di OneDrive che contengono un file con quel nome. Bloccante. */
    fun cercaCartelle(context: Context, nomeDb: String): List<Graph.Cartella> =
        Graph.cartelleCon(OneDriveAuth.token(context), nomeDb)

    /** Legge la coda dalla cartella salvata; null se il file non c'è. Bloccante. */
    fun leggi(context: Context): Graph.FileCoda? {
        val c = cartella(context) ?: throw Exception("Cartella del DB non ancora trovata")
        return Graph.leggiCoda(OneDriveAuth.token(context), c)
    }

    // ── Il giro di invio ─────────────────────────────────────────────────────────

    data class Esito(val inviate: Int, val annullate: Int, val rimandate: Int, val adottate: Int) {
        fun descrizione(): String {
            val parti = buildList {
                if (inviate > 0)   add("inviati $inviate")
                if (annullate > 0) add("annullati $annullate")
                if (rimandate > 0) add("rimandati $rimandate persi per strada")
                if (adottate > 0)  add("recuperati $adottate dalla vecchia coda")
            }
            return if (parti.isEmpty()) "coda allineata, niente da inviare" else parti.joinToString(" · ")
        }
    }

    /** Un giro alla volta in tutto il processo: interfaccia e worker possono partire insieme. */
    private val lockGiro = Any()

    /**
     * Allinea la coda su OneDrive con quello che il telefono ha da dire, e aggiorna la copia
     * locale. Bloccante. Lancia [OneDriveAuth.LoginRichiesto] se serve rifare il login, e
     * qualsiasi altra eccezione per rete o Graph: niente si perde, l'outbox resta com'è.
     *
     * Un giro:
     *  1. legge il file con il suo eTag (assente = vuoto);
     *  2. aggiunge le voci dell'outbox il cui `id` non c'è già — per id, così un reinvio dopo
     *     una risposta persa non duplica niente;
     *  3. RICONCILIAZIONE: rimanda le voci inviate (ultimi 60 giorni) che non stanno più nel file
     *     e che il DB non ha importato. Se sono sparite (copia di conflitto del client OneDrive
     *     sul PC, una riscrittura che le ha scavalcate) tornano; se no non succede niente. Sempre
     *     sicuro: il desktop non importa due volte lo stesso id;
     *  4. applica gli annullamenti marcando la riga `applied` + `cancelled`;
     *  5. riscrive solo se qualcosa è cambiato, condizionato all'eTag letto: se il file è
     *     cambiato nel frattempo, si ricomincia dal punto 1.
     */
    fun sincronizza(context: Context): Esito = synchronized(lockGiro) {
        try {
            val esito = giro(context)
            salvaUltimoEsito(context, esito.descrizione(), ok = true)
            esito
        } catch (e: Exception) {
            salvaUltimoEsito(context, e.message ?: e.javaClass.simpleName, ok = false)
            throw e
        }
    }

    private fun giro(context: Context): Esito {
        val cartella = cartella(context)
            ?: throw Exception("OneDrive non configurato: collegalo da Impostazioni")
        val token = OneDriveAuth.token(context)
        val importati = DbHelper.importati(context)
        val adottate = adottaVecchiaCoda(context, importati)

        repeat(TENTATIVI) {
            val remoto = Graph.leggiCoda(token, cartella)
            val righe = (remoto?.testo ?: "").lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            val indice = HashMap<String, Int>()
            righe.forEachIndexed { i, r -> idDi(r)?.let { indice.putIfAbsent(it, i) } }

            val foto = PendingQueue.fotoOutbox(context)

            // 2. voci nuove
            val nuove = foto.voci.filter { it.optString("id") !in indice }
            for (v in nuove) { righe += v.toString(); indice[v.optString("id")] = righe.lastIndex }

            // 3. riconciliazione: solo se si sa cosa il DB ha già importato, altrimenti una riga
            //    potata dal desktop dopo l'import sembrerebbe persa.
            val perse = if (importati == null) emptyList() else PendingQueue.inviate(context).filter { o ->
                val id = o.optString("id")
                id.isNotEmpty() && id !in indice && id !in importati && !o.optBoolean("cancelled", false)
            }
            for (v in perse) {
                val riga = JSONObject(v.toString()).apply { remove("sent_at"); remove("cancelled") }
                righe += riga.toString(); indice[v.optString("id")] = righe.lastIndex
            }

            // 4. annullamenti
            var annullate = 0
            for (op in foto.annullamenti) {
                val i = indice[op.optString("id")] ?: continue
                val o = try { JSONObject(righe[i]) } catch (_: Exception) { continue }
                if (o.optBoolean("applied", false)) continue   // già importata o già annullata
                o.put("applied", true)
                o.put("cancelled", true)
                o.put("cancelled_at", op.optString("at"))
                righe[i] = o.toString()
                annullate++
            }

            // 5. scrittura condizionata, solo se serve
            val testo = righe.joinToString("") { it + "\n" }
            val cambiato = nuove.isNotEmpty() || perse.isNotEmpty() || annullate > 0
            if (cambiato) {
                val w = Graph.scriviCoda(token, cartella, testo, remoto?.etag)
                if (w is Graph.Scrittura.Conflitto) return@repeat   // il file è cambiato: si rilegge
            }
            PendingQueue.confermaInvio(context, foto, inviateOra = foto.voci + perse)
            PendingQueue.salvaCache(context, testo)
            return Esito(nuove.size, annullate, perse.size, adottate)
        }
        throw Exception("pending.jsonl è cambiato durante l'invio per $TENTATIVI volte: riprovo più tardi")
    }

    private fun idDi(riga: String): String? = try {
        JSONObject(riga).optString("id").takeIf { it.isNotEmpty() }
    } catch (_: Exception) { null }

    /**
     * Una volta sola, al primo giro dopo l'aggiornamento: le righe della vecchia coda SAF non
     * importate e non annullate passano nell'outbox. Sono quelle che l'app OneDrive può aver
     * tenuto in cache senza mai caricarle (il problema di luglio). Quelle già su OneDrive il
     * giro le riconosce per id e non le duplica.
     */
    private fun adottaVecchiaCoda(context: Context, importati: Set<String>?): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val vecchia = prefs.getString("queue_uri", null) ?: return 0
        var adottate = 0
        try {
            val testo = context.contentResolver.openInputStream(Uri.parse(vecchia))
                ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            for (riga in testo.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                val o = try { JSONObject(riga) } catch (_: Exception) { continue }
                if (o.optBoolean("applied", false) || o.optBoolean("cancelled", false)) continue
                if (importati != null && o.optString("id") in importati) continue
                if (PendingQueue.adotta(context, o)) adottate++
            }
        } catch (_: Exception) {
            // Vecchio file illeggibile (permesso perso, file rimosso): non c'è niente da recuperare.
        }
        prefs.edit().remove("queue_uri").apply()
        return adottate
    }

    // ── Ultimo esito, per la schermata "Da importare" ────────────────────────────

    private fun salvaUltimoEsito(context: Context, testo: String, ok: Boolean) {
        val quando = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM HH:mm"))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("od_ultimo_esito", "$quando · ${if (ok) "" else "errore: "}$testo")
            .apply()
    }

    fun ultimoEsito(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("od_ultimo_esito", null)
}
