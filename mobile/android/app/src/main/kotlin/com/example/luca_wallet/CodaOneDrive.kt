package com.example.luca_wallet

import android.content.Context

/**
 * La coda `pending.jsonl` su OneDrive, raggiunta via Graph invece che attraverso l'app OneDrive
 * (che dal 2026-12-09 la dichiara non scrivibile: vedi docs/DISEGNO_CODA_GRAPH.md).
 *
 * FASE 1 — sola lettura: ricorda in quale cartella sta il DB e legge la coda da lì. Invio,
 * outbox e annullamento arrivano nella fase 2; fino ad allora la scrittura resta quella SAF di
 * [PendingQueue].
 *
 * La cartella si ricorda per id (drive + cartella), non per id del file: se il desktop ricrea
 * `pending.jsonl`, l'indirizzo resta valido.
 */
object CodaOneDrive {

    private const val PREFS = "luca_wallet"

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
}
