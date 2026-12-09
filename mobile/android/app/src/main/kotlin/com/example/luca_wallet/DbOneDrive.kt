package com.example.luca_wallet

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * La copia del DB sul telefono, scaricata via Graph dalla cartella scelta in Impostazioni: la
 * stessa cartella della coda ([CodaOneDrive.cartella]). Un posto solo per tutte e due, scelto a
 * mano, toccando il file del DB nel navigatore delle cartelle.
 *
 * Il DB si scarica solo quando è cambiato: il confronto è sul cTag, che cambia col contenuto.
 * Il file nuovo si scarica a parte, si verifica (dimensione, si apre come SQLite) e solo allora
 * prende il posto della copia vecchia, con un rename: un download a metà non lascia mai il
 * telefono senza DB.
 *
 * Tutto BLOCCANTE: da Dispatchers.IO o da un worker.
 */
object DbOneDrive {

    private const val PREFS = "luca_wallet"

    enum class Esito { PRIMA_COPIA, AGGIORNATO, INVARIATO }

    /** Il DB non sta più nella cartella scelta (spostato, rinominato, cartella eliminata). */
    class NonTrovato(msg: String) : Exception(msg)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Nome del file DB nella cartella (es. `luca.db`). Ripiega sul nome della copia locale per
     * chi aveva scelto la cartella prima che il nome si salvasse a parte.
     */
    fun nome(context: Context): String? =
        prefs(context).getString("od_db_nome", null)
            ?: DbHelper.getSavedPath(context)?.substringAfterLast('/')

    /** Cartella e DB scelti: il telefono sa da dove leggere e dove scrivere. */
    fun configurato(context: Context): Boolean =
        CodaOneDrive.cartella(context) != null && nome(context) != null

    /**
     * Salva la scelta fatta in Impostazioni. Cambiando cartella, ciò che il telefono sapeva della
     * coda di prima (copia letta, movimenti inviati) si dimentica: descrive un altro file, e la
     * riconciliazione rimanderebbe nella cartella nuova righe che appartengono a quella vecchia.
     * L'outbox invece resta: sono movimenti mai partiti, e partono verso la cartella scelta.
     */
    fun salvaScelta(context: Context, cartella: Graph.Cartella, nomeDb: String) {
        val prima = CodaOneDrive.cartella(context)
        if (prima != null && (prima.driveId != cartella.driveId || prima.folderId != cartella.folderId)) {
            PendingQueue.dimenticaCoda(context)
        }
        CodaOneDrive.salvaCartella(context, cartella)
        // Senza firma il prossimo controllo riscarica: anche con lo stesso nome, è un altro file.
        prefs(context).edit().putString("od_db_nome", nomeDb).remove("od_db_firma").apply()
    }

    /** Scollegando l'account: cartella e DB si dimenticano, la copia locale resta da consultare. */
    fun dimentica(context: Context) {
        CodaOneDrive.salvaCartella(context, null)
        PendingQueue.dimenticaCoda(context)
        prefs(context).edit().remove("od_db_nome").remove("od_db_firma").apply()
    }

    /** Quando la copia locale è stata vista l'ultima volta uguale a quella su OneDrive (ms), 0 se mai. */
    fun ultimaVerifica(context: Context): Long = prefs(context).getLong("od_db_verificato", 0L)

    private val lock = Any()

    /**
     * Allinea la copia locale col DB su OneDrive, scaricandolo solo se è cambiato. Lancia
     * [OneDriveAuth.LoginRichiesto], [NonTrovato], o un'eccezione di rete/Graph: in tutti i casi
     * la copia locale resta quella di prima.
     */
    fun aggiorna(context: Context): Esito = synchronized(lock) {
        val cartella = CodaOneDrive.cartella(context)
            ?: throw Exception("Nessun DB scelto: Impostazioni → OneDrive → Scegli il DB")
        val nome = nome(context)
            ?: throw Exception("Nessun DB scelto: Impostazioni → OneDrive → Scegli il DB")
        val token = OneDriveAuth.token(context)
        val remoto = Graph.fileNellaCartella(token, cartella, nome)
            ?: throw NonTrovato("$nome non c'è più in ${cartella.percorso}: sceglilo di nuovo da Impostazioni")

        val locale = File(context.filesDir, nome)
        val p = prefs(context)
        if (locale.exists() && remoto.firma.isNotEmpty() && remoto.firma == p.getString("od_db_firma", null)) {
            p.edit().putLong("od_db_verificato", System.currentTimeMillis()).apply()
            return Esito.INVARIATO
        }
        if (remoto.download.isEmpty()) throw Exception("OneDrive non ha dato l'indirizzo per scaricare $nome")

        val tmp = File(context.filesDir, "$nome.download")
        try {
            Graph.scarica(remoto.download, tmp)
            if (tmp.length() != remoto.dimensione) {
                throw Exception("download di $nome incompleto: ${tmp.length()} byte su ${remoto.dimensione}")
            }
            // Si apre come SQLite prima di sostituire: un file che non lo è non prende il posto di una copia buona.
            SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use { it.moveToFirst() }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }

        val primaCopia = !locale.exists()
        // Residui SQLite della copia vecchia: un -journal accanto al file nuovo verrebbe preso per suo.
        for (s in listOf("-journal", "-wal", "-shm")) File(locale.path + s).delete()
        // Rename sullo stesso filesystem: atomico. Una connessione aperta sulla copia vecchia
        // continua a leggere quella finché DbHelper non la riapre.
        if (!tmp.renameTo(locale)) {
            tmp.delete()
            throw Exception("non riesco a sostituire la copia locale di $nome")
        }
        // Una copia di un altro DB (scelta cambiata) non serve più a nessuno.
        val vecchio = DbHelper.getSavedPath(context)
        if (vecchio != null && vecchio != locale.path) {
            for (s in listOf("", "-journal", "-wal", "-shm")) File(vecchio + s).delete()
        }
        DbHelper.usaFile(context, locale.path)
        p.edit()
            .putString("od_db_firma", remoto.firma)
            .putLong("od_db_verificato", System.currentTimeMillis())
            .apply()
        return if (primaCopia) Esito.PRIMA_COPIA else Esito.AGGIORNATO
    }
}
