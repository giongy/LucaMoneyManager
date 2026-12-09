package com.example.luca_wallet

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

object DbHelper {

    data class Account(
        val id: Int,
        val name: String,
        val icon: String,
        val color: String,
        val balance: Double,
        val currency: String,
        val isFavorite: Boolean
    )

    data class Category(
        val id: Int,
        val displayName: String  // "Macro: Sottocategoria"
    )

    private var db: SQLiteDatabase? = null
    @Volatile private var localPath: String? = null

    /**
     * La copia locale è stata sostituita (DbOneDrive): la connessione aperta legge ancora la
     * vecchia, e si riapre alla prossima query invece che subito, per non chiuderla sotto i
     * piedi di una lettura in corso su un altro thread.
     */
    @Volatile private var daRiaprire = false

    /** True se il DB è stato configurato (path noto), indipendentemente dalla connessione aperta. */
    val isConfigured: Boolean get() = localPath != null

    val currentFilename: String? get() = localPath?.substringAfterLast('/')

    /**
     * Apre la copia locale salvata se in questo processo non è ancora aperta. Serve a chi può
     * partire per primo in un processo nuovo: il widget, o l'inserimento aperto dal widget.
     */
    fun apriSeServe(context: Context) {
        if (isConfigured) return
        val path = getSavedPath(context) ?: return
        if (File(path).exists()) openDb(path)
    }

    /** La copia locale è stata (ri)scaricata in [path]: la si usa da ora, riaprendo la connessione. */
    @Synchronized
    fun usaFile(context: Context, path: String) {
        savePath(context, path)
        localPath = path
        daRiaprire = true
    }

    /**
     * Gli id delle righe di coda che la copia del DB sul telefono ha già importato (tabella
     * `imported_pending`, scritta dal desktop). È il criterio con cui PendingQueue decide cosa
     * contare nel saldo. Connessione propria in sola lettura: la chiama anche il worker, quando
     * la connessione principale non è aperta.
     *
     * @return null se non si può dire (DB non scelto, tabella assente, file in riscrittura):
     *         il chiamante ricade sul flag `applied` della coda.
     */
    fun importati(context: Context): Set<String>? {
        val path = localPath ?: getSavedPath(context) ?: return null
        return try {
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { tmp ->
                tmp.rawQuery("SELECT id FROM imported_pending", null).use { c ->
                    buildSet { while (c.moveToNext()) c.getString(0)?.let { add(it) } }
                }
            }
        } catch (_: Exception) { null }
    }

    // ── Preferences ───────────────────────────────────────────────────────────

    /** Dove sta la copia locale del DB (in `filesDir`, col nome del file su OneDrive). */
    private fun savePath(context: Context, path: String) {
        context.getSharedPreferences("luca_wallet", Context.MODE_PRIVATE).edit()
            .putString("db_path", path)
            .remove("db_content_uri")   // il vecchio indirizzo SAF del DB: non si usa più
            .apply()
    }

    fun getSavedPath(context: Context): String? =
        context.getSharedPreferences("luca_wallet", Context.MODE_PRIVATE)
            .getString("db_path", null)

    // ── Connessione ───────────────────────────────────────────────────────────

    /** Apre la copia locale in [path]. Null se riuscito, altrimenti il messaggio d'errore. */
    fun openDb(path: String): String? {
        return try {
            closeDb()
            localPath = path
            ensureOpen()
            null
        } catch (e: Exception) {
            localPath = null
            db = null
            "Errore apertura DB:\n${e.message}"
        }
    }

    /**
     * Apre la connessione se chiusa (o se la copia locale è stata sostituita), senza andare in
     * rete: la copia la scarica [DbOneDrive].
     * READ-ONLY: Android non scrive mai il DB (i movimenti vanno nella coda pending.jsonl, vedi
     * PendingQueue), e su una copia privata non c'è niente da proteggere.
     */
    @Synchronized
    fun ensureOpen() {
        if (daRiaprire) {
            db?.close()
            db = null
            daRiaprire = false
        }
        if (db?.isOpen == true) return
        val path = localPath ?: throw Exception("Database non configurato")
        db = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
    }

    /** Chiude la connessione e rimuove file WAL/SHM residui. */
    @Synchronized
    fun closeDb() {
        db?.close()
        db = null
        localPath?.let { path ->
            for (suffix in listOf("-wal", "-shm")) {
                File(path + suffix).delete()
            }
        }
    }

    // ── Queries ───────────────────────────────────────────────────────────────

