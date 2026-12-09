package com.example.luca_wallet

import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Le poche chiamate a Microsoft Graph che servono al telefono: navigare le cartelle per scegliere
 * il DB, scaricare il DB, leggere e scrivere la coda. HTTP nudo (HttpURLConnection + org.json),
 * nessuna libreria in più. Tutto BLOCCANTE: da Dispatchers.IO o da un worker.
 */
object Graph {

    private const val BASE = "https://graph.microsoft.com/v1.0"

    /**
     * La cartella del DB e della coda, indirizzata per id: resta valida anche se un file dentro
     * rinasce. [percorso] serve solo a mostrarla.
     */
    data class Cartella(val driveId: String, val folderId: String, val percorso: String)

    /** Il file coda letto da OneDrive, con l'eTag che servirà a riscriverlo senza scavalcare nessuno. */
    data class FileCoda(val testo: String, val etag: String, val dimensione: Long, val modificato: String)

    /** Errore HTTP di Graph, con il codice: 404 e 412 sono esiti attesi, non guasti. */
    class Errore(val codice: Int, msg: String) : Exception(msg)

    private class Risposta(val codice: Int, val testo: String)

    private fun get(url: String, token: String?): Risposta {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "GET"
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            // L'URL di download restituito da Graph è già autenticato: lì il token non si manda.
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            val codice = c.responseCode
            val stream = if (codice >= 400) c.errorStream else c.inputStream
            val testo = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return Risposta(codice, testo)
        } finally {
            c.disconnect()
        }
    }

    private fun getOk(url: String, token: String?): JSONObject {
        val r = get(url, token)
        if (r.codice !in 200..299) throw Errore(r.codice, "Graph ${r.codice}: ${messaggio(r.testo)}")
        return JSONObject(r.testo)
    }

    /** Il messaggio leggibile dentro una risposta d'errore di Graph, o il testo grezzo. */
    private fun messaggio(testo: String): String = try {
        JSONObject(testo).getJSONObject("error").optString("message", testo)
    } catch (_: Exception) { testo.take(200) }

    // ── Navigare le cartelle (Impostazioni → OneDrive → Scegli il DB) ──────────────

    /** Una voce di una cartella: sottocartella o file. */
    data class Voce(val driveId: String, val id: String, val nome: String, val cartella: Boolean)

    /** La radice del OneDrive dell'account collegato. */
    fun radice(token: String): Voce {
        val r = getOk("$BASE/me/drive/root?\$select=id,parentReference", token)
        val driveId = r.optJSONObject("parentReference")?.optString("driveId").orEmpty()
            .ifEmpty { getOk("$BASE/me/drive?\$select=id", token).getString("id") }
        return Voce(driveId, r.getString("id"), "OneDrive", cartella = true)
    }

    /**
     * Il contenuto di una cartella: sottocartelle e file, in ordine alfabetico, tutte le pagine.
     * Una cartella condivisa aggiunta a "I miei file" arriva come `remoteItem`: si indirizza con
     * il drive e l'id dell'originale, perché il collegamento non ha figli suoi.
     */
    fun figli(token: String, cartella: Voce): List<Voce> {
        val out = mutableListOf<Voce>()
        var url: String? = "$BASE/drives/${cartella.driveId}/items/${cartella.id}/children" +
            "?\$select=id,name,folder,file,remoteItem&\$top=200"
        while (url != null) {
            val pagina = getOk(url, token)
            val items = pagina.optJSONArray("value")
            if (items != null) for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val remoto = item.optJSONObject("remoteItem")
                val base = remoto ?: item
                val driveId = remoto?.optJSONObject("parentReference")?.optString("driveId")
                    .orEmpty().ifEmpty { cartella.driveId }
                val id = base.optString("id").ifEmpty { item.optString("id") }
                out += Voce(driveId, id, item.optString("name"), cartella = base.has("folder"))
            }
            url = pagina.optString("@odata.nextLink").takeIf { it.isNotEmpty() }
        }
        return out.sortedBy { it.nome.lowercase() }
    }

    // ── Il DB ────────────────────────────────────────────────────────────────────

    /**
     * Un file su OneDrive, quanto basta per decidere se scaricarlo. [firma] è il cTag, che cambia
     * solo col contenuto (l'eTag cambia anche per un rinomina); se manca si ripiega sull'eTag.
     */
    data class FileRemoto(val firma: String, val dimensione: Long, val download: String)

    /** Il file `nome` nella cartella, o null se lì non c'è (404: file o cartella spariti). */
    fun fileNellaCartella(token: String, cartella: Cartella, nome: String): FileRemoto? {
        val r = get("$BASE/drives/${cartella.driveId}/items/${cartella.folderId}:/${Uri.encode(nome)}", token)
        if (r.codice == 404) return null
        if (r.codice !in 200..299) throw Errore(r.codice, "Graph ${r.codice}: ${messaggio(r.testo)}")
        val item = JSONObject(r.testo)
        return FileRemoto(
            firma      = item.optString("cTag").ifEmpty { item.optString("eTag") },
            dimensione = item.optLong("size"),
            download   = item.optString("@microsoft.graph.downloadUrl")
        )
    }

    /** Scarica un file su disco, a flusso: il DB pesa megabyte, non sta in una stringa. */
    fun scarica(url: String, dest: File) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            val codice = c.responseCode
            if (codice !in 200..299) throw Errore(codice, "download del DB: HTTP $codice")
            c.inputStream.use { input -> FileOutputStream(dest).use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
    }

    /** Esito di una scrittura condizionata della coda. */
    sealed class Scrittura {
        data class Ok(val etag: String) : Scrittura()
        /** Il file è cambiato dopo la lettura (o è nato nel frattempo): si rilegge e si riprova. */
        data object Conflitto : Scrittura()
    }

    /**
     * Riscrive `pending.jsonl` per intero, ma SOLO se è ancora la versione letta: `If-Match`
     * sull'eTag letto, oppure `If-None-Match: *` se il file non esisteva. È ciò che impedisce di
     * cancellare in silenzio una riscrittura del desktop (righe marcate `applied`) arrivata fra
     * la lettura e la scrittura.
     */
    fun scriviCoda(token: String, cartella: Graph.Cartella, testo: String, etagLetto: String?): Scrittura {
        val bytes = testo.toByteArray(Charsets.UTF_8)
        val c = URL("$BASE/drives/${cartella.driveId}/items/${cartella.folderId}:/pending.jsonl:/content")
            .openConnection() as HttpURLConnection
        try {
            c.requestMethod = "PUT"
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "text/plain")
            if (etagLetto != null) c.setRequestProperty("If-Match", etagLetto)
            else c.setRequestProperty("If-None-Match", "*")
            c.doOutput = true
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val codice = c.responseCode
            val stream = if (codice >= 400) c.errorStream else c.inputStream
            val risposta = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            // 412: eTag non più quello letto. 409: il file è nato fra la lettura e la scrittura.
            if (codice == 412 || codice == 409) return Scrittura.Conflitto
            if (codice !in 200..299) throw Errore(codice, "Graph $codice: ${messaggio(risposta)}")
            return Scrittura.Ok(JSONObject(risposta).optString("eTag"))
        } finally {
            c.disconnect()
        }
    }

    /**
     * Legge `pending.jsonl` dalla cartella, con eTag. Null se il file non c'è (404): non è un
     * errore, il telefono lo potrà creare alla prima scrittura.
     */
    fun leggiCoda(token: String, cartella: Cartella): FileCoda? {
        val meta = get("$BASE/drives/${cartella.driveId}/items/${cartella.folderId}:/pending.jsonl", token)
        if (meta.codice == 404) return null
        if (meta.codice !in 200..299) throw Errore(meta.codice, "Graph ${meta.codice}: ${messaggio(meta.testo)}")
        val item = JSONObject(meta.testo)
        val download = item.optString("@microsoft.graph.downloadUrl")
        val testo = if (item.optLong("size") == 0L || download.isEmpty()) "" else {
            val r = get(download, null)
            if (r.codice !in 200..299) throw Errore(r.codice, "download della coda: HTTP ${r.codice}")
            r.testo
        }
        return FileCoda(
            testo      = testo,
            etag       = item.optString("eTag"),
            dimensione = item.optLong("size"),
            modificato = item.optString("lastModifiedDateTime")
        )
    }
}
