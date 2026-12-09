package com.example.luca_wallet

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Le poche chiamate a Microsoft Graph che servono alla coda: trovare la cartella del DB e
 * leggere il file. HTTP nudo (HttpURLConnection + org.json), nessuna libreria in più.
 * Tutto BLOCCANTE: da Dispatchers.IO o da un worker.
 */
object Graph {

    private const val BASE = "https://graph.microsoft.com/v1.0"

    /** Una cartella di OneDrive, indirizzata per id: resta valida anche se il file dentro rinasce. */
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

    /** "/drive/root:/Documents/Luca_Money_Manager" → "/Documents/Luca_Money_Manager". */
    private fun percorsoLeggibile(path: String?): String =
        path?.substringAfter("root:", "")?.ifEmpty { "/" } ?: "/"

    /**
     * Le cartelle che contengono un file con questo nome esatto (il DB): la coda va accanto al
     * DB, perché è lì che il desktop la cerca. Più risultati → sceglie l'utente.
     */
    fun cartelleCon(token: String, nomeFile: String): List<Cartella> {
        val q = Uri.encode(nomeFile.replace("'", "''"))
        val res = getOk("$BASE/me/drive/root/search(q='$q')?select=id,name,file,parentReference", token)
        val items = res.optJSONArray("value") ?: return emptyList()
        val out = mutableListOf<Cartella>()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (!item.has("file") || !item.optString("name").equals(nomeFile, ignoreCase = true)) continue
            val parent = item.optJSONObject("parentReference") ?: continue
            val driveId = parent.optString("driveId")
            val folderId = parent.optString("id")
            if (driveId.isEmpty() || folderId.isEmpty()) continue
            // La ricerca non sempre riporta il percorso: se manca lo si chiede alla cartella.
            val percorso = if (parent.has("path")) percorsoLeggibile(parent.optString("path"))
                           else percorsoCartella(token, driveId, folderId)
            out += Cartella(driveId, folderId, percorso)
        }
        return out.distinctBy { it.driveId to it.folderId }
    }

    private fun percorsoCartella(token: String, driveId: String, folderId: String): String = try {
        val f = getOk("$BASE/drives/$driveId/items/$folderId?select=name,parentReference", token)
        val sopra = percorsoLeggibile(f.optJSONObject("parentReference")?.optString("path"))
        (if (sopra == "/") "" else sopra) + "/" + f.optString("name")
    } catch (_: Exception) { "(percorso non disponibile)" }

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