    /**
     * Conti preferiti con saldo. Il saldo include il DELTA delle transazioni ancora in coda
     * (PendingQueue): se sei in vacanza e hai inserito 2 spese non ancora importate dal desktop,
     * il conto le mostra già scalate. Passare context per leggere la coda.
     */
    fun getFavoriteAccounts(context: Context): List<Account> {
        if (!isConfigured) return emptyList()
        ensureOpen()
        val base = db!!.rawQuery("""
            SELECT a.id, a.name, a.icon, a.color, a.currency, a.initial_balance,
                COALESCE(SUM(
                    CASE
                        WHEN t.type='income'                               THEN  t.amount
                        WHEN t.type='expense'                              THEN -t.amount
                        WHEN t.type='transfer' AND t.account_id    = a.id  THEN -t.amount
                        WHEN t.type='transfer' AND t.to_account_id = a.id  THEN  t.amount
                        ELSE 0
                    END
                ), 0) AS movements
            FROM accounts a
            LEFT JOIN transactions t ON t.account_id = a.id OR t.to_account_id = a.id
            WHERE a.is_favorite = 1 AND a.is_closed = 0
            GROUP BY a.id
            ORDER BY a.name ASC
        """.trimIndent(), null).use { c ->
            buildList {
                while (c.moveToNext()) add(Account(
                    id         = c.getInt(0),
                    name       = c.getString(1) ?: "",
                    icon       = c.getString(2) ?: "🏦",
                    color      = c.getString(3) ?: "#58a6ff",
                    currency   = c.getString(4) ?: "EUR",
                    balance    = c.getDouble(5) + c.getDouble(6),
                    isFavorite = true
                ))
            }
        }
        // Somma il delta delle pendenti non ancora importate (saldo "come sarà" dopo l'import).
        // Una sola lettura della coda per tutti i conti → saldi coerenti tra loro.
        val deltas = PendingQueue.deltasByAccount(context)
        return base.map { it.copy(balance = it.balance + (deltas[it.id] ?: 0.0)) }
    }

    fun getAllAccounts(): List<Account> {
        if (!isConfigured) return emptyList()
        ensureOpen()
        return db!!.rawQuery("""
            SELECT id, name, icon, color, currency, is_favorite
            FROM accounts WHERE is_closed = 0
            ORDER BY is_favorite DESC, name ASC
        """.trimIndent(), null).use { c ->
            buildList {
                while (c.moveToNext()) add(Account(
                    id         = c.getInt(0),
                    name       = c.getString(1) ?: "",
                    icon       = c.getString(2) ?: "🏦",
                    color      = c.getString(3) ?: "#58a6ff",
                    currency   = c.getString(4) ?: "EUR",
                    balance    = 0.0,
                    isFavorite = c.getInt(5) == 1
                ))
            }
        }
    }

    /**
     * Sottocategorie proponibili in inserimento. Da telefono se ne usano poche (spesa, benzina,
     * bar): sul desktop si marcano con `categories.mobile_favorite` e qui si mostrano solo quelle,
     * così l'elenco resta corto. Se non ne è marcata nessuna — o il DB è ancora a uno schema
     * precedente alla v23, senza quella colonna — si ricade sull'elenco completo: meglio scorrere
     * che restare senza categorie.
     */
    fun getSubCategories(type: String): List<Category> {
        if (!isConfigured) return emptyList()
        ensureOpen()
        val favorites = try { querySubCategories(type, onlyMobile = true) }
                        catch (_: Exception) { emptyList() }   // colonna assente: DB pre-v23
        return favorites.ifEmpty { querySubCategories(type, onlyMobile = false) }
    }

    /** Tutte le sottocategorie del tipo, marcate o no: le "Altre…" dell'inserimento. */
    fun getAllSubCategories(type: String): List<Category> {
        if (!isConfigured) return emptyList()
        ensureOpen()
        return querySubCategories(type, onlyMobile = false)
    }

    private fun querySubCategories(type: String, onlyMobile: Boolean): List<Category> {
        val mobileFilter = if (onlyMobile) "AND c.mobile_favorite = 1" else ""
        return db!!.rawQuery("""
            SELECT c.id, c.name, p.name
            FROM categories c
            JOIN categories p ON c.parent_id = p.id
            WHERE c.type = ? $mobileFilter
            ORDER BY p.name ASC, c.name ASC
        """.trimIndent(), arrayOf(type)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val name   = c.getString(1) ?: ""
                    val parent = c.getString(2) ?: ""
                    add(Category(c.getInt(0), "$parent: $name"))
                }
            }
        }
    }

    /** Mappa id → "Macro: Sottocategoria" per tutte le categorie (per risolvere le pendenti). */
    fun getAllCategoryNames(): Map<Int, String> {
        if (!isConfigured) return emptyMap()
        ensureOpen()
        return db!!.rawQuery("""
            SELECT c.id, c.name, p.name
            FROM categories c
            LEFT JOIN categories p ON c.parent_id = p.id
        """.trimIndent(), null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val name   = c.getString(1) ?: ""
                    val parent = c.getString(2)
                    put(c.getInt(0), if (parent != null) "$parent: $name" else name)
                }
            }
        }
    }

}
