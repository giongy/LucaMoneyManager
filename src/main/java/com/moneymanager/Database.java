package com.moneymanager;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Strato di accesso ai dati: incapsula tutte le query JDBC verso SQLite.
 * Espone i metodi richiamati da {@link Bridge#dispatch} (conti, categorie, transazioni,
 * budget, pianificate, portafoglio, note, statistiche, manutenzione DB, ecc.).
 * Gestisce inoltre creazione schema ({@link #initSchema}), migrazioni ({@link #migrate})
 * e dati di default ({@link #seedDefaultData}).
 *
 * Nota: usa una singola {@link Connection} non thread-safe, condivisa da più thread —
 * il thread UI di JCEF ({@link Bridge#onQuery}), i virtual thread del {@link WebServer},
 * l'EDT Swing (tray/iconify/backup) e il thread del timer di auto-release. La sicurezza
 * NON deriva quindi dalla serializzazione delle chiamate, ma da questa invariante:
 *
 *   1. {@code conn} si legge e si scrive SOLO sotto il lock di questa istanza;
 *   2. la connessione si chiude SOLO da {@link #close()} (unico punto);
 *   3. {@link #close()} non chiude se c'è lavoro in volo ({@link #activeQueries} &gt; 0).
 *
 * Le query vere e proprie girano invece FUORI dal lock (vedi {@link #beginQuery()}), per
 * non serializzarle: è per questo che serve il contatore oltre al {@code synchronized}.
 */
public class Database {

    // volatile: letto senza lock da isOpen(), che il polling del tray chiama ogni 2s
    private volatile Connection conn;
    private String currentDbPath;
    private final Giornale logger;

    // ── Lock di scrittura ─────────────────────────────────────────────────────
    // Tenuto per TUTTA l'operazione (dalla prima scrittura alla fine della richiesta), non per
    // il singolo statement. Serve a due cose che prima non erano garantite:
    //   1. un solo scrittore per volta — il giornale assegna le righe catturate con
    //      `WHERE op_id IS NULL`, e due operazioni concorrenti se le ruberebbero a vicenda;
    //   2. atomicità del gesto — fino alla 1.26.0 solo le scritture dentro inTx erano
    //      serializzate; due execute() nude potevano incrociarsi con una transazione altrui
    //      e finirci dentro.
    //
    // ⚠️ ORDINE DI ACQUISIZIONE, non negoziabile: **lockScrittura PRIMA del monitor** di questa
    // istanza, mai il contrario. Un metodo `synchronized` che poi prendesse il lock si
    // bloccherebbe contro chi tiene il lock e aspetta il monitor (beginQuery, close, …). È il
    // motivo per cui reconnect/backup/restoreBackup/withExclusiveAccess sono stati divisi in un
    // guscio pubblico che prende il lock e un corpo privato `synchronized`.
    private final java.util.concurrent.locks.ReentrantLock lockScrittura =
            new java.util.concurrent.locks.ReentrantLock();

    // ── Auto-release del lock per la sync OneDrive ────────────────────────────
    // Il file SQLite è condiviso via OneDrive con Android. Finché il desktop tiene
    // aperta la Connection, il file è lockato su Windows e OneDrive non può scaricare
    // la versione modificata dal telefono → crea un file di conflitto (luca-NOMEPC.db)
    // e i due dispositivi divergono. Per evitarlo chiudiamo la connessione dopo un
    // periodo di inattività (idle) e la riapriamo in modo trasparente alla prossima
    // query (vedi ensureOpen()). Così la finestra in cui il lock è attivo si riduce
    // ai pochi secondi attorno a ogni operazione, invece di durare tutta la sessione.
    private static final long IDLE_RELEASE_MS = 20_000;  // 20s senza query → chiudi il lock

    /**
     * Aliquota fiscale di default sulle cedole obbligazionarie (%), usata quando la posizione
     * non ne specifica una propria. 12,5% è l'aliquota italiana sui titoli di Stato e
     * equiparati; per gli altri bond va impostata a mano sulla posizione (di norma 26%).
     *
     * Era ripetuta letterale in 3 punti Java: cambiarla richiedeva di trovarli tutti, e uno
     * dimenticato avrebbe prodotto cedole nette diverse a seconda del percorso di calcolo.
     * ⚠️ Esiste una QUARTA occorrenza, il `DEFAULT 12.5` della colonna `portfolio.coupon_tax`
     * in initSchema: quella è SQL, non può leggere questa costante e va tenuta allineata a mano.
     */
    private static final double DEFAULT_COUPON_TAX = 12.5;

    /**
     * Valore di mercato di una posizione, come espressione SQL sulla tabella `portfolio p`.
     *
     * Prezzo usato: `current_price` se valorizzato, altrimenti `avg_price` (NULLIF(...,0)
     * tratta lo 0 come "non impostato"). Le OBBLIGAZIONI quotano in percentuale del nominale,
     * quindi si divide per 100; azioni ed ETF quotano per unità e si moltiplicano soltanto.
     *
     * Era ripetuta letterale in 4 query (saldo dei conti, riepilogo del singolo conto,
     * statistiche dashboard ×2). Con 4 copie, correggere la formula in una sola avrebbe fatto
     * divergere il saldo di un conto investimenti dal patrimonio totale mostrato in dashboard:
     * due numeri diversi per lo stesso portafoglio, senza alcun segnale.
     *
     * ⚠️ Restano volutamente distinte le altre due espressioni simili, che NON calcolano la
     * stessa cosa: `bond THEN quantity ELSE 0` (nominale obbligazioni) e
     * `bond THEN …/100 ELSE 0` (valore di mercato delle sole obbligazioni).
     */
    private static final String SQL_POSITION_MARKET_VALUE =
            "CASE WHEN p.asset_type='bond' " +
            "     THEN p.quantity * COALESCE(NULLIF(p.current_price,0), p.avg_price) / 100.0 " +
            "     ELSE p.quantity * COALESCE(NULLIF(p.current_price,0), p.avg_price) END";
    private final java.util.Timer idleTimer = new java.util.Timer("db-idle-release", true);
    // Numero di query attualmente in esecuzione (executeQuery/executeUpdate in volo). Finché è
    // > 0 l'auto-release NON deve chiudere la connessione, altrimenti la query in volo esplode
    // con "database connection closed". Le query girano fuori dal lock synchronized (per non
    // serializzarle), quindi il timer non può escluderle col solo synchronized: si coordina
    // con questo contatore. Incrementato in beginQuery() prima della query, decrementato in
    // endQuery() nel finally; il timer richiude solo quando torna a 0 (o si riprogramma se
    // ancora in uso). Lo controlla anche close(): la chiusura manuale (tray/iconify/"Chiudi"
    // dal web) passa dallo stesso punto e non deve poter troncare una query o una transazione.
    // Nota: inTx() tiene il contatore alzato per TUTTA la transazione, non solo per i singoli
    // statement, altrimenti fra uno statement e l'altro tornerebbe a 0 e la guardia non
    // vedrebbe la transazione aperta.
    private int activeQueries = 0;
    private java.util.TimerTask pendingRelease;
    // Default false: mentre l'app è aperta in foreground sei l'unico a scrivere (il telefono
    // accoda su pending.jsonl, non tocca il DB), quindi tenere il lock non crea conflitti e il
    // rilascio idle a metà lavoro causava refresh a sorpresa. L'auto-release si abilita solo
    // quando la finestra va in background (minimizzata/tray, vedi MainWindow.windowIconified/
    // windowClosing) e si ridisabilita al ritorno in foreground.
    //
    // Tre variabili invece di una, per tenere separate due cose che prima si sovrascrivevano:
    //   - autoReleaseWanted  = la PREFERENZA (finestra in foreground/background), da setAutoRelease
    //   - autoReleaseSuspend = quante sospensioni temporanee sono in corso (inTx, backup,
    //     restoreBackup, withExclusiveAccess), via suspend/resumeAutoRelease
    //   - autoReleaseEnabled = lo stato EFFETTIVO letto dal timer = wanted && suspend == 0
    // Il contatore sostituisce il vecchio "salva e ripristina il valore precedente", che non era
    // rientrante: due sospensioni sovrapposte lasciavano l'auto-release spento per il resto della
    // sessione, e il lock su OneDrive non veniva più rilasciato.
    private volatile boolean autoReleaseEnabled = false;
    private boolean autoReleaseWanted  = false;
    private int     autoReleaseSuspend = 0;

    // Rilevamento modifiche esterne: quando la connessione viene chiusa (idle/tray/iconify)
    // salviamo mtime + dimensione del file. Alla riapertura via ensureOpen() li confrontiamo:
    // se OneDrive ha sostituito il file (modifica dal telefono/altro PC) cambiano → invochiamo
    // externalChangeCallback che fa ricaricare i dati nel frontend. Copre il caso "app in primo
    // piano ferma mentre il telefono scrive", che non genera alcun evento di finestra.
    // La dimensione oltre all'mtime taglia i falsi positivi: OneDrive spesso "tocca" il file
    // (re-touch dell'mtime, re-download identico) senza cambiarne il contenuto → mtime diverso
    // ma size uguale ⇒ nessun refresh a sorpresa. Consideriamo modifica esterna solo se cambia
    // almeno la dimensione (un cambio reale di dati SQLite quasi sempre cambia la size del file;
    // per gli edge case a size identica il refresh in place della pagina resta comunque corretto
    // ma non lo forziamo, per non disturbare l'utente su ogni tocco di OneDrive).
    private long lastClosedMtime = -1;
    private long lastClosedSize  = -1;
    private Runnable externalChangeCallback;

    /** Apre il DB e prepara lo schema: crea tabelle, applica migrazioni e dati di default. */
    public Database(String dbPath) throws SQLException {
        currentDbPath = dbPath;
        logger = new Giornale(this);
        conn = openConnection(dbPath);
        avvia(dbPath, "AVVIO");
    }

    /**
     * Prepara lo schema dentro UNA sola operazione del giornale.
     *
     * <p>Non è un dettaglio: {@code initSchema} e {@code migrate} possono toccare dati (i tag di
     * sistema, il backfill delle chiavi di categoria), e i trigger di cattura di una sessione
     * precedente sono già in piedi. Senza un'operazione dichiarata attorno, quelle righe
     * resterebbero con {@code op_id IS NULL} e verrebbero assegnate al <b>primo gesto
     * dell'utente</b>, che si ritroverebbe in cronologia modifiche che non ha fatto.</p>
     *
     * <p>⚠️ Su un DB già a posto qui non si scrive niente: nessuna scrittura ⇒ nessuna
     * transazione aperta ⇒ nessuna riga di {@code op_log}. L'avvio resta a costo zero, come
     * preteso dalla sezione "scrittura a vuoto" di CLAUDE.md.</p>
     */
    private void avvia(String dbPath, String etichetta) throws SQLException {
        // ⚠️ Può girare DENTRO una richiesta: il cambio di database arriva dal Bridge
        // (`reloadDb`). Il contesto di quella richiesta va messo da parte e rimesso, altrimenti
        // glielo rubiamo e le sue eventuali scritture successive resterebbero senza operazione.
        Giornale.Operazione esterna = logger.corrente();
        iniziaRichiesta(etichetta, "avvio");
        boolean ok = false;
        try {
            initSchema();
            migrate();
            logger.allineaTrigger();   // dopo migrate: le colonne devono essere quelle finali
            seedDefaultData();
            logger.log(etichetta, "db:" + dbPath);
            ok = true;
        } finally {
            terminaRichiesta(ok);
            logger.ripristina(esterna);
        }
    }

    /**
     * Rifiuta un'operazione che chiude e riapre il file DB mentre un gesto è a metà.
     *
     * <p>⚠️ Non è teoria: {@code close()} non chiude se {@code activeQueries > 0}, e
     * un'operazione aperta ne tiene uno alzato per tutta la sua durata. Il {@code close()} di
     * {@code reconnect}/{@code restoreBackup} diventerebbe allora un no-op silenzioso, e la
     * {@code openConnection} subito dopo lascerebbe la vecchia connessione <b>orfana</b>, con il
     * file handle aperto fino alla fine del processo — cioè il lock su OneDrive per sempre,
     * esattamente ciò che tutto l'auto-release esiste per evitare.</p>
     *
     * <p>Oggi i due {@code case} del Bridge non scrivono prima di arrivarci, quindi non
     * succede. Questa guardia serve al giorno in cui qualcuno ci aggiungerà una scrittura.</p>
     */
    private void vietaSeOperazioneAperta(String cosa) throws SQLException {
        Giornale.Operazione op = logger.corrente();
        if (op != null && op.aperta)
            throw new SQLException(cosa + " non è possibile mentre un'operazione è in corso"
                    + " ('" + op.metodo + "'): chiudi il gesto prima di sostituire il database.");
    }

    /**
     * Apre una connessione SQLite con la config scelta per la condivisione via OneDrive:
     * journal=DELETE e synchronous=FULL (massima sicurezza, niente WAL che non sopravvive
     * alla sync di rete), cache 16MB, temp in RAM, foreign key abilitati.
     */
    private static Connection openConnection(String dbPath) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.DELETE);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        config.setCacheSize(-16000);   // 16 MB di cache (default 2 MB)
        config.setTempStore(SQLiteConfig.TempStore.MEMORY); // tabelle temporanee in RAM
        config.enforceForeignKeys(true);
        return DriverManager.getConnection("jdbc:sqlite:" + dbPath, config.toProperties());
    }

    /**
     * Chiude il DB corrente e ne apre un altro (cambio file DB da Impostazioni).
     *
     * <p>Diviso in due per rispettare l'ordine dei lock: il guscio prende {@code lockScrittura}
     * (nessun'altra scrittura deve incrociarsi con un cambio di file), il corpo
     * {@code synchronized} riassegna {@code conn} senza incrociarsi con ensureOpen()/reopen().
     * Tenerli insieme in un metodo {@code synchronized} significherebbe prendere il monitor e
     * <i>poi</i> il lock — l'ordine che porta allo stallo.</p>
     */
    public void reconnect(String dbPath) throws SQLException {
        vietaSeOperazioneAperta("Cambiare database");
        lockScrittura.lock();
        try {
            preparaCambioDb(dbPath);
            avvia(dbPath, "DB CAMBIATO");
        } finally {
            lockScrittura.unlock();
        }
    }

    /** Chiude il DB corrente, sposta il puntatore sul nuovo file e apre la connessione. */
    private synchronized void preparaCambioDb(String dbPath) throws SQLException {
        close();                 // punto unico di chiusura (null-safe, aggiorna la baseline)
        currentDbPath = dbPath;
        // La baseline mtime/size appena scritta da close() si riferisce al DB PRECEDENTE:
        // azzerala, altrimenti il confronto in ensureOpen() sul nuovo file segnalerebbe
        // una falsa "modifica esterna" al primo accesso.
        lastClosedMtime = -1;
        lastClosedSize  = -1;
        conn = openConnection(dbPath);
    }

    /** True se la connessione è aperta e valida. */
    public boolean isOpen() {
        try { return conn != null && !conn.isClosed(); }
        catch (SQLException e) { System.err.println("Database.isOpen: " + e.getMessage()); return false; }
    }

    // true quando il DB è stato chiuso ESPLICITAMENTE dall'utente (bottone "Chiudi" nel
    // web / tray), che deve restare chiuso finché non riapre a mano. Diverso dalla chiusura
    // idle/iconify (auto-release), che è temporanea: la prossima query riapre da sola.
    // Serve al frontend web per non mostrare il bottone "Apri" quando è solo idle.
    private volatile boolean manuallyClosed = false;

    /**
     * UNICO punto di chiusura della connessione: ci passano la chiusura al tray/iconify,
     * quella esplicita dell'utente, l'auto-release idle, reconnect e restoreBackup. Così
     * la baseline mtime/size per il rilevamento delle modifiche esterne viene aggiornata
     * sempre, e la guardia qui sotto vale per tutti.
     *
     * Non chiude se c'è lavoro in volo: chiudere sotto una query la fa esplodere con
     * "database connection closed", e chiudere sotto una transazione è peggio — SQLite
     * la rollbacka, ma gli statement successivi riaprono da soli (ensureOpen) in
     * autocommit e vengono scritti davvero, lasciando il record a metà. Se c'è lavoro in
     * volo non facciamo nulla: ci penserà l'auto-release, che endQuery() riprogramma alla
     * fine dell'ultima query (quindi al massimo IDLE_RELEASE_MS più tardi).
     *
     * Chiusura "temporanea": la prossima query riapre automaticamente (ensureOpen).
     */
    public synchronized void close() throws SQLException {
        if (activeQueries > 0) return;
        if (conn != null && !conn.isClosed()) {
            // PRAGMA optimize prima di chiudere: è la ricetta ufficiale SQLite per mantenere
            // aggiornate le statistiche in sqlite_stat1, che il query planner usa per scegliere
            // il piano giusto (serve in particolare al join con OR di getAccounts). Nel progetto
            // ANALYZE non gira mai da solo: esiste solo dbAnalyze(), da lanciare a mano dalla
            // Manutenzione. Di norma è un no-op velocissimo: fa lavoro solo se le statistiche
            // sono davvero stantie. Non deve MAI impedire la chiusura, che è il motivo per cui
            // siamo qui (rilasciare il lock del file per la sync OneDrive) → catch e si prosegue.
            try (var st = conn.createStatement()) {
                st.execute("PRAGMA optimize");
            } catch (SQLException e) {
                System.err.println("PRAGMA optimize saltato: " + e.getMessage());
            }
            conn.close();
            // baseline per rilevare modifiche esterne alla riapertura (mtime + dimensione)
            lastClosedMtime = fileMtime();
            lastClosedSize  = fileSize();
        }
    }

    /** Chiusura ESPLICITA dell'utente (bottone "Chiudi" web / tray): il DB resta chiuso e
     *  l'auto-release resta ininfluente finché non si riapre a mano ({@link #reopen}). */
    public synchronized void closeManual() throws SQLException {
        manuallyClosed = true;
        close();
    }

    /** True se il DB è chiuso perché l'utente l'ha chiuso a mano (non per idle/iconify). */
    public boolean isManuallyClosed() { return manuallyClosed && !isOpen(); }

    /** Riapre il DB dopo una chiusura esplicita (es. nascosto al tray per OneDrive).
     *  synchronized: senza lock può incrociarsi con ensureOpen() (che gira sui thread delle
     *  query) e aprire una SECONDA connessione; quella persa resterebbe orfana con il file
     *  handle aperto fino alla fine del processo, tenendo il lock su OneDrive per sempre e
     *  vanificando tutto l'auto-release. */
    public synchronized void reopen() throws SQLException {
        manuallyClosed = false;
        if (!isOpen()) conn = openConnection(currentDbPath);
    }

    /** Registra il callback invocato quando alla riapertura si rileva che il file DB
     *  è stato modificato esternamente (sync OneDrive). Impostato da App.java per far
     *  ricaricare i dati nel frontend. */
    public void setExternalChangeCallback(Runnable cb) { this.externalChangeCallback = cb; }

    /** mtime del file DB in millisecondi, o -1 se non leggibile. */
    private long fileMtime() {
        try { return Files.getLastModifiedTime(Path.of(currentDbPath)).toMillis(); }
        catch (IOException e) { return -1; }
    }

    /** Dimensione del file DB in byte, o -1 se non leggibile. */
    private long fileSize() {
        try { return Files.size(Path.of(currentDbPath)); }
        catch (IOException e) { return -1; }
    }

    /**
     * Garantisce che la connessione sia aperta prima di ogni accesso JDBC e
     * riarma il timer di rilascio idle. Chiamato all'inizio di ogni helper
     * ({@link #queryList}, {@link #execute}, {@link #executePlain}): rende
     * trasparente la riapertura dopo che il DB è stato chiuso per la sync OneDrive,
     * così l'auto-release non provoca mai una SQLException nel frontend.
     *
     * Alla riapertura confronta dimensione + mtime del file con i valori salvati alla chiusura:
     * consideriamo modifica esterna reale solo se cambia la DIMENSIONE (un cambio di dati SQLite
     * quasi sempre altera la size del file), così i "tocchi" di OneDrive che aggiornano solo
     * l'mtime senza cambiare il contenuto non generano falsi refresh. Se rilevata, invoca
     * externalChangeCallback per far ricaricare i dati stale nel frontend.
     */
    private synchronized void ensureOpen() throws SQLException {
        if (!isOpen()) {
            conn = openConnection(currentDbPath);
            manuallyClosed = false;  // riaperto (da una query): non più "chiuso a mano"
            boolean sizeChanged  = lastClosedSize  > 0 && fileSize()  != lastClosedSize;
            boolean mtimeChanged = lastClosedMtime > 0 && fileMtime() != lastClosedMtime;
            // ⚠️ Nessuno dei due rami scrive sul log delle operazioni. Ci scriveva ("DB
            // MODIFICATO ESTERNAMENTE" / "DB TOCCO ESTERNO") e si mordeva la coda: il .log sta
            // accanto al DB su OneDrive, quindi ogni tocco di OneDrive sul .db faceva scrivere
            // una riga, che obbligava OneDrive a ricaricare il .log intero (nessun delta su file
            // piccoli) — traffico generato dalla sola osservazione del traffico. In più quelle
            // due voci non sono in SYSTEM_ACTIONS, quindi contavano come modifiche di sessione:
            // un tocco esterno bastava a far scattare alla chiusura un backup dell'intero DB
            // senza che l'utente avesse cambiato nulla.
            if (sizeChanged) {
                lastClosedMtime = -1;  // consuma l'evento: evita callback ripetuti
                lastClosedSize  = -1;
                Runnable cb = externalChangeCallback;
                if (cb != null) cb.run();
            } else if (mtimeChanged) {
                // mtime cambiato ma size identica: quasi certamente un tocco di OneDrive senza
                // modifiche reali. Niente refresh — ma l'evento va consumato lo stesso, altrimenti
                // resterebbe armato e la prossima riapertura lo rivaluterebbe su valori stantii.
                lastClosedMtime = -1;
                lastClosedSize  = -1;
            }
        }
        scheduleIdleRelease();
    }

    /**
     * Marca l'inizio di una query: garantisce la connessione aperta e incrementa il contatore
     * delle query attive, così l'auto-release non può chiudere la connessione mentre la query
     * è in volo. Da bilanciare SEMPRE con {@link #endQuery()} in un finally. Ritorna la
     * connessione da usare (catturata sotto lock, per non leggere un campo che il timer potrebbe
     * azzerare in mezzo). Vedi {@link #activeQueries}.
     */
    private synchronized Connection beginQuery() throws SQLException {
        ensureOpen();       // apre se serve e riarma il timer idle
        activeQueries++;    // da qui l'auto-release non chiude finché non si decrementa
        return conn;
    }

    /** Marca la fine di una query e riarma il timer idle a partire da adesso (così i 20s di
     *  inattività contano dalla FINE dell'ultima query, non dal suo inizio). */
    private synchronized void endQuery() {
        if (activeQueries > 0) activeQueries--;
        scheduleIdleRelease();
    }

    /**
     * (Ri)programma la chiusura automatica della connessione dopo IDLE_RELEASE_MS
     * di inattività. Ogni nuova query annulla il task pendente e ne pianifica uno
     * nuovo, così il lock viene rilasciato solo quando il desktop è davvero fermo.
     * La chiusura gira sul thread del Timer, non su quello UI: è sicura perché la
     * prossima query riaprirà comunque la connessione via {@link #ensureOpen()}.
     */
    private synchronized void scheduleIdleRelease() {
        if (!autoReleaseEnabled) return;
        if (pendingRelease != null) pendingRelease.cancel();
        pendingRelease = new java.util.TimerTask() {
            @Override public void run() {
                synchronized (Database.this) {
                    // Non chiudere se una query è in volo: la chiuderebbe a metà ("database
                    // connection closed"). endQuery() riprogrammerà l'auto-release al termine.
                    // Guardia esplicita anche se close() ricontrolla la stessa condizione:
                    // dice a chi legge che il caso è previsto, e costa un confronto.
                    if (activeQueries > 0) return;
                    try {
                        // Il rilascio NON si annota sul log delle operazioni: sta accanto al DB
                        // su OneDrive, e questo è un evento di sfondo che l'utente non ha
                        // provocato. Vedi CLAUDE.md, "I due log e OneDrive".
                        if (autoReleaseEnabled && isOpen()) {
                            close();  // punto unico di chiusura: aggiorna anche la baseline
                        }
                    } catch (Throwable ex) {
                        // Throwable e non SQLException: qualsiasi eccezione che sfugge da run()
                        // TERMINA il thread del Timer, e da lì ogni schedule() successivo lancia
                        // IllegalStateException risalendo fino a beginQuery() → tutte le query
                        // dell'app fallirebbero fino al riavvio.
                        System.err.println("Errore auto-release DB: " + ex);
                    }
                }
            }
        };
        try {
            idleTimer.schedule(pendingRelease, IDLE_RELEASE_MS);
        } catch (IllegalStateException ex) {
            // Timer già terminato: non deve impedire l'esecuzione della query in corso.
            pendingRelease = null;
            System.err.println("Auto-release non riprogrammabile: " + ex.getMessage());
        }
    }

    /**
     * Abilita/disabilita l'auto-release idle del lock — è la PREFERENZA dell'utente/finestra
     * (foreground ⇒ off, background/tray ⇒ on), non una sospensione temporanea.
     * Per quelle si usa {@link #suspendAutoRelease()}/{@link #resumeAutoRelease()}.
     * Disabilitando si annulla anche l'eventuale task già pianificato.
     */
    public synchronized void setAutoRelease(boolean enabled) {
        autoReleaseWanted = enabled;
        applyAutoRelease();
    }

    /**
     * Sospende temporaneamente l'auto-release (backup, ripristino, transazione, VACUUM).
     *
     * Sostituisce il vecchio schema "salva il valore precedente e ripristinalo", che NON era
     * rientrante: con due sospensioni annidate o sovrapposte, l'interna salvava il `false`
     * scritto dall'esterna e alla fine lo ripristinava, lasciando l'auto-release **spento per
     * il resto della sessione** → il lock su OneDrive non veniva più rilasciato, cioè
     * esattamente il problema che l'auto-release esiste per evitare.
     *
     * Con il contatore, l'auto-release riparte solo quando l'ULTIMA sospensione è finita, e la
     * preferenza dell'utente resta in una variabile separata che le sospensioni non toccano:
     * se nel frattempo la finestra è andata in background, al termine si applica quel valore
     * (nuovo) e non quello fotografato all'inizio.
     *
     * Da usare sempre in coppia, con resume in un {@code finally}.
     */
    private synchronized void suspendAutoRelease() {
        autoReleaseSuspend++;
        applyAutoRelease();
    }

    /** Fine di una sospensione: riabilita solo se non ne restano altre in corso. */
    private synchronized void resumeAutoRelease() {
        if (autoReleaseSuspend > 0) autoReleaseSuspend--;
        applyAutoRelease();
    }

    /** Stato effettivo = preferenza dell'utente AND nessuna sospensione in corso. */
    private synchronized void applyAutoRelease() {
        autoReleaseEnabled = autoReleaseWanted && autoReleaseSuspend == 0;
        if (!autoReleaseEnabled && pendingRelease != null) {
            pendingRelease.cancel();
            pendingRelease = null;
        }
    }

    public String getDbPath() { return currentDbPath; }

    /** Versione della libreria SQLite in uso (mostrata in Impostazioni). */
    public String getSQLiteVersion() throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try (var st = c.createStatement();
             var rs = st.executeQuery("SELECT sqlite_version()")) {
            return rs.next() ? rs.getString(1) : "?";
        } finally {
            endQuery();
        }
    }

    /** True se in questa sessione sono state eseguite modifiche al DB. */
    public boolean hasModifications() { return logger.hasChanges(); }

    /** Azzera il marcatore di sessione dopo un backup, evitando backup ridondanti. */
    public void resetModifications() { logger.resetSession(); }

    /**
     * Backup <b>a caldo</b> del DB come nomedb_YYYY-MM-DD_HH-mm-ss.db.bak, mantenendo al
     * massimo maxBackups file.
     *
     * <p>Usa l'<b>Online Backup API</b> di SQLite, che il driver espone come comando esteso
     * {@code backup to <file>}: copia il database pagina per pagina <b>a connessione aperta</b>,
     * in modo coerente, senza chiuderla. Misurato sul DB vero: <b>24 ms</b>.</p>
     *
     * <p>Prima era {@code Files.copy} preceduto da {@code close()} per costringere SQLite a
     * consolidare il {@code -journal}, con dieci tentativi di attesa. ⚠️ Quel retry <b>non
     * poteva funzionare</b>: il metodo era {@code synchronized} e {@code Thread.sleep} non
     * rilascia il monitor, mentre {@code endQuery()} — l'unico che abbassa {@code activeQueries}
     * — è a sua volta {@code synchronized}. Si dormiva un secondo e si falliva. Con l'Online
     * Backup API il problema non esiste più: non c'è nessuna corsa col journal da vincere.</p>
     *
     * <p>⚠️ <b>Va eseguito fuori da ogni transazione.</b> Dentro, risponde {@code SQLITE_BUSY} e
     * <b>lascia un file di 0 byte</b> (misurato): senza la cancellazione nel {@code catch}
     * resterebbe in cartella un {@code .bak} troncato dall'aria innocente, che è esattamente il
     * file su cui conteresti il giorno del ripristino.</p>
     */
    public String backup(String backupDir, int maxBackups) throws IOException {
        // L'Online Backup API rifiuta dentro una transazione: meglio dirlo con un messaggio
        // leggibile che lasciare a SQLite un SQLITE_BUSY opaco.
        try { vietaSeOperazioneAperta("Il backup"); }
        catch (SQLException e) { throw new IOException(e.getMessage(), e); }
        // Guscio che prende lockScrittura PRIMA del monitor: è l'ordine unico di acquisizione
        // (vedi lockScrittura). Prima l'esclusione con le scritture la dava il solo
        // `synchronized` condiviso con inTx; ora che inTx non è più synchronized, senza questo
        // lock un backup potrebbe partire a metà di un'operazione.
        lockScrittura.lock();
        try {
            return backupInterno(backupDir, maxBackups);
        } finally {
            lockScrittura.unlock();
        }
    }

    private synchronized String backupInterno(String backupDir, int maxBackups) throws IOException {
        if (backupDir == null || backupDir.isBlank())
            throw new IOException("Cartella backup non configurata");

        Path src = Path.of(currentDbPath);
        if (!Files.exists(src))
            throw new IOException("File database non trovato: " + currentDbPath);

        Path dir = Path.of(backupDir);
        Files.createDirectories(dir);

        String baseName = src.getFileName().toString().replaceAll("\\.[^.]+$", "");
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        String backupName = baseName + "_" + timestamp + ".db.bak";
        Path dest = dir.resolve(backupName);

        // Auto-release sospeso per tutta la copia: il timer non deve chiudere la connessione
        // mentre l'Online Backup API la sta usando. Ripristinato nel finally.
        suspendAutoRelease();
        try {
            Connection c;
            try { c = beginQuery(); }
            catch (SQLException e) { throw new IOException("Database non apribile: " + e.getMessage(), e); }
            try (Statement st = c.createStatement()) {
                st.executeUpdate("backup to '" + sqlLiteral(dest) + "'");
            } catch (SQLException e) {
                // ⚠️ Un backup fallito lascia un file parziale (misurato: 0 byte su
                // SQLITE_BUSY). Va tolto, altrimenti resta un .bak troncato che sembra buono.
                try { Files.deleteIfExists(dest); } catch (IOException ignored) {
                    // se non si riesce a cancellarlo, l'eccezione sotto resta comunque il segnale
                }
                throw new IOException("Backup fallito: " + e.getMessage(), e);
            } finally {
                endQuery();
            }
        } finally {
            resumeAutoRelease();
        }
        logger.log("BACKUP ESEGUITO", "dest:" + dest);

        // Pulizia vecchi backup (ordine cronologico, elimina i più vecchi).
        // Il `.json` accanto non si scrive più dalla 1.26.0 — un .bak È un database e contiene
        // il proprio op_log — ma si continua a cancellarlo insieme al suo .bak, così i sidecar
        // rimasti dalle versioni precedenti se ne vanno da soli.
        if (maxBackups > 0) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, baseName + "_*.db.bak")) {
                List<Path> baks = new ArrayList<>();
                ds.forEach(baks::add);
                baks.sort(Comparator.comparing(Path::getFileName));
                while (baks.size() > maxBackups) {
                    Path old = baks.remove(0);
                    Files.deleteIfExists(old);
                    Files.deleteIfExists(old.resolveSibling(old.getFileName() + ".json"));
                }
            }
        }

        return dest.toAbsolutePath().toString();
    }

    /** Un percorso come letterale SQL: separatori normalizzati e apici raddoppiati.
     *  ⚠️ `backup to` prende il nome del file <b>dentro l'SQL</b>, non come parametro: senza
     *  raddoppiare gli apici, una cartella con un apostrofo nel nome (`D'Angelo`) spezzerebbe
     *  l'istruzione. */
    private static String sqlLiteral(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/').replace("'", "''");
    }

    /**
     * Elenca i file di backup trovati nella cartella configurata e in quella del DB, con
     * timestamp formattato e dimensione. Ordinati dal più recente.
     *
     * <p>Dalla 1.26.0 <b>non c'è più il sidecar {@code .json}</b> con le modifiche di sessione,
     * e nemmeno la gestione del sidecar corrotto: un {@code .bak} <b>è</b> un database SQLite e
     * contiene il proprio {@code op_log}, che si legge in sola lettura con
     * {@link #operazioniDelBackup(String, int)} quando si espande la voce in Cronologia. Una
     * fonte sola invece di due che possono divergere.</p>
     */
    public List<Map<String, Object>> listBackups(String backupDir) throws IOException {
        Path src = Path.of(currentDbPath);

        List<Path> searchDirs = new ArrayList<>();
        if (backupDir != null && !backupDir.isBlank()) searchDirs.add(Path.of(backupDir));
        searchDirs.add(src.getParent()); // directory del db come fallback

        List<Map<String, Object>> result = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
        DateTimeFormatter display = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

        for (Path dir : searchDirs) {
            if (!Files.isDirectory(dir) || seen.contains(dir)) continue;
            seen.add(dir);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.db.bak")) {
                for (Path f : ds) {
                    String name = f.getFileName().toString();
                    String ts = null;
                    String displayTs = name;
                    // Estrai timestamp dal nome tipo: luca_2026-03-23_05-24-33.db.bak
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("(\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2})").matcher(name);
                    if (m.find()) {
                        ts = m.group(1);
                        try { displayTs = LocalDateTime.parse(ts, fmt).format(display); } catch (Exception ignored) {}
                    }
                    var entry = new java.util.HashMap<String,Object>();
                    entry.put("name",      name);
                    entry.put("path",      f.toAbsolutePath().toString());
                    entry.put("timestamp", ts != null ? ts : "");
                    entry.put("displayTs", displayTs);
                    entry.put("size",      Files.size(f));
                    result.add(entry);
                }
            }
        }
        result.sort(Comparator.comparing(r -> ((String) r.get("timestamp")), Comparator.reverseOrder()));
        return result;
    }

    /**
     * Le operazioni registrate <b>dentro</b> un file di backup, lette in sola lettura.
     *
     * <p>È ciò che ha preso il posto del sidecar {@code .json}: un {@code .bak} è un database
     * SQLite con il suo {@code op_log}, quindi la domanda «cosa c'era dentro questo backup?»
     * si risponde aprendolo, non tenendo accanto un secondo file che può perdersi, corrompersi
     * o divergere.</p>
     *
     * <p>⚠️ Un backup <b>anteriore alla v27</b> non ha {@code op_log}: l'elenco torna vuoto e
     * non è un errore — è una storia che, quel giorno, non veniva ancora registrata.</p>
     */
    public List<Map<String, Object>> operazioniDelBackup(String backupPath, int limite) throws IOException {
        Path bak = Path.of(backupPath);
        if (!Files.exists(bak)) throw new IOException("File backup non trovato: " + backupPath);
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setReadOnly(true);   // un .bak non si tocca: è la copia su cui si conta
        int n = Math.max(1, Math.min(limite, 500));
        try (Connection c = DriverManager.getConnection(
                     "jdbc:sqlite:" + bak.toAbsolutePath().toString().replace('\\', '/'),
                     cfg.toProperties());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT ts, etichetta, dettaglio, stato FROM op_log WHERE tipo='utente'"
                     + " ORDER BY id DESC LIMIT " + n)) {
            return toList(rs);
        } catch (SQLException e) {
            System.err.println("Database.operazioniDelBackup: " + bak.getFileName() + ": " + e.getMessage());
            return List.of();
        }
    }

    /**
     * Ripristina un backup: archivia il DB corrente (suffisso _PRIMA-RIPRISTINO),
     * copia il backup al suo posto e riapre la connessione. In caso di errore fa
     * rollback automatico ripristinando il DB originale.
     */
    public Map<String, Object> restoreBackup(String backupPath, String backupDir) throws Exception {
        vietaSeOperazioneAperta("Ripristinare un backup");
        lockScrittura.lock();   // come backup(): il lock prima del monitor, mai il contrario
        try {
            return restoreBackupInterno(backupPath, backupDir);
        } finally {
            lockScrittura.unlock();
        }
    }

    private synchronized Map<String, Object> restoreBackupInterno(String backupPath, String backupDir) throws Exception {
        Path bak = Path.of(backupPath);
        if (!Files.exists(bak)) throw new IOException("File backup non trovato: " + backupPath);

        Path src = Path.of(currentDbPath);
        String baseName = src.getFileName().toString().replaceAll("\\.[^.]+$", "");
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));

        // Chiudi connessione prima di spostare il file. Niente auto-release per tutta
        // l'operazione: il file deve restare sotto il nostro controllo mentre lo spostiamo.
        suspendAutoRelease();
        try {
            close();   // NB: non azzeriamo conn — una Connection chiusa fa già isOpen()==false,
                       // mentre conn=null farebbe esplodere con NPE chi la legge (es. il timer).

            // Sposta il db corrente nella cartella backup con nome che evidenzia che era il "vero" db
            Path archiveDir = (backupDir != null && !backupDir.isBlank()) ? Path.of(backupDir) : src.getParent();
            Files.createDirectories(archiveDir);
            String archiveName = baseName + "_PRIMA-RIPRISTINO_" + timestamp + ".db.bak";
            Path archive = archiveDir.resolve(archiveName);
            Files.move(src, archive, StandardCopyOption.REPLACE_EXISTING);

            try {
                // Copia il backup al posto del db corrente
                Files.copy(bak, src, StandardCopyOption.REPLACE_EXISTING);

                // Riapri la connessione
                conn = openConnection(currentDbPath);
                initSchema();
                migrate();
            } catch (Exception e) {
                // Rollback: ripristina il db originale
                try {
                    if (Files.exists(src)) Files.delete(src);
                    Files.move(archive, src, StandardCopyOption.REPLACE_EXISTING);
                    conn = openConnection(currentDbPath);
                } catch (Exception rollbackEx) {
                    throw new IOException("Ripristino fallito e rollback non riuscito. " +
                        "Il database originale è in: " + archive.toAbsolutePath(), rollbackEx);
                }
                throw new IOException("Ripristino fallito: " + e.getMessage() +
                    ". Database originale ripristinato automaticamente.", e);
            }

            // Il file è cambiato sotto di noi: azzera la baseline scritta da close(), altrimenti
            // il primo ensureOpen() sul DB ripristinato segnalerebbe una falsa modifica esterna.
            lastClosedMtime = -1;
            lastClosedSize  = -1;

            logger.log("RIPRISTINO BACKUP",
                    "sorgente:" + backupPath,
                    "db-archiviato:" + archive.toAbsolutePath());

            return Map.of("ok", true, "archived", archive.toAbsolutePath().toString());
        } finally {
            resumeAutoRelease();
        }
    }

    // ─── Operazioni del giornale ──────────────────────────────────────────────

    /**
     * Dichiara l'inizio di una richiesta. <b>Non scrive niente</b>: una lettura non deve
     * costare una riga di giornale, e su OneDrive costerebbe il ricaricamento dell'intero
     * file. L'operazione vera nasce alla prima scrittura ({@link #apriOperazioneSeServe()}).
     */
    public void iniziaRichiesta(String metodo, String origine) {
        logger.iniziaRichiesta(metodo, origine);
    }

    /**
     * Chiude la richiesta: materializza l'operazione (se ha cambiato dati) e conclude la
     * transazione. Da chiamare sempre, anche quando la richiesta è fallita — con
     * {@code ok=false} si annulla tutto il gesto invece di lasciarlo a metà.
     */
    public void terminaRichiesta(boolean ok) {
        try {
            chiudiOperazione(ok);
        } catch (SQLException e) {
            System.err.println("Database.terminaRichiesta: " + e.getMessage());
        } finally {
            logger.fineRichiesta();
        }
    }

    /**
     * Apre l'operazione se non lo è già: prende il lock di scrittura e la transazione che
     * copriranno tutto il gesto.
     *
     * <p>Chiamato da ogni scrittura ({@code execute}, {@code executePlain}, {@code executeRaw},
     * {@code inTx}). Se la scrittura avviene fuori da una richiesta dichiarata (avvio,
     * manutenzione, uno strumento) apre un'operazione <b>implicita</b>, che chi l'ha aperta
     * chiuderà subito dopo: senza, le righe catturate dai trigger resterebbero con
     * {@code op_id IS NULL} e finirebbero assegnate al gesto successivo — cioè a quello
     * sbagliato.</p>
     *
     * <p>⚠️ <b>Chiude l'operazione solo chi ha creato il contesto.</b> Una scrittura dentro una
     * richiesta dichiarata apre la transazione ma non la chiude: la chiude il confine della
     * richiesta ({@link #terminaRichiesta}). Altrimenti la prima scrittura committerebbe a metà
     * gesto e il resto della richiesta proseguirebbe in autocommit — e un gesto solo
     * comparirebbe in cronologia come più operazioni.</p>
     *
     * @return true se questa chiamata ha creato un contesto <b>implicito</b>, e deve quindi
     *         chiuderlo lei
     */
    private boolean apriOperazioneSeServe() throws SQLException {
        Giornale.Operazione op = logger.corrente();
        boolean implicita = (op == null);
        if (implicita) { logger.iniziaImplicita(); op = logger.corrente(); }
        if (!op.aperta) apriTransazione(op);
        return implicita;
    }

    /** Prende il lock di scrittura e apre la transazione che coprirà tutta l'operazione. */
    private void apriTransazione(Giornale.Operazione op) throws SQLException {
        // ⚠️ Il lock PRIMA di qualunque metodo synchronized (beginQuery): è l'ordine su cui si
        // regge l'assenza di stalli. Vedi il commento su lockScrittura.
        lockScrittura.lock();
        boolean fatto = false;
        try {
            suspendAutoRelease();   // il timer non deve chiudere conn a metà operazione
            try {
                Connection c = beginQuery();   // activeQueries resta alto per tutta l'operazione
                c.setAutoCommit(false);
                op.conn   = c;
                op.aperta = true;
                fatto = true;
            } catch (RuntimeException | SQLException e) {
                resumeAutoRelease();
                throw e;
            }
        } finally {
            if (!fatto) lockScrittura.unlock();
        }
    }

    /**
     * Chiude l'operazione in corso: scrive la riga di cronologia e commit, oppure rollback.
     *
     * <p>⚠️ {@code materializza} gira <b>dentro</b> la transazione, appena prima del commit: la
     * riga di {@code op_log} e i dati che descrive o ci sono entrambi, o non c'è nessuno dei
     * due. Un giornale che può disallinearsi dai dati produce un annullamento sbagliato, che è
     * peggio di nessun annullamento.</p>
     */
    private void chiudiOperazione(boolean ok) throws SQLException {
        Giornale.Operazione op = logger.corrente();
        if (op == null || !op.aperta) return;
        Connection c = op.conn;
        try {
            if (ok) {
                logger.materializza(op);
                c.commit();
            } else {
                c.rollback();
            }
        } catch (SQLException e) {
            try { c.rollback(); } catch (SQLException re) { e.addSuppressed(re); }
            throw e;
        } finally {
            op.aperta = false;
            op.conn   = null;
            try { c.setAutoCommit(true); } catch (SQLException ignored) {
                // connessione già chiusa (errore fatale): niente da ripristinare
            }
            endQuery();
            resumeAutoRelease();
            lockScrittura.unlock();
        }
    }

    /**
     * Apre la transazione dell'operazione in corso, se non lo è già.
     *
     * <p>Serve a chi deve impostare un PRAGMA <b>di transazione</b> prima di scrivere: oggi
     * {@code defer_foreign_keys}, che l'annullamento attiva e che SQLite azzera a ogni commit —
     * quindi va impostato a transazione già aperta, non prima.</p>
     */
    void assicuraTransazioneAperta() throws SQLException {
        Giornale.Operazione op = logger.corrente();
        if (op == null) throw new SQLException("nessuna operazione in corso");
        if (!op.aperta) apriTransazione(op);
    }

    // Gusci: la regola sta in Giornale, qui c'è solo l'inoltro (vedi CLAUDE.md, "Dove va la logica").

    /** Annulla un'operazione del giornale, se niente la blocca. */
    public Map<String, Object> annullaOperazione(long opId) throws SQLException {
        return logger.annulla(opId);
    }

    /** Annulla un'operazione e l'insieme minimo di quelle che la bloccano. */
    public Map<String, Object> annullaOperazioneACatena(long opId) throws SQLException {
        return logger.annullaACatena(opId);
    }

    /** Rifà un gesto annullato (il «↷ Ripeti»): prende l'id del gesto, non dell'annullamento. */
    public Map<String, Object> ripetiOperazione(long opId) throws SQLException {
        return logger.ripeti(opId);
    }

    /** Riporta il database a prima di un'operazione: annulla lei e tutto ciò che è venuto dopo. */
    public Map<String, Object> riportaAOperazione(long opId) throws SQLException {
        return logger.riportaA(opId);
    }

    /** Le operazioni del giornale, dalla più recente: è ciò che mostra la pagina Cronologia. */
    public List<Map<String, Object>> cronologia(int limite) throws SQLException {
        return logger.cronologia(limite);
    }

    /** Peso e copertura del giornale (operazioni, righe, byte, finestra coperta, retention). */
    public Map<String, Object> infoGiornale() throws SQLException {
        return logger.infoGiornale();
    }

    /** Cosa ha cambiato un'operazione, riga per riga. */
    public Map<String, Object> dettaglioOperazione(long opId) throws SQLException {
        return logger.dettaglioOperazione(opId);
    }

    /** Chiude un'operazione implicita (creata da una scrittura fuori da una richiesta
     *  dichiarata) e ne dimentica il contesto. */
    private void chiudiImplicita(boolean ok) throws SQLException {
        try {
            chiudiOperazione(ok);
        } finally {
            logger.fineRichiesta();
        }
    }

    // ─── Helpers JDBC ─────────────────────────────────────────────────────────

    private static final long SLOW_QUERY_MS = 50;  // soglia oltre cui logga "[SLOW QUERY]" su stderr

    // ⚠️ queryList/queryOne/execute/executeRaw/executePlain/inTx sono visibili al package, non
    // privati: è l'apertura prevista da CLAUDE.md per le classi di dominio dello stesso package
    // (oggi Giornale). Restano l'UNICO modo di toccare il DB da fuori: `conn` non si espone, così
    // le tre regole della connessione continuano a vivere in un posto solo.

    /** Esegue una SELECT e restituisce le righe come lista di mappe colonna→valore. */
    List<Map<String, Object>> queryList(String sql, Object... params) throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
            long t0 = System.nanoTime();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, params);
                List<Map<String, Object>> result = toList(ps.executeQuery());
                long ms = (System.nanoTime() - t0) / 1_000_000;
                if (ms >= SLOW_QUERY_MS)
                    System.err.printf("[SLOW QUERY %dms] %s%n", ms, sql.substring(0, Math.min(120, sql.length())).replaceAll("\\s+", " ").trim());
                return result;
            }
        } finally {
            endQuery();
        }
    }

    /** Come {@link #queryList} ma ritorna solo la prima riga (o null se vuota). */
    Map<String, Object> queryOne(String sql, Object... params) throws SQLException {
        List<Map<String, Object>> rows = queryList(sql, params);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Esegue INSERT/UPDATE/DELETE e ritorna la chiave generata (o -1). */
    long execute(String sql, Object... params) throws SQLException {
        boolean mia = apriOperazioneSeServe();   // ⚠️ prima di beginQuery: vedi lockScrittura
        boolean ok = false;
        try {
            Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
            try {
                long t0 = System.nanoTime();
                try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    bind(ps, params);
                    ps.executeUpdate();
                    long id;
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        id = keys.next() ? keys.getLong(1) : -1;
                    }
                    long ms = (System.nanoTime() - t0) / 1_000_000;
                    if (ms >= SLOW_QUERY_MS)
                        System.err.printf("[SLOW QUERY %dms] %s%n", ms, sql.substring(0, Math.min(120, sql.length())).replaceAll("\\s+", " ").trim());
                    ok = true;
                    return id;
                }
            } finally {
                endQuery();
            }
        } finally {
            if (mia) chiudiImplicita(ok);
        }
    }

    /** Esegue uno script SQL multi-istruzione (usato da initSchema/migrate).
     *  ⚠️ Spezza lo script sui ';', quindi NON va usato per i trigger (il loro corpo ne
     *  contiene): per quelli c'è {@link #executeRaw}. */
    void executePlain(String sql) throws SQLException {
        boolean mia = apriOperazioneSeServe();
        boolean ok = false;
        try {
            Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
            try {
                // JDBC esegue solo la prima istruzione: splittiamo per ";"
                for (String stmt : sql.split(";")) {
                    String s = stmt.strip();
                    if (!s.isEmpty()) {
                        try (Statement st = c.createStatement()) { st.execute(s); }
                    }
                }
                ok = true;
            } finally {
                endQuery();
            }
        } finally {
            if (mia) chiudiImplicita(ok);
        }
    }

    /** Esegue UNA istruzione SQL così com'è, senza spezzarla e senza parametri.
     *  Serve al DDL che contiene ';' nel corpo — cioè i trigger di {@link Giornale}. */
    void executeRaw(String sql) throws SQLException {
        boolean mia = apriOperazioneSeServe();
        boolean ok = false;
        try {
            Connection c = beginQuery();
            try (Statement st = c.createStatement()) {
                st.execute(sql);
                ok = true;
            } finally {
                endQuery();
            }
        } finally {
            if (mia) chiudiImplicita(ok);
        }
    }

    /** Associa i parametri posizionali (?,?,...) al PreparedStatement. */
    private void bind(PreparedStatement ps, Object[] params) throws SQLException {
        for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
    }

    /** Converte un ResultSet in lista di mappe colonna→valore (chiavi = label colonna). */
    private List<Map<String, Object>> toList(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int cols = meta.getColumnCount();
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= cols; i++)
                row.put(meta.getColumnLabel(i), rs.getObject(i));
            rows.add(row);
        }
        return rows;
    }

    // Lettori sicuri da JsonObject: ritornano null se la chiave manca o è null
    private String str(JsonObject p, String key) {
        return p.has(key) && !p.get(key).isJsonNull() ? p.get(key).getAsString() : null;
    }

    private Double dbl(JsonObject p, String key) {
        return p.has(key) && !p.get(key).isJsonNull() ? p.get(key).getAsDouble() : null;
    }

    // Confini di un anno come stringhe ISO, per filtrare le date con un intervallo semiaperto
    // [inizio, inizioAnnoSuccessivo) invece di strftime('%Y', colonna)=?.
    // Le date sono TEXT ISO (yyyy-MM-dd), quindi l'ordinamento lessicografico coincide con quello
    // cronologico: il confronto è equivalente ma resta SARGABLE, cioè può usare l'indice su date.
    // Applicare una funzione alla colonna lo impedisce e costringe SQLite a leggere tutte le righe.
    /** Primo giorno dell'anno: "YYYY-01-01". */
    private static String yearStart(int year) { return year + "-01-01"; }
    /** Primo giorno dell'anno successivo (estremo ESCLUSO): "YYYY+1-01-01". */
    private static String yearEnd(int year)   { return (year + 1) + "-01-01"; }

    /** Arrotonda a 2 decimali — usato per tutti i valori monetari in €. */
    private static double r2(double v) { return Math.round(v * 100.0) / 100.0; }

    /** Arrotonda a 4 decimali — usato per prezzi unitari di azioni/obbligazioni. */
    private static double r4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    /** Legge un double da JSON e lo arrotonda a 2 decimali. */
    private Double dbl2(JsonObject p, String key) {
        Double v = dbl(p, key);
        return v != null ? r2(v) : null;
    }

    private Integer intVal(JsonObject p, String key) {
        return p.has(key) && !p.get(key).isJsonNull() ? p.get(key).getAsInt() : null;
    }

    @FunctionalInterface
    private interface SqlSupplier<T> { T get() throws SQLException; }

    /**
     * Esegue fn come blocco atomico: o tutto, o niente.
     *
     * <p>Dalla 1.26.0 non è più lui ad aprire la transazione — la apre <b>l'operazione</b>
     * (vedi {@link #apriOperazioneSeServe()}), che copre l'intera richiesta. {@code inTx}
     * diventa quindi un <b>SAVEPOINT</b> annidato dentro quella transazione.</p>
     *
     * <p>⚠️ <b>Il savepoint non è un dettaglio implementativo: renderlo un no-op sarebbe un
     * bug.</b> {@code importPending} cattura l'eccezione riga per riga e prosegue; con un
     * {@code inTx} annidato reso inerte, una riga fallita a metà lascerebbe le sue scritture
     * parziali dentro la transazione esterna e il {@code catch} le nasconderebbe. Il
     * {@code SAVEPOINT} conserva l'atomicità interna esattamente com'era, mentre quella
     * esterna diventa atomicità <b>del gesto</b>.</p>
     *
     * <p>⚠️ <b>Cambio di comportamento voluto:</b> prima una richiesta che falliva a metà
     * poteva lasciare committate le scritture già fatte; ora l'intera richiesta viene annullata
     * ({@code terminaRichiesta(false)}).</p>
     *
     * <p>Non più {@code synchronized}: la serializzazione delle scritture è passata a
     * {@code lockScrittura}, che si prende <b>prima</b> del monitor e copre l'operazione intera
     * invece della sola transazione — quindi protegge anche le {@code execute()} nude, che
     * prima non erano serializzate affatto.</p>
     */
    <T> T inTx(SqlSupplier<T> fn) throws SQLException {
        boolean mia = apriOperazioneSeServe();
        boolean ok = false;
        try {
            T result = eseguiInSavepoint(fn);
            ok = true;
            return result;
        } finally {
            if (mia) chiudiImplicita(ok);
        }
    }

    /** Esegue fn dentro un SAVEPOINT della transazione dell'operazione in corso:
     *  {@code RELEASE} se va bene, {@code ROLLBACK TO} se lancia (anche su RuntimeException —
     *  senza, la transazione esterna committerebbe silenziosamente il pezzo scritto a metà). */
    private <T> T eseguiInSavepoint(SqlSupplier<T> fn) throws SQLException {
        Connection c = logger.corrente().conn;   // catturata all'apertura, non riletta dal campo
        String sp = logger.nomeSavepoint();
        try (Statement st = c.createStatement()) { st.execute("SAVEPOINT " + sp); }
        try {
            T result = fn.get();
            try (Statement st = c.createStatement()) { st.execute("RELEASE " + sp); }
            return result;
        } catch (SQLException | RuntimeException e) {
            try (Statement st = c.createStatement()) {
                st.execute("ROLLBACK TO " + sp);
                st.execute("RELEASE " + sp);
            } catch (SQLException re) { e.addSuppressed(re); }
            throw e;
        }
    }

    // ─── sync_meta ────────────────────────────────────────────────────────────

    /** Aggiorna i marcatori di sync (last_modified + last_modified_by='desktop')
     *  letti da Android per sapere chi ha toccato il DB per ultimo via OneDrive.
     *
     *  ⚠️ È l'<b>unica</b> eccezione all'orologio di {@link #adesso()}, e deve restarlo: qui non
     *  si sta datando un gesto da leggere, si sta confrontando un istante fra due dispositivi
     *  che possono avere fusi diversi. {@code Instant.toString()} è UTC e lo dice — finisce con
     *  la Z — quindi non è ambiguo come lo era {@code CURRENT_TIMESTAMP}. */
    private void touchSyncMeta() throws SQLException {
        executePlain("CREATE TABLE IF NOT EXISTS sync_meta (key TEXT PRIMARY KEY, value TEXT)");
        String now = java.time.Instant.now().toString();
        execute("INSERT OR REPLACE INTO sync_meta(key,value) VALUES('last_modified',?)", now);
        execute("INSERT OR REPLACE INTO sync_meta(key,value) VALUES('last_modified_by','desktop')");
    }

    // ─── L'ora: un orologio solo ──────────────────────────────────────────────

    /** Il formato dei timestamp nel DB, lo stesso che produce il DEFAULT delle colonne. */
    private static final DateTimeFormatter TS_DB = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * Adesso, in ora locale e nel formato dei timestamp del DB.
     *
     * <p>⚠️ <b>Esiste per non avere due orologi nello stesso file.</b> {@code CURRENT_TIMESTAMP}
     * di SQLite è sempre UTC e non è configurabile: accanto a un'ora scritta da Java, la stessa
     * riga di cronologia mostrava il gesto delle <b>18:46</b> e il {@code created_at} delle
     * <b>16:46</b>, senza che niente segnalasse la differenza. Dalla v28 il DEFAULT delle
     * colonne è {@code datetime('now','localtime')} e ogni timestamp scritto da Java passa di
     * qui: stesso fuso e stesso formato, quindi confrontabili fra loro e con
     * {@code op_log.ts}.</p>
     *
     * <p>L'unica eccezione è {@code sync_meta.last_modified} — vedi {@link #touchSyncMeta()}.</p>
     */
    static String adesso() {
        return LocalDateTime.now().format(TS_DB);
    }

    // ─── Schema ───────────────────────────────────────────────────────────────

    /**
     * Crea in un colpo le 20 tabelle canoniche dello schema v21 (colonne finali + indici).
     * Le altre 2 tabelle del DB nascono a runtime altrove: sync_meta in touchSyncMeta() e
     * imported_pending in importPending().
     *
     * Idempotente (CREATE ... IF NOT EXISTS): non tocca un DB già popolato alla v20.
     * ATTENZIONE: proprio per questo, su una tabella che ESISTE GIÀ non aggiunge le colonne
     * mancanti — passare di qui NON basta a portare un DB pre-v20 allo schema corrente.
     *
     * Le migrazioni storiche v1..v20 sono state consolidate qui; migrate() resta vuota,
     * pronta ad accogliere eventuali aggiornamenti futuri (v21+).
     */
    private void initSchema() throws SQLException {
        executePlain("""
            CREATE TABLE IF NOT EXISTS accounts (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                name            TEXT    NOT NULL,
                type            TEXT    NOT NULL,
                currency        TEXT    DEFAULT 'EUR',
                initial_balance REAL    DEFAULT 0,
                color           TEXT    DEFAULT '#58a6ff',
                icon            TEXT    DEFAULT '🏦',
                is_favorite     INTEGER DEFAULT 0,
                is_closed       INTEGER DEFAULT 0,
                is_hidden       INTEGER DEFAULT 0,
                sort_order      INTEGER DEFAULT 0,
                -- Saldo automatico carte di credito (usati solo se type='credit', vedi v22):
                -- giorno di addebito, conto da cui esce il denaro, interruttore automatismo.
                payment_day        INTEGER,
                payment_account_id INTEGER REFERENCES accounts(id) ON DELETE SET NULL,
                auto_settle        INTEGER DEFAULT 0,
                created_at      TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS categories (
                id                   INTEGER PRIMARY KEY AUTOINCREMENT,
                name                 TEXT    NOT NULL,
                type                 TEXT    NOT NULL,
                color                TEXT    DEFAULT '#58a6ff',
                icon                 TEXT    DEFAULT '📁',
                is_default           INTEGER DEFAULT 0,
                parent_id            INTEGER REFERENCES categories(id) ON DELETE CASCADE,
                expense_nature       TEXT,
                excluded_from_budget INTEGER DEFAULT 0,
                -- Categoria proposta dall'app Android in inserimento (vedi v23): serve a mostrare
                -- lì solo le poche categorie che si usano fuori casa, non tutto l'elenco.
                mobile_favorite      INTEGER DEFAULT 0,
                -- Categoria di sistema delle operazioni su titoli (vedi v25): è la chiave con cui
                -- il codice la ritrova, al posto del nome. NULL = categoria normale dell'utente.
                system_key           TEXT,
                created_at           TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS transactions (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                date            TEXT    NOT NULL,
                amount          REAL    NOT NULL,
                type            TEXT    NOT NULL,
                category_id     INTEGER REFERENCES categories(id) ON DELETE SET NULL,
                account_id      INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                to_account_id   INTEGER REFERENCES accounts(id) ON DELETE SET NULL,
                description     TEXT    NOT NULL,
                reconciled      INTEGER DEFAULT 1,
                color           TEXT,
                attachment_path TEXT,
                created_at      TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS transaction_splits (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                transaction_id INTEGER NOT NULL REFERENCES transactions(id) ON DELETE CASCADE,
                category_id    INTEGER REFERENCES categories(id) ON DELETE SET NULL,
                amount         REAL    NOT NULL,
                description    TEXT    DEFAULT ''
            );
            CREATE TABLE IF NOT EXISTS budgets (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                category_id INTEGER NOT NULL REFERENCES categories(id) ON DELETE CASCADE,
                amount      REAL    NOT NULL,
                month       INTEGER NOT NULL,
                year        INTEGER NOT NULL,
                UNIQUE(category_id, month, year)
            );
            CREATE TABLE IF NOT EXISTS budget_config (
                category_id   INTEGER NOT NULL REFERENCES categories(id) ON DELETE CASCADE,
                year          INTEGER NOT NULL,
                mode          TEXT    NOT NULL DEFAULT 'mensile',
                master_amount REAL    NOT NULL DEFAULT 0,
                PRIMARY KEY (category_id, year)
            );
            CREATE TABLE IF NOT EXISTS portfolio (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                account_id         INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                ticker             TEXT    NOT NULL,
                name               TEXT    NOT NULL,
                quantity           REAL    NOT NULL DEFAULT 0,
                avg_price          REAL    NOT NULL DEFAULT 0,
                current_price      REAL    DEFAULT 0,
                notes              TEXT,
                asset_type         TEXT    DEFAULT 'equity',
                face_value         REAL    DEFAULT 1,
                maturity_date      TEXT,
                coupon_rate        REAL    DEFAULT 0,
                coupon_frequency   TEXT,
                coupon_tax         REAL    DEFAULT 12.5,
                total_commissions  REAL    DEFAULT 0,
                country            TEXT,
                created_at         TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS portfolio_transactions (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                portfolio_id   INTEGER NOT NULL REFERENCES portfolio(id) ON DELETE CASCADE,
                type           TEXT    NOT NULL,
                quantity       REAL    NOT NULL,
                price          REAL    NOT NULL,
                date           TEXT    NOT NULL,
                transaction_id INTEGER REFERENCES transactions(id) ON DELETE CASCADE,
                notes          TEXT,
                commission     REAL    DEFAULT 0,
                -- Righe generate insieme dalla stessa operazione (plus/minusvalenza, imposta e
                -- commissione di una vendita) puntano alla riga madre: annullarla le porta via
                -- tutte, transazioni collegate comprese. Vedi sellStock/deletePortfolioTransaction.
                parent_pt_id   INTEGER REFERENCES portfolio_transactions(id) ON DELETE CASCADE,
                -- Rateo lordo pagato al venditore in un acquisto obbligazionario: entra nel
                -- bonifico ma MAI in avg_price (torna con la prima cedola, non è un vero carico).
                -- Vedi buyStock e CLAUDE.md sezione "Titoli".
                accrued_interest REAL  DEFAULT 0,
                created_at     TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS tags (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                name       TEXT    NOT NULL UNIQUE,
                color      TEXT    DEFAULT '#58a6ff',
                is_system  INTEGER DEFAULT 0,
                system_key TEXT    UNIQUE,
                created_at TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS transaction_tags (
                transaction_id INTEGER NOT NULL REFERENCES transactions(id) ON DELETE CASCADE,
                tag_id         INTEGER NOT NULL REFERENCES tags(id)         ON DELETE CASCADE,
                PRIMARY KEY (transaction_id, tag_id)
            );
        """);
        executePlain("""
            CREATE TABLE IF NOT EXISTS scheduled_transactions (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                description         TEXT,
                amount              REAL    NOT NULL,
                type                TEXT    NOT NULL,
                category_id         INTEGER REFERENCES categories(id) ON DELETE SET NULL,
                account_id          INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                to_account_id       INTEGER REFERENCES accounts(id) ON DELETE SET NULL,
                frequency           TEXT    NOT NULL DEFAULT 'monthly',
                start_date          TEXT    NOT NULL,
                end_date            TEXT,
                is_active           INTEGER DEFAULT 1,
                color               TEXT,
                reconciled          INTEGER DEFAULT 1,
                portfolio_id        INTEGER REFERENCES portfolio(id) ON DELETE SET NULL,
                original_start_date TEXT,
                created_at          TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS scheduled_transaction_tags (
                scheduled_id INTEGER NOT NULL REFERENCES scheduled_transactions(id) ON DELETE CASCADE,
                tag_id       INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
                PRIMARY KEY (scheduled_id, tag_id)
            );
            CREATE TABLE IF NOT EXISTS reports (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                name         TEXT    NOT NULL,
                filters_json TEXT    NOT NULL DEFAULT '{}',
                groupby      TEXT    NOT NULL DEFAULT 'none',
                chart_type   TEXT    NOT NULL DEFAULT 'none',
                created_at   TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS forecasts (
                id                INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at        TEXT    DEFAULT (datetime('now','localtime')),
                forecast_date     TEXT    NOT NULL,
                projected_balance REAL    NOT NULL,
                notes             TEXT,
                archived          INTEGER DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS forecast_categories (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                forecast_id      INTEGER NOT NULL REFERENCES forecasts(id) ON DELETE CASCADE,
                category_id      INTEGER,
                category_name    TEXT    NOT NULL,
                category_type    TEXT    NOT NULL,
                projected_amount REAL    NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS range_presets (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                label      TEXT    NOT NULL,
                range_key  TEXT    NOT NULL UNIQUE,
                sort_order INTEGER DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS app_settings (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL DEFAULT ''
            );
            CREATE TABLE IF NOT EXISTS notes (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                title      TEXT    NOT NULL DEFAULT '',
                content    TEXT    NOT NULL DEFAULT '',
                color      TEXT    DEFAULT '',
                pinned     INTEGER DEFAULT 0,
                sort_order INTEGER DEFAULT 0,
                created_at TEXT    DEFAULT (datetime('now','localtime')),
                updated_at TEXT    DEFAULT (datetime('now','localtime'))
            );
            CREATE TABLE IF NOT EXISTS note_tags (
                note_id INTEGER NOT NULL REFERENCES notes(id) ON DELETE CASCADE,
                tag_id  INTEGER NOT NULL REFERENCES tags(id)  ON DELETE CASCADE,
                PRIMARY KEY (note_id, tag_id)
            );
        """);

        // ─── Giornale delle operazioni (v27) ──────────────────────────────────
        // op_log = il gesto (la riga che l'utente legge), change_log = le conseguenze sui dati
        // (la riga com'era prima, da rieseguire a ritroso per annullare). Vedi Giornale.java e,
        // per le invarianti, CLAUDE.md sezione "Il giornale delle operazioni".
        executePlain("""
            CREATE TABLE IF NOT EXISTS op_log (
                id            INTEGER PRIMARY KEY,
                ts            TEXT    NOT NULL,
                etichetta     TEXT    NOT NULL,
                dettaglio     TEXT,
                origine       TEXT    NOT NULL,
                tipo          TEXT    NOT NULL,
                stato         TEXT    NOT NULL DEFAULT 'attiva',
                motivo        TEXT,
                annulla_op    INTEGER REFERENCES op_log(id) ON DELETE SET NULL,
                annullata_da  INTEGER REFERENCES op_log(id) ON DELETE SET NULL
            );
            CREATE TABLE IF NOT EXISTS change_log (
                id       INTEGER PRIMARY KEY,
                op_id    INTEGER REFERENCES op_log(id) ON DELETE CASCADE,
                tabella  TEXT NOT NULL,
                chiave   TEXT NOT NULL,
                verso    TEXT NOT NULL,
                riga     TEXT
            );
        """);
        // ⚠️ Niente AUTOINCREMENT su queste due: su una tabella AUTOINCREMENT il contatore in
        // sqlite_sequence avanza anche per una riga poi scartata, e quella è una pagina scritta
        // — cioè un ricaricamento OneDrive del file intero (lezione di ensureSystemTags, 1.25.9).
        // ⚠️ annulla_op/annullata_da sono ON DELETE SET NULL, non CASCADE: con CASCADE potare
        // un'operazione vecchia porterebbe via anche l'operazione recente che l'ha annullata,
        // cioè la potatura mangerebbe in avanti invece che all'indietro.
        // ⚠️ change_log.op_id è invece ON DELETE CASCADE: è ciò che rende la potatura una sola
        // DELETE su op_log, con le due retention allineate per costruzione e non per disciplina.
        executePlain("CREATE INDEX IF NOT EXISTS idx_op_log_ts       ON op_log(ts)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_change_log_op   ON change_log(op_id)");
        // Indice sulla riga toccata: è quello che il rilevamento conflitti interroga per
        // sapere se un'operazione successiva ha già modificato le stesse righe.
        executePlain("CREATE INDEX IF NOT EXISTS idx_change_log_riga ON change_log(tabella, chiave)");

        // ─── Indici per performance (idempotenti) ─────────────────────────────
        executePlain("CREATE INDEX IF NOT EXISTS idx_tx_date        ON transactions(date)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_tx_to_account   ON transactions(to_account_id)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_tx_category     ON transactions(category_id)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_tx_account_date ON transactions(account_id, date)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_cat_parent      ON categories(parent_id)");
        // UNIQUE parziale (v25): "al massimo una categoria per chiave di sistema" diventa un
        // vincolo del database invece di una convenzione da ricordare. È l'invariante su cui si
        // regge systemCategoryIdByKey, che legge una riga sola: due righe con la stessa chiave
        // farebbero scrivere le plusvalenze ora in una ora nell'altra, a seconda del piano di
        // esecuzione. Parziale perché i NULL sono la norma — le categorie normali sono tutte così.
        // ⚠️ try/catch obbligatorio: initSchema gira PRIMA di migrate() e non altera le tabelle
        // esistenti, quindi su un DB pre-v25 la colonna qui non c'è ancora e la CREATE INDEX
        // fallisce. Senza il catch l'apertura del DB si interrompe e l'app non parte più.
        // L'indice lo crea comunque la migrazione v25, subito dopo aver aggiunto la colonna.
        try { executePlain("CREATE UNIQUE INDEX IF NOT EXISTS idx_cat_system_key ON categories(system_key) WHERE system_key IS NOT NULL"); }
        catch (SQLException ignored) {}
        executePlain("CREATE INDEX IF NOT EXISTS idx_budgets_year    ON budgets(year)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_tx_tags_tag     ON transaction_tags(tag_id)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_portfolio_acc   ON portfolio(account_id)");
        // idx_note_tags_tag: TENUTO. Oggi non risulta usato solo perché note_tags è vuota, ma
        // EXPLAIN QUERY PLAN mostra che appena ci sono righe serve davvero
        // ("SEARCH note_tags USING INDEX idx_note_tags_tag") per le note filtrate per tag.
        executePlain("CREATE INDEX IF NOT EXISTS idx_note_tags_tag   ON note_tags(tag_id)");
        // idx_sched_active RIMOSSO: inutile e verificato con EXPLAIN QUERY PLAN. Anche una
        // WHERE is_active=1 esplicita fa SCAN (81 righe: il planner ignora l'indice), e l'app
        // filtra comunque in Java. Si pagava solo la manutenzione in scrittura.
        executePlain("DROP INDEX IF EXISTS idx_sched_active");
        executePlain("CREATE INDEX IF NOT EXISTS idx_splits_tx        ON transaction_splits(transaction_id)");
        executePlain("CREATE INDEX IF NOT EXISTS idx_porttx_tx        ON portfolio_transactions(transaction_id)");

        // portfolio_transactions aveva il solo indice su transaction_id, ma la colonna di join
        // di getPortfolio (9 subquery correlate), getPortfolioTransactions, getAccountBalanceHistory
        // e deletePortfolioTransaction è portfolio_id. Composito con type perché tutte quelle
        // subquery filtrano anche per tipo ('buy'/'sell'/'coupon'/'dividend'/'expense').
        executePlain("CREATE INDEX IF NOT EXISTS idx_porttx_portfolio ON portfolio_transactions(portfolio_id, type)");
        // transaction_splits era indicizzata solo per transaction_id: le query che partono dalla
        // CATEGORIA (getForecastDetail in ciclo, filtro categoria di getTransactions,
        // getCategoryUsage, reassignCategory) facevano scansione completa.
        executePlain("CREATE INDEX IF NOT EXISTS idx_splits_cat       ON transaction_splits(category_id)");
        // Nessun indice su reconciled: misurato, PEGGIORA. Un indice parziale
        // transactions(date) WHERE reconciled=0 fa scegliere al planner il percorso
        // indice→tabella, che su questa mole di dati costa più della scansione diretta
        // (0,29 → 0,37 ms sulla lista "da verificare"). Il costo vero di quella schermata
        // non è la query ma il numero di righe restituite: manca un limit lato frontend.
        executePlain("DROP INDEX IF EXISTS idx_tx_unreconciled");

        // idx_tx_account(account_id) è ridondante: account_id è la colonna PIÙ A SINISTRA di
        // idx_tx_account_date(account_id, date), che serve quindi anche le query sul solo
        // account_id. Tenerlo significava solo pagarne la manutenzione a ogni scrittura su
        // transactions (la tabella più movimentata). DROP idempotente, sui DB nuovi è un no-op.
        executePlain("DROP INDEX IF EXISTS idx_tx_account");

        // Tag di sistema (idempotente, e senza scritture quando ci sono già tutti)
        ensureSystemTags();

        // DB nuovo (o già completo): allinea subito la versione allo schema corrente,
        // così migrate() salta tutti gli aggiornamenti storici già inclusi qui sopra.
        executePlain("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL DEFAULT 0)");
        Map<String, Object> svRow = queryOne("SELECT version FROM schema_version");
        if (svRow == null) {
            executePlain("INSERT INTO schema_version(version) VALUES(" + SCHEMA_VERSION + ")");
        }
    }

    private static final int SCHEMA_VERSION = 30;

    /**
     * Migrazioni incrementali dello schema per DB creati con versioni precedenti.
     * Lo schema completo fino alla v21 è ora consolidato in {@link #initSchema()};
     * qui restano la v21 (per i DB già esistenti alla v20) e gli aggiornamenti futuri.
     * initSchema() marca già i DB nuovi/completi come SCHEMA_VERSION, quindi il guard
     * sotto li fa uscire subito.
     *
     * Nota: un DB con version &lt; 20 arriverebbe in fondo e verrebbe timbrato v20 senza che
     * nessuno abbia aggiunto le colonne mancanti (initSchema crea solo le tabelle assenti, non
     * altera quelle esistenti). Non è un caso reale in questo progetto — non esistono backup
     * anteriori alla v20 — quindi non lo gestiamo. Se un giorno servisse accorgersene,
     * dbGetInfo() espone già schema_version accanto a schema_latest.
     */
    private void migrate() throws SQLException {
        // Crea tabella versione se non esiste
        executePlain("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL DEFAULT 0)");
        Map<String, Object> vRow = queryOne("SELECT version FROM schema_version");
        int currentVersion = vRow == null ? 0 : ((Number) vRow.get("version")).intValue();
        if (currentVersion >= SCHEMA_VERSION) return; // già aggiornato, salta tutto

        // ── v21: accounts.is_hidden — sotto-stato di is_closed (un conto nascosto è sempre
        // anche chiuso). Serve a togliere dalla vista i conti chiusi da tempo senza doverli
        // eliminare. try/catch: se la colonna c'è già (DB creato da initSchema v21) l'ALTER
        // fallisce ed è corretto ignorarlo.
        if (currentVersion < 21) {
            try { executePlain("ALTER TABLE accounts ADD COLUMN is_hidden INTEGER DEFAULT 0"); }
            catch (SQLException ignored) {}
        }

        // ── v22: saldo automatico delle carte di credito. payment_day = giorno del mese in cui
        // la banca addebita l'estratto conto (es. 10); payment_account_id = conto da cui esce il
        // denaro; auto_settle = interruttore della generazione automatica. Solo per type='credit':
        // sugli altri conti restano NULL/0 e non vengono mai letti.
        if (currentVersion < 22) {
            try { executePlain("ALTER TABLE accounts ADD COLUMN payment_day INTEGER"); }
            catch (SQLException ignored) {}
            try { executePlain("ALTER TABLE accounts ADD COLUMN payment_account_id INTEGER REFERENCES accounts(id) ON DELETE SET NULL"); }
            catch (SQLException ignored) {}
            try { executePlain("ALTER TABLE accounts ADD COLUMN auto_settle INTEGER DEFAULT 0"); }
            catch (SQLException ignored) {}
        }

        // ── v23: categories.mobile_favorite — segna le categorie che l'app Android propone
        // in inserimento. Fuori casa se ne usano poche (spesa, benzina, bar): filtrare l'elenco
        // accorcia lo scorrimento. Default 0; se nessuna è marcata Android mostra tutto.
        if (currentVersion < 23) {
            try { executePlain("ALTER TABLE categories ADD COLUMN mobile_favorite INTEGER DEFAULT 0"); }
            catch (SQLException ignored) {}
        }

        // ── v24: portfolio_transactions.parent_pt_id — lega le righe generate insieme dalla
        // stessa operazione. Una vendita ora ne produce fino a quattro (vendita, plus/minus-
        // valenza, imposta, commissione) e annullarla deve toglierle tutte: senza un legame
        // esplicito resterebbero transazioni orfane che muovono il saldo di un conto per
        // un'operazione che non esiste più.
        if (currentVersion < 24) {
            try { executePlain("ALTER TABLE portfolio_transactions ADD COLUMN parent_pt_id INTEGER REFERENCES portfolio_transactions(id) ON DELETE CASCADE"); }
            catch (SQLException ignored) {}
        }

        // ── v25: categories.system_key — l'indirizzo a cui il codice degli investimenti scrive
        // plusvalenze, minusvalenze, imposte e cedole. Prima le ritrovava PER NOME: bastava
        // rinominarle dalla UI perché al movimento successivo ne nascesse una seconda copia,
        // senza alcun errore visibile. Non è un lucchetto — restano categorie normali,
        // rinominabili ed eliminabili: è solo un'identità che il nome non può più rompere.
        // Il backfill le riconosce per nome un'ultima volta; da qui in avanti conta la chiave.
        if (currentVersion < 25) {
            try { executePlain("ALTER TABLE categories ADD COLUMN system_key TEXT"); }
            catch (SQLException ignored) {}
            // L'indice PRIMA del backfill: se per qualsiasi ragione il backfill provasse a
            // timbrare due volte la stessa chiave, si vuole un errore, non un doppione.
            executePlain("CREATE UNIQUE INDEX IF NOT EXISTS idx_cat_system_key ON categories(system_key) WHERE system_key IS NOT NULL");
            backfillCategorySystemKeys();
        }

        // ── v26: portfolio_transactions.accrued_interest — rateo lordo pagato in un acquisto
        // obbligazionario. Entra nel bonifico (Database.buyStock), mai in avg_price: prima non
        // esisteva un campo separato, quindi l'unico modo per far quadrare il bonifico con
        // quanto pagato davvero era gonfiare il prezzo, gonfiando con lui anche il PMC per
        // sempre. Vedi CLAUDE.md sezione "Titoli".
        if (currentVersion < 26) {
            try { executePlain("ALTER TABLE portfolio_transactions ADD COLUMN accrued_interest REAL DEFAULT 0"); }
            catch (SQLException ignored) {}
        }

        // ── v27: giornale delle operazioni (op_log + change_log + trigger di cattura).
        // Qui non c'è niente da fare: le due tabelle e i loro indici nascono in initSchema(),
        // che gira PRIMA di migrate() ed è idempotente, quindi copre sia i DB nuovi sia quelli
        // esistenti; i trigger li installa Giornale.allineaTrigger(), subito dopo di qui.
        // Il blocco resta per non lasciare un buco nella sequenza: a chi legge la migrazione
        // deve risultare che la v27 esiste e dove sta.

        // ── v28: created_at/updated_at passano all'ora locale. Erano l'unico punto del DB con
        // un secondo orologio: il DEFAULT era CURRENT_TIMESTAMP, che in SQLite è sempre UTC e
        // non è configurabile, mentre op_log.ts e la potatura lavorano in ora locale. La stessa
        // riga di cronologia mostrava quindi il gesto delle 18:46 con dentro created_at 16:46.
        // Vedi migraTimestampLocali(): riscrive il DEFAULT, non tocca i valori già scritti.
        if (currentVersion < 28) migraTimestampLocali();

        // ── v29: il tag di sistema «Investimenti» su tutte le transazioni del portafoglio che
        // non ce l'hanno. Lo schema non cambia: è un riallineamento dei dati. Mancava per due
        // strade — fino alla 1.25.15 lo mettevano solo cedole, dividendi, imposte e spese, e le
        // cedole registrate da una pianificata (applyAdvance) non lo ricevevano affatto.
        // Il criterio è il legame vero, portfolio_transactions, non la categoria né il nome.
        // Se il tag non esistesse la subquery non restituisce righe e non si scrive niente.
        if (currentVersion < 29) {
            executePlain("""
                INSERT OR IGNORE INTO transaction_tags(transaction_id, tag_id)
                SELECT DISTINCT pt.transaction_id, g.id
                  FROM portfolio_transactions pt
                  JOIN tags g ON g.system_key = 'investment'
                 WHERE pt.transaction_id IS NOT NULL
            """);
        }

        // ── v30: compravendite di titoli registrate prima della v24, portate al modello attuale.
        // Lo schema non cambia: è un riallineamento dei dati, come la v29. Vedi
        // allineaTitoliPreV24(). Un fallimento propaga: timbrare la v30 su una conversione non
        // riuscita significherebbe non riprovarla mai più.
        if (currentVersion < 30) allineaTitoliPreV24();

        // ── v31+: aggiungere qui i blocchi futuri, es.:
        //   if (currentVersion < 31) { try { executePlain("ALTER TABLE ..."); } catch (SQLException ignored) {} }

        // Segna il DB come aggiornato all'ultima versione
        executePlain("DELETE FROM schema_version");
        executePlain("INSERT INTO schema_version(version) VALUES(" + SCHEMA_VERSION + ")");
    }

    /**
     * v30: porta al modello attuale le compravendite di titoli registrate prima della v24.
     *
     * <p>Prima della v24 un acquisto girava al conto titoli il <b>solo prezzo</b> e registrava la
     * commissione come <b>spesa a parte</b> dal conto di liquidità; una vendita girava indietro il
     * ricavo lordo, con la commissione di nuovo come spesa a parte, e <b>nessuna plusvalenza</b>.
     * Con il modello di oggi (vedi CLAUDE.md, "Titoli") ne venivano due danni:</p>
     * <ul>
     *   <li>il conto titoli non tornava a zero sulle posizioni chiuse: gli mancavano le
     *       commissioni d'acquisto (che il carico contiene) e il guadagno di ogni vendita;</li>
     *   <li>le commissioni erano contate <b>due volte</b>: dentro il carico (che abbassa il
     *       Rendimento) e come spesa nei report — la regola 1 della sezione Titoli.</li>
     * </ul>
     *
     * <p>Riconosce le operazioni dalla <b>forma</b>, non dagli id, ed è prudente: tocca solo ciò
     * che non lascia dubbi, e salta il resto.</p>
     * <ul>
     *   <li><b>acquisto</b>: riga {@code buy} con commissione, giroconto pari al solo prezzo, e
     *       nello stesso giorno <b>una</b> riga {@code 'Commissione acquisto'} con una spesa dallo
     *       stesso conto del giroconto → la commissione entra nel giroconto, la spesa sparisce;</li>
     *   <li><b>vendita</b> senza riga {@code gain}: se c'è <b>una</b> riga {@code 'Commissione'}
     *       con spesa sul conto che ha ricevuto l'accredito e l'accredito è il ricavo lordo, la
     *       commissione esce dall'accredito e la spesa sparisce; poi la plus/minusvalenza
     *       (accredito − carico, la stessa formula di {@link #sellStock}) nasce sul conto titoli.</li>
     * </ul>
     *
     * <p>⚠️ <b>Il conto di liquidità resta identico giorno per giorno</b>: la commissione che
     * usciva come spesa esce ora nello stesso giorno dentro il giroconto. E <b>nulla di ciò che il
     * portafoglio calcola cambia</b>: PMC, realizzato e commissioni si leggono dalle righe di
     * storico, che restano tutte (la riga di commissione perde solo la transazione, come quelle
     * che crea oggi {@code sellStock}). Cambiano solo il conto titoli — il cui saldo contabile
     * nessuno mostra, i conti investimento espongono il valore di mercato — e i report, da cui
     * escono le commissioni contate due volte.</p>
     *
     * <p>⚠️ Prima di cancellare la spesa si stacca la riga di storico
     * ({@code transaction_id = NULL}): {@code portfolio_transactions.transaction_id} è
     * {@code ON DELETE CASCADE}, e senza staccarla se ne andrebbe con la spesa — e con lei la
     * commissione dal carico e dal Rendimento.</p>
     *
     * <p>Su un DB senza operazioni del genere non scrive niente.</p>
     */
    private void allineaTitoliPreV24() throws SQLException {
        var posizioni = queryList("""
            SELECT p.id, p.ticker, p.asset_type, p.quantity, p.avg_price, p.account_id,
                   COALESCE((SELECT SUM(quantity) FROM portfolio_transactions x WHERE x.portfolio_id=p.id AND x.type='sell'),0) AS sold,
                   COALESCE((SELECT SUM(quantity) FROM portfolio_transactions x WHERE x.portfolio_id=p.id AND x.type='buy'),0)  AS bought
            FROM portfolio p
        """);
        int acquisti = 0, vendite = 0;
        for (var pos : posizioni) {
            int pid        = ((Number) pos.get("id")).intValue();
            int investAcc  = ((Number) pos.get("account_id")).intValue();
            String ticker  = (String) pos.get("ticker");
            boolean isBond = "bond".equals(pos.get("asset_type"));
            double div     = isBond ? 100.0 : 1.0;
            // Stesso punto di partenza del calcolo del realizzato in getPortfolio: una posizione
            // caricata senza righe buy parte dalla quantità importata al PMC salvato.
            double imported = ((Number) pos.get("quantity")).doubleValue()
                            + ((Number) pos.get("sold")).doubleValue()
                            - ((Number) pos.get("bought")).doubleValue();
            double qty = imported > 0.00001 ? imported : 0;
            double avg = imported > 0.00001 ? ((Number) pos.get("avg_price")).doubleValue() : 0;

            var righe = queryList("""
                SELECT pt.id, pt.type, pt.quantity, pt.price, COALESCE(pt.commission,0) AS commission,
                       pt.date, pt.notes, pt.parent_pt_id, pt.transaction_id,
                       t.type AS t_type, t.amount AS t_amount, t.account_id AS t_acc,
                       t.to_account_id AS t_to, t.reconciled AS t_rec
                FROM portfolio_transactions pt LEFT JOIN transactions t ON t.id = pt.transaction_id
                WHERE pt.portfolio_id = ? ORDER BY pt.date, pt.id
            """, pid);

            for (var r : righe) {
                String type = (String) r.get("type");
                if (!"buy".equals(type) && !"sell".equals(type)) continue;
                long ptId   = ((Number) r.get("id")).longValue();
                String date = (String) r.get("date");
                double q    = ((Number) r.get("quantity")).doubleValue();
                double pr   = ((Number) r.get("price")).doubleValue();
                double cm   = ((Number) r.get("commission")).doubleValue();
                double principal = r2(q * pr / div);
                Long txId   = r.get("transaction_id") == null ? null : ((Number) r.get("transaction_id")).longValue();
                boolean giroconto = txId != null && "transfer".equals(r.get("t_type"));
                double amount = giroconto ? ((Number) r.get("t_amount")).doubleValue() : 0;

                if ("buy".equals(type)) {
                    // ── acquisto: la commissione dalla spesa a parte dentro il giroconto
                    if (giroconto && cm > 0 && Math.abs(amount - principal) < 0.005
                            && r.get("t_to") != null && ((Number) r.get("t_to")).intValue() == investAcc
                            && stessoTipoNelGiorno(righe, type, date) == 1) {
                        var spesa = commissioneAParte(righe, "Commissione acquisto", date, cm,
                                                      ((Number) r.get("t_acc")).intValue());
                        if (spesa != null) {
                            staccaEdEliminaSpesa(spesa, ptId);
                            execute("UPDATE transactions SET amount=? WHERE id=?", r2(amount + cm), txId);
                            acquisti++;
                        }
                    }
                    double newQty = qty + q;
                    if (newQty > 0) avg = (qty * avg + q * pr + cm * div) / newQty;
                    qty = newQty;
                    continue;
                }

                // ── vendita
                double carico = r2(q * avg / div);
                qty -= q;
                if (qty < 0.00001) { qty = 0; avg = 0; }

                boolean haGain = righe.stream().anyMatch(x -> "gain".equals(x.get("type"))
                        && x.get("parent_pt_id") != null && ((Number) x.get("parent_pt_id")).longValue() == ptId);
                if (haGain || !giroconto || ((Number) r.get("t_acc")).intValue() != investAcc
                        || stessoTipoNelGiorno(righe, type, date) != 1) continue;

                double accredito = amount;
                boolean toccata = false;
                if (r.get("t_to") != null && Math.abs(amount - principal) < 0.005) {
                    var spesa = commissioneAParte(righe, "Commissione", date, -1,
                                                  ((Number) r.get("t_to")).intValue());
                    if (spesa != null) {
                        double comm = ((Number) spesa.get("t_amount")).doubleValue();
                        staccaEdEliminaSpesa(spesa, ptId);
                        accredito = r2(amount - comm);
                        execute("UPDATE transactions SET amount=? WHERE id=?", accredito, txId);
                        toccata = true;
                    }
                }
                double gain = r2(accredito - carico);
                if (Math.abs(gain) > 0.005) {
                    boolean isGain = gain > 0;
                    int gainCatId = isGain
                        ? investCategoryId(SK_PLUSVALENZE,  CAT_PLUSVALENZE,  "income",  "💹", "#3fb950")
                        : investCategoryId(SK_MINUSVALENZE, CAT_MINUSVALENZE, "expense", "📉", "#f85149");
                    Object rec = r.get("t_rec");
                    long gainTxId = execute("""
                        INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                        VALUES(?,?,?,?,?,?,?)
                    """, date, Math.abs(gain), isGain ? "income" : "expense", gainCatId, investAcc,
                         (isGain ? "Plusvalenza " : "Minusvalenza ") + ticker,
                         rec == null ? 0 : ((Number) rec).intValue());
                    tagInvestment(gainTxId);
                    execute("""
                        INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,parent_pt_id)
                        VALUES(?,?,?,?,?,?,?,?)
                    """, pid, "gain", 0, gain, date, gainTxId, isGain ? "Plusvalenza" : "Minusvalenza", ptId);
                    toccata = true;
                }
                if (toccata) vendite++;
            }
        }
        if (acquisti + vendite > 0) {
            logger.log("TITOLI PRE-V24 ALLINEATI", "acquisti:" + acquisti, "vendite:" + vendite);
            System.out.println("[Migrazione v30] titoli pre-v24 allineati: " + acquisti
                               + " acquisti, " + vendite + " vendite");
        }
    }

    /** Quante righe di quel tipo ha la posizione in quel giorno: con più di una, la commissione
     *  a parte non si saprebbe a quale attribuirla, e la v30 lascia stare. */
    private static long stessoTipoNelGiorno(List<Map<String, Object>> righe, String type, String date) {
        return righe.stream().filter(x -> type.equals(x.get("type")) && date.equals(x.get("date"))).count();
    }

    /** La riga di commissione registrata come spesa a parte (vecchio modello), se è una sola:
     *  stesse note, stesso giorno, senza madre, con una spesa dal conto indicato. Con
     *  {@code importo >= 0} deve anche coincidere con quello. */
    private static Map<String, Object> commissioneAParte(List<Map<String, Object>> righe, String note,
                                                         String date, double importo, int conto) {
        var c = righe.stream().filter(x -> "expense".equals(x.get("type"))
                && note.equals(x.get("notes")) && date.equals(x.get("date"))
                && x.get("parent_pt_id") == null && x.get("transaction_id") != null
                && "expense".equals(x.get("t_type"))
                && x.get("t_acc") != null && ((Number) x.get("t_acc")).intValue() == conto
                && (importo < 0 || Math.abs(((Number) x.get("t_amount")).doubleValue() - importo) < 0.005))
            .toList();
        return c.size() == 1 ? c.get(0) : null;
    }

    /** Stacca la riga di storico dalla spesa (appendendola all'operazione madre) e poi elimina
     *  la spesa. L'ordine conta: transaction_id è ON DELETE CASCADE. */
    private void staccaEdEliminaSpesa(Map<String, Object> riga, long madre) throws SQLException {
        long rigaId = ((Number) riga.get("id")).longValue();
        long txId   = ((Number) riga.get("transaction_id")).longValue();
        execute("UPDATE portfolio_transactions SET transaction_id=NULL, parent_pt_id=? WHERE id=?", madre, rigaId);
        execute("DELETE FROM transactions WHERE id=?", txId);
    }

    /** Il DEFAULT che sostituisce {@code CURRENT_TIMESTAMP}: stesso formato, ora locale. */
    private static final String DEFAULT_ORA_LOCALE = "DEFAULT (datetime('now','localtime'))";

    /** Tabella usa-e-getta su cui si prova il testo nuovo prima di scriverlo in sqlite_master. */
    private static final String TABELLA_PROVA = "_v28_prova_default";

    /**
     * v28: porta in ora locale il DEFAULT delle colonne {@code created_at}/{@code updated_at}.
     *
     * <p><b>Riscrive il DEFAULT, non i valori già scritti.</b> Quelli restano in UTC ed è
     * voluto: sono ciò che erano, e riscriverli significherebbe spostare anche i
     * {@code created_at} sintetici delle righe importate dal programma precedente (tutte a
     * mezzanotte del 1° gennaio), cioè falsificare un dato che non vuol dire niente.</p>
     *
     * <p>⚠️ <b>Perché non la ricostruzione delle tabelle.</b> SQLite non sa cambiare un DEFAULT
     * con {@code ALTER TABLE}: la via ufficiale è la danza in dodici passi (tabella nuova, copia
     * dei dati, {@code DROP}, rinomina, indici e trigger da rifare). Qui costerebbe la
     * riscrittura dell'<b>intero file</b> — su OneDrive un ricaricamento completo — più la
     * conservazione a mano di indici, {@code sqlite_sequence} e ordine delle colonne, che in un
     * DB migrato dalla v20 non è quello di {@link #initSchema()}. Il DEFAULT vive però solo nel
     * <b>testo</b> della {@code CREATE TABLE}: riscrivere quello tocca una pagina sola e lascia
     * intatti dati, indici, trigger e contatori.</p>
     *
     * <p>⚠️ {@code PRAGMA writable_schema} è l'attrezzo affilato del lotto — un testo malformato
     * lì dentro rende il DB illeggibile. Tre difese, tutte necessarie:</p>
     * <ol>
     *   <li>il testo nuovo si prova <b>prima</b> creando una tabella usa-e-getta: se il parser
     *       lo rifiuta, l'errore arriva mentre {@code sqlite_master} è ancora intatto;</li>
     *   <li>gira dentro la transazione dell'avvio, quindi un fallimento a metà annulla tutto;</li>
     *   <li>{@code integrity_check} in coda, prima che quella transazione si chiuda.</li>
     * </ol>
     *
     * <p>⚠️ Il {@code PRAGMA schema_version} finale non è cosmetico: è ciò che invalida lo schema
     * tenuto in memoria dalla connessione. Senza, <b>questa</b> sessione continuerebbe a usare
     * il DEFAULT vecchio fino al riavvio successivo — cioè scriverebbe ancora in UTC proprio
     * l'avvio che ha migrato.</p>
     *
     * <p>Su un DB già a posto (nato da {@link #initSchema()} dalla v28 in poi) la query iniziale
     * non trova niente e il metodo esce <b>senza scrivere</b>: vale la regola dell'avvio a
     * scrittura zero.</p>
     */
    private void migraTimestampLocali() throws SQLException {
        List<Map<String, Object>> tabelle = queryList("""
            SELECT name, sql FROM sqlite_master
            WHERE type='table' AND sql LIKE '%DEFAULT CURRENT_TIMESTAMP%'
            ORDER BY name
        """);
        if (tabelle.isEmpty()) return;

        long cookie = ((Number) queryOne("PRAGMA schema_version").get("schema_version")).longValue();
        List<String> fatte = new ArrayList<>();
        try {
            for (Map<String, Object> t : tabelle) {
                String nome  = (String) t.get("name");
                String sql   = (String) t.get("sql");
                int    apre  = sql.indexOf('(');
                if (apre < 0) continue;   // non è una CREATE TABLE con colonne: non ci riguarda
                String nuovo = sql.replace("DEFAULT CURRENT_TIMESTAMP", DEFAULT_ORA_LOCALE);

                // Prova del testo: stesso corpo, nome diverso. Nasce e muore qui.
                executeRaw("DROP TABLE IF EXISTS " + TABELLA_PROVA);
                executeRaw("CREATE TABLE " + TABELLA_PROVA + " " + nuovo.substring(apre));
                executeRaw("DROP TABLE " + TABELLA_PROVA);

                executePlain("PRAGMA writable_schema=ON");
                execute("UPDATE sqlite_master SET sql=? WHERE type='table' AND name=?", nuovo, nome);
                executePlain("PRAGMA writable_schema=OFF");
                fatte.add(nome);
            }
        } finally {
            // Anche se qualcosa è andato storto: writable_schema aperto su una connessione che
            // continua a vivere è l'unica condizione in cui una query qualsiasi può fare danni.
            executePlain("PRAGMA writable_schema=OFF");
        }

        executePlain("PRAGMA schema_version=" + (cookie + 1));

        Object esito = queryOne("PRAGMA integrity_check").get("integrity_check");
        if (!"ok".equals(String.valueOf(esito)))
            throw new SQLException("migrazione v28 annullata: integrity_check ha risposto '" + esito + "'");

        System.out.println("[Schema v28] created_at/updated_at in ora locale: " + String.join(", ", fatte));

        // Se il testo di una tabella scrivesse CURRENT_TIMESTAMP in un modo che la LIKE non
        // riconosce (spaziatura o maiuscole diverse), quel DEFAULT resterebbe in UTC per sempre
        // e nessuno se ne accorgerebbe: la versione viene comunque timbrata v28.
        for (Map<String, Object> r : queryList(
                "SELECT name FROM sqlite_master WHERE type='table' AND upper(sql) LIKE '%CURRENT_TIMESTAMP%'"))
            System.err.println("[Schema v28] " + r.get("name") + ": CURRENT_TIMESTAMP non riconosciuto"
                             + " nel testo dello schema, quel DEFAULT resta in UTC");
    }

    // ─── App settings nel DB ──────────────────────────────────────────────────

    /** Legge un'impostazione dalla tabella app_settings, con valore di default. */
    public String getAppSetting(String key, String def) {
        try {
            Map<String, Object> row = queryOne("SELECT value FROM app_settings WHERE key=?", key);
            return row != null ? (String) row.get("value") : def;
        } catch (Exception e) {
            // Loggato: un fallimento qui fa usare silenziosamente il default (es. backup.dir
            // "non configurato" quando in realtà è solo la query fallita) — va reso visibile.
            System.err.println("Database.getAppSetting('" + key + "'): " + e.getMessage());
            return def;
        }
    }

    /**
     * Numero massimo di backup da conservare, letto da `backup.max` in modo tollerante.
     *
     * Il valore arriva da un campo di testo in Impostazioni: svuotarlo (o scriverci qualsiasi
     * cosa) lo salvava come stringa non numerica e ogni `Integer.parseInt` successivo lanciava.
     * In `doBackup` questo significava solo un backup manuale fallito, ma nel backup
     * pre-svecchiamento faceva fallire il backup che protegge un'operazione **irreversibile**:
     * si perdeva la rete di sicurezza proprio dove serve di più.
     *
     * Qui si ripiega sul default (10) invece di lanciare, e lo si segnala in app.log. Valori
     * ≤ 0 sono ammessi e significano "nessun limite": è la convenzione che backup() già usa
     * (`if (maxBackups > 0)` per la pulizia dei vecchi).
     */
    public int getBackupMax() {
        String raw = getAppSetting("backup.max", "10");
        try {
            return Integer.parseInt(raw.trim());   // NPE inclusa nel catch: il valore può essere NULL
        } catch (RuntimeException e) {
            System.err.println("Database.getBackupMax: valore backup.max non valido ('" + raw
                    + "'), uso il default 10");
            return 10;
        }
    }

    /** Tutte le impostazioni applicative come mappa chiave→valore. */
    public Map<String, String> getAllAppSettings() {
        try {
            List<Map<String, Object>> rows = queryList("SELECT key, value FROM app_settings");
            Map<String, String> out = new java.util.LinkedHashMap<>();
            for (Map<String, Object> r : rows) out.put((String) r.get("key"), (String) r.get("value"));
            return out;
        } catch (Exception e) {
            System.err.println("Database.getAllAppSettings: " + e.getMessage());
            return Map.of();
        }
    }

    /** Scrive/aggiorna un'impostazione applicativa (upsert su key). */
    public void setAppSetting(String key, String value) {
        try {
            execute("INSERT INTO app_settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, value);
        } catch (Exception e) {
            System.err.println("Database.setAppSetting: " + e.getMessage());
        }
    }

    /** Garantisce l'esistenza dei tag di sistema: Da Telefono, Da Budget, Investimenti e
     *  RAGGRUPPATE (quest'ultimo marca le transazioni-somma create dallo svecchiamento,
     *  vedi {@link #archiveTransactions}: non è un tag utente e non va eliminato). */
    private void ensureSystemTags() throws SQLException {
        // {system_key, default_name, default_color}
        String[][] sys = {
            {"phone",      "Da Telefono", "#58a6ff"},
            {"budget",     "Da Budget",   "#d29922"},
            {"investment", "Investimenti","#3fb950"},
            {"archived",   "RAGGRUPPATE", "#8b949e"},
            // Marca le pianificate di saldo carta generate da syncCardSettlements(): è la
            // chiave con cui l'automatismo ritrova "la sua" pianificata per aggiornarla, invece
            // di riconoscerla dalla descrizione (che l'utente può riscrivere).
            {"cardsettle", "Saldo Carta", "#a371f7"},
            // Movimento straordinario: è avvenuto davvero (resta in saldi, budget, report e
            // nella linea storica del grafico) ma NON va estrapolato in avanti. Serve per gli
            // episodi irripetibili — estinzione mutuo, successione, rate di un acquisto una
            // tantum, rimborsi non ricorrenti — che altrimenti entrano nella mediana e nella
            // dispersione della Previsione Saldo e sporcano ogni "mese tipico".
            {"oneoff", "Straordinario", "#e3b341"}
        };
        // Quali chiavi esistono già: una SELECT sola, prima del ciclo. Serve a NON eseguire
        // l'INSERT quando non c'è niente da creare — cioè in tutti gli avvii tranne il primo.
        //
        // ⚠️ L'"OR IGNORE" protegge i dati, non il file. La riga viene scartata DOPO che il
        // rowid è stato allocato da sqlite_sequence (tags.id è AUTOINCREMENT): il contatore
        // avanza lo stesso, quindi è una transazione di scrittura vera, che nasce e muore
        // senza cambiare un solo dato. Sei tag = sei scritture a ogni avvio, e per OneDrive
        // basta l'header del .db riscritto per dover ricaricare l'INTERO file (nessun delta
        // sui file piccoli): un upload completo del database a ogni apertura dell'app.
        // Misurato: sqlite_sequence(tags) avanzava di 6 per avvio con zero tag creati.
        //
        // L'UPDATE qui sotto invece, quando non matcha nulla, non scrive: resta com'era.
        // Saltarlo insieme all'INSERT è anzi più sicuro: se la chiave è già su un tag e
        // ne esistesse un ALTRO con il nome di default e system_key vuota, l'UPDATE
        // proverebbe a duplicare la chiave → violazione dell'indice UNIQUE su system_key,
        // cioè un'eccezione in fase di avvio. Con la chiave già presente non c'è comunque
        // nulla da adottare.
        Set<String> presenti = new HashSet<>();
        for (var r : queryList("SELECT system_key FROM tags WHERE system_key IS NOT NULL AND system_key<>''"))
            presenti.add((String) r.get("system_key"));

        for (String[] t : sys) {
            if (presenti.contains(t[0])) continue;   // già a posto: nessuna scrittura
            // Crea se non esiste ancora un tag con questa system_key
            executePlain("INSERT OR IGNORE INTO tags(name,color,is_system,system_key) VALUES('" + t[1] + "','" + t[2] + "',1,'" + t[0] + "')");
            // Per tag già esistenti (es. creati prima della v3): imposta system_key e is_system se il nome corrisponde
            executePlain("UPDATE tags SET is_system=1, system_key='" + t[0] + "' WHERE name='" + t[1] + "' AND (system_key IS NULL OR system_key='')");
        }
    }

    /**
     * Marca col tag di sistema "Investimenti" una transazione generata dal portafoglio.
     *
     * Non è cosmetico: il legame vero fra transazione e titolo vive in `portfolio_transactions`,
     * e quello è anche l'unica cosa che l'eliminazione di un titolo porta via. Il tag è la
     * traccia che sopravvive — l'appiglio per ritrovare dalla pagina Transazioni ciò che un
     * giorno dovesse restare scollegato. Fino alla 1.25.15 lo mettevano solo cedole, dividendi,
     * imposte e spese: i bonifici di acquisto e vendita, il rateo e le plusvalenze — cioè gli
     * importi grossi — nascevano senza.
     */
    private void tagInvestment(long txId) throws SQLException {
        Integer tagId = getSystemTagIdByKey("investment");
        if (tagId != null)
            execute("INSERT OR IGNORE INTO transaction_tags(transaction_id,tag_id) VALUES(?,?)", txId, tagId);
    }

    /** ID del tag di sistema con la system_key data (null se assente). */
    private Integer getSystemTagIdByKey(String key) {
        try {
            Map<String, Object> row = queryOne("SELECT id FROM tags WHERE system_key=?", key);
            return row != null ? ((Number) row.get("id")).intValue() : null;
        } catch (Exception e) {
            // Loggato: il null si propaga in archive/coupon/dividend dove viene gestito, ma la
            // causa originale (DB rotto) resterebbe altrimenti invisibile.
            System.err.println("Database.getSystemTagIdByKey('" + key + "'): " + e.getMessage());
            return null;
        }
    }

    /** Su DB nuovo, popola le categorie di default (entrate/uscite); su DB esistente
     *  assicura solo la categoria speciale Trasferimento. */
    private void seedDefaultData() throws SQLException {
        Map<String, Object> cnt = queryOne("SELECT COUNT(*) as c FROM categories");
        if (cnt == null || ((Number) cnt.get("c")).intValue() > 0) {
            // DB già esistente: assicura solo la categoria Trasferimento speciale
            ensureTransferCategory();
            return;
        }
        // Solo il ramo "DB nuovo" va in transazione: sono 19 INSERT che devono valere tutte o
        // nessuna. Interrotte a metà lascerebbero un DB con metà delle categorie di default e
        // nessun modo di accorgersene, perché il controllo qui sopra è "categorie > 0" — al
        // riavvio il seed non ripartirebbe e le mancanti resterebbero mancanti per sempre.
        // Chiamato dal costruttore e da reconnect(), entrambi fuori da una transazione:
        // nessun rischio di annidamento (inTx non è rientrante).
        inTx(() -> { seedDefaultCategories(); return null; });
    }

    /** Le 19 INSERT del seed iniziale. Da chiamare dentro una transazione (vedi seedDefaultData). */
    private void seedDefaultCategories() throws SQLException {

        String[][] expense = {
            {"Alimentari","🛒","#3fb950"}, {"Casa & Utenze","🏠","#58a6ff"},
            {"Trasporti","🚗","#d29922"}, {"Salute","💊","#f85149"},
            {"Ristoranti","🍽️","#a371f7"}, {"Shopping","👕","#f0883e"},
            {"Svago & Sport","🎭","#00d4aa"}, {"Istruzione","📚","#58a6ff"},
            {"Viaggi","✈️","#d29922"}, {"Abbonamenti","📱","#a371f7"},
            {"Assicurazioni","🛡️","#8b949e"}, {"Altro","📦","#6e7681"}
        };
        String[][] income = {
            {"Stipendio","💼","#3fb950"}, {"Freelance","💻","#58a6ff"},
            {"Investimenti","📈","#d29922"}, {"Rimborsi","↩️","#00d4aa"},
            {"Affitti","🏘️","#a371f7"}, {"Altro","💰","#6e7681"}
        };

        for (String[] c : expense)
            execute("INSERT INTO categories(name,type,icon,color,is_default) VALUES(?,?,?,?,1)",
                    c[0], "expense", c[1], c[2]);
        for (String[] c : income)
            execute("INSERT INTO categories(name,type,icon,color,is_default) VALUES(?,?,?,?,1)",
                    c[0], "income", c[1], c[2]);
        ensureTransferCategory();
    }

    /** La categoria Trasferimento è speciale: type='transfer', non cancellabile dall'utente. */
    private void ensureTransferCategory() throws SQLException {
        Map<String, Object> existing = queryOne(
                "SELECT id FROM categories WHERE type='transfer' LIMIT 1");
        if (existing == null)
            execute("INSERT INTO categories(name,type,icon,color,is_default) VALUES(?,?,?,?,1)",
                    "Trasferimento", "transfer", "🔁", "#8b949e");
    }

    /** ID della prima categoria con il nome dato (o null se assente). Usato dal seed di esempio. */
    private Integer catIdByName(String name) throws SQLException {
        Map<String, Object> r = queryOne("SELECT id FROM categories WHERE name=? ORDER BY id LIMIT 1", name);
        return r != null ? ((Number) r.get("id")).intValue() : null;
    }

    /** Crea una sottocategoria sotto parentId (eredita il tipo dal parent) e ne ritorna l'id. */
    private int seedChild(int parentId, String type, String name, String icon, String color) throws SQLException {
        return (int) execute("INSERT INTO categories(name,type,icon,color,parent_id) VALUES(?,?,?,?,?)",
                name, type, icon, color, parentId);
    }

    /** Inserisce una pianificata di esempio (start_date=oggi, attiva). */
    private void seedSched(String desc, String type, Integer catId, double amount, String freq,
                           long accId, String today) throws SQLException {
        execute("""
            INSERT INTO scheduled_transactions
                (description,amount,type,category_id,account_id,to_account_id,
                 frequency,start_date,end_date,is_active,color,reconciled,portfolio_id,original_start_date)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, desc, r2(amount), type, catId, (int) accId, null, freq, today, null, 1, null, 1, null, today);
    }

    /** Imposta un budget master mensile di esempio per una categoria (no-op se catId null). */
    private void seedBudget(Integer catId, int year, double amount) throws SQLException {
        if (catId == null) return;
        execute("""
            INSERT INTO budget_config(category_id, year, mode, master_amount) VALUES(?,?,?,?)
            ON CONFLICT(category_id, year) DO UPDATE SET mode=excluded.mode, master_amount=excluded.master_amount
        """, catId, year, "mensile", r2(amount));
    }

    /**
     * Popola un DB nuovo con dati di esempio articolati (wizard di primo avvio, opzionale):
     * 3 conti (corrente, carta di credito, contanti), alcune categorie di default arricchite con
     * sottocategorie (gerarchia), 10 pianificate ricorrenti e un budget annuale su categorie foglia.
     * Le categorie di default esistono già (seedDefaultData).
     * No-op se ci sono già conti o pianificate, per non duplicare su un DB esistente.
     */
    public Map<String, Object> seedExampleData() throws SQLException {
        Map<String, Object> accCnt = queryOne("SELECT COUNT(*) AS c FROM accounts");
        Map<String, Object> schCnt = queryOne("SELECT COUNT(*) AS c FROM scheduled_transactions");
        if ((accCnt != null && ((Number) accCnt.get("c")).intValue() > 0) ||
            (schCnt != null && ((Number) schCnt.get("c")).intValue() > 0))
            return Map.of("ok", false, "skipped", true);

        return inTx(() -> {
            String today = LocalDate.now().toString();
            int year = LocalDate.now().getYear();

            // 1) Conti: corrente (preferito), carta di credito, contanti
            long accConto = execute("INSERT INTO accounts(name,type,currency,initial_balance,color,icon,is_favorite,is_closed,sort_order) VALUES(?,?,?,?,?,?,?,?,?)",
                    "Conto Corrente", "checking", "EUR", 2500.0, "#58a6ff", "🏦", 1, 0, 1);
            long accCarta = execute("INSERT INTO accounts(name,type,currency,initial_balance,color,icon,is_favorite,is_closed,sort_order) VALUES(?,?,?,?,?,?,?,?,?)",
                    "Carta di Credito", "credit", "EUR", 0.0, "#f0883e", "💳", 0, 0, 2);
            long accCash = execute("INSERT INTO accounts(name,type,currency,initial_balance,color,icon,is_favorite,is_closed,sort_order) VALUES(?,?,?,?,?,?,?,?,?)",
                    "Contanti", "cash", "EUR", 150.0, "#3fb950", "💵", 0, 0, 3);

            // 2) Sottocategorie sotto alcune categorie di default → mostra la gerarchia parent/figlio
            Integer casa = catIdByName("Casa & Utenze"), trasp = catIdByName("Trasporti"), abb = catIdByName("Abbonamenti");
            Integer affitto = null, bollette = null, carburante = null, mezzi = null, streaming = null, internet = null;
            if (casa != null) {
                affitto  = seedChild(casa, "expense", "Affitto/Mutuo", "🔑", "#58a6ff");
                bollette = seedChild(casa, "expense", "Bollette",      "💡", "#d29922");
                           seedChild(casa, "expense", "Manutenzione",  "🔧", "#8b949e");
            }
            if (trasp != null) {
                carburante = seedChild(trasp, "expense", "Carburante",     "⛽", "#d29922");
                mezzi      = seedChild(trasp, "expense", "Mezzi pubblici", "🚌", "#58a6ff");
            }
            if (abb != null) {
                streaming = seedChild(abb, "expense", "Streaming",           "📺", "#a371f7");
                internet  = seedChild(abb, "expense", "Internet & Telefono", "🌐", "#58a6ff");
            }

            // 3) 10 pianificate ricorrenti, distribuite sui tre conti e (dove utile) sulle sottocategorie
            seedSched("Stipendio",            "income",  catIdByName("Stipendio"),                 1600, "monthly", accConto, today);
            seedSched("Affitto/Mutuo",        "expense", affitto != null ? affitto : casa,          650, "monthly", accConto, today);
            seedSched("Bollette luce/gas",    "expense", bollette,                                  110, "monthly", accConto, today);
            seedSched("Internet e telefono",  "expense", internet,                                   32, "monthly", accConto, today);
            seedSched("Netflix",              "expense", streaming,                                   13, "monthly", accCarta, today);
            seedSched("Spesa settimanale",    "expense", catIdByName("Alimentari"),                  90, "weekly",  accCarta, today);
            seedSched("Carburante",           "expense", carburante,                                  60, "monthly", accCarta, today);
            seedSched("Palestra",             "expense", catIdByName("Svago & Sport"),               40, "monthly", accConto, today);
            seedSched("Cena fuori",           "expense", catIdByName("Ristoranti"),                  45, "monthly", accCash,  today);
            seedSched("Assicurazione auto",   "expense", catIdByName("Assicurazioni"),              480, "yearly",  accConto, today);

            // 4) Budget annuale (master mensile) su categorie foglia
            seedBudget(affitto, year, 650);    seedBudget(bollette, year, 120);
            seedBudget(carburante, year, 90);  seedBudget(mezzi, year, 40);
            seedBudget(streaming, year, 15);   seedBudget(internet, year, 32);
            seedBudget(catIdByName("Alimentari"),    year, 350);
            seedBudget(catIdByName("Ristoranti"),    year, 120);
            seedBudget(catIdByName("Salute"),        year, 60);
            seedBudget(catIdByName("Svago & Sport"), year, 80);

            touchSyncMeta();
            logger.log("DATI ESEMPIO CREATI", "conti:3", "pianificate:10", "sottocategorie + budget");
            return Map.of("ok", true, "accounts", 3, "scheduled", 10);
        });
    }

    // ─── Conti ────────────────────────────────────────────────────────────────

    /** Tutti i conti con il saldo calcolato (per gli investment: valore di mercato del portafoglio). */
    public List<Map<String, Object>> getAccounts() throws SQLException {
        // Per investment account: balance = valore di mercato (bond: qty × prezzo% / 100; equity: qty × prezzo).
        // bond_nominal = somma nominale dei bond (valore a scadenza, a 100); bond_market = valore di mercato dei soli bond.
        // Entrambi esposti separatamente per UI che vuole mostrare il totale con bond "a 100" e, in secondo piano, il valore reale.
        return queryList("""
            SELECT a.*,
                CASE WHEN a.type = 'investment' THEN
                    COALESCE((SELECT SUM(""" + SQL_POSITION_MARKET_VALUE + """
                              ) FROM portfolio p WHERE p.account_id = a.id), 0)
                ELSE
                    a.initial_balance + COALESCE(SUM(CASE
                        WHEN t.type='income'   THEN  t.amount
                        WHEN t.type='expense'  THEN -t.amount
                        WHEN t.type='transfer' AND t.account_id    = a.id THEN -t.amount
                        WHEN t.type='transfer' AND t.to_account_id = a.id THEN  t.amount
                        ELSE 0 END), 0)
                END AS balance,
                CASE WHEN a.type = 'investment' THEN
                    COALESCE((SELECT SUM(CASE WHEN p.asset_type='bond' THEN p.quantity ELSE 0 END)
                              FROM portfolio p WHERE p.account_id = a.id), 0)
                ELSE 0 END AS bond_nominal,
                CASE WHEN a.type = 'investment' THEN
                    COALESCE((SELECT SUM(CASE WHEN p.asset_type='bond'
                              THEN p.quantity * COALESCE(NULLIF(p.current_price,0), p.avg_price) / 100.0
                              ELSE 0 END)
                              FROM portfolio p WHERE p.account_id = a.id), 0)
                ELSE 0 END AS bond_market
            FROM accounts a
            LEFT JOIN transactions t ON (t.account_id = a.id OR t.to_account_id = a.id) AND a.type != 'investment'
            GROUP BY a.id
            ORDER BY a.sort_order, a.created_at
        """);
    }

    /** Crea un conto (in coda all'ordinamento) e aggiorna sync_meta. */
    public Map<String, Object> addAccount(JsonObject p) throws SQLException {
        Map<String,Object> maxRow = queryOne("SELECT COALESCE(MAX(sort_order),0)+1 AS next_order FROM accounts");
        int nextOrder = ((Number) maxRow.get("next_order")).intValue();
        long id = execute("INSERT INTO accounts(name,type,currency,initial_balance,color,icon,is_favorite,is_closed,sort_order) VALUES(?,?,?,?,?,?,?,?,?)",
                str(p,"name"), str(p,"type"), str(p,"currency") != null ? str(p,"currency") : "EUR",
                dbl2(p,"initial_balance") != null ? dbl2(p,"initial_balance") : 0.0,
                str(p,"color"), str(p,"icon"),
                intVal(p,"is_favorite") != null ? intVal(p,"is_favorite") : 0, 0, nextOrder);
        touchSyncMeta();
        logger.log("CONTO AGGIUNTO", "id:" + id, "nome:" + str(p,"name"), "tipo:" + str(p,"type"),
                   "saldo_iniziale:" + Giornale.amt(dbl2(p,"initial_balance")));
        return queryOne("SELECT * FROM accounts WHERE id=?", id);
    }

    /** Aggiorna i campi di un conto e sync_meta. */
    public Map<String, Object> updateAccount(int id, JsonObject p) throws SQLException {
        Integer closedRaw = intVal(p,"is_closed"), hiddenRaw = intVal(p,"is_hidden");
        int closed = closedRaw != null ? closedRaw : 0;
        // Invariante: "nascosto" è un sotto-stato di "chiuso" — non esiste un conto nascosto ma
        // ancora aperto. Chi nasconde chiude implicitamente; chi riapre torna visibile.
        int hidden = hiddenRaw != null ? hiddenRaw : 0;
        if (hidden == 1) closed = 1;
        else if (closed == 0) hidden = 0;
        // I 3 campi del saldo automatico hanno senso solo sulle carte: su un altro tipo di conto
        // vanno azzerati, altrimenti un conto ex-carta resterebbe con un automatismo invisibile
        // nella UI (il blocco nel modale compare solo per type='credit') ma ancora attivo.
        boolean isCredit = "credit".equals(str(p,"type"));
        Integer payDay   = isCredit ? intVal(p,"payment_day") : null;
        Integer payAcc   = isCredit ? intVal(p,"payment_account_id") : null;
        int autoSettle   = isCredit && intVal(p,"auto_settle") != null ? intVal(p,"auto_settle") : 0;
        execute("UPDATE accounts SET name=?,type=?,currency=?,initial_balance=?,color=?,icon=?,is_favorite=?,is_closed=?,is_hidden=?,"
              + "payment_day=?,payment_account_id=?,auto_settle=? WHERE id=?",
                str(p,"name"), str(p,"type"), str(p,"currency") != null ? str(p,"currency") : "EUR",
                dbl2(p,"initial_balance") != null ? dbl2(p,"initial_balance") : 0.0,
                str(p,"color"), str(p,"icon"),
                intVal(p,"is_favorite") != null ? intVal(p,"is_favorite") : 0,
                closed, hidden,
                payDay, payAcc, autoSettle,
                id);
        touchSyncMeta();
        logger.log("CONTO MODIFICATO", "id:" + id, "nome:" + str(p,"name"), "tipo:" + str(p,"type"),
                   "chiuso:" + closed, "nascosto:" + hidden);
        return queryOne("SELECT * FROM accounts WHERE id=?", id);
    }

    /**
     * Conteggi di ciò che verrebbe perso eliminando il conto: transazioni (incluse quelle in cui
     * è il conto di destinazione di un trasferimento), pianificate, posizioni di portfolio, più
     * saldo attuale e i trasferimenti in entrata che bloccano l'eliminazione (vedi deleteAccount).
     * Alimenta il dialog del cestino, che propone "chiudi/nascondi" come alternative.
     */
    public Map<String, Object> getAccountUsage(int id) throws SQLException {
        Map<String, Object> res = new java.util.LinkedHashMap<>();
        res.put("id", id);

        Map<String, Object> acc = queryOne(
                "SELECT name, type, is_closed, is_hidden FROM accounts WHERE id=?", id);
        if (acc == null) throw new SQLException("Conto non trovato (id " + id + ").");
        res.put("name", acc.get("name"));
        res.put("type", acc.get("type"));
        res.put("is_closed", acc.get("is_closed"));
        res.put("is_hidden", acc.get("is_hidden"));

        res.put("transactions", countOf(
                "SELECT COUNT(*) AS n FROM transactions WHERE account_id=? OR to_account_id=?", id, id));
        res.put("scheduled", countOf(
                "SELECT COUNT(*) AS n FROM scheduled_transactions WHERE account_id=? OR to_account_id=?", id, id));
        res.put("portfolio", countOf(
                "SELECT COUNT(*) AS n FROM portfolio WHERE account_id=?", id));

        // Trasferimenti in entrata da ALTRI conti: sono quelli che fanno rifiutare l'eliminazione.
        Map<String, Object> inb = queryOne(
                "SELECT COUNT(*) AS n, COALESCE(SUM(amount),0) AS tot FROM transactions " +
                "WHERE to_account_id=? AND account_id<>?", id, id);
        res.put("incoming_transfers", inb != null ? ((Number) inb.get("n")).longValue() : 0L);
        res.put("incoming_amount",    inb != null ? ((Number) inb.get("tot")).doubleValue() : 0.0);

        // Saldo: riuso getAccounts() invece di duplicarne il CASE (bond, trasferimenti, ecc.).
        double balance = 0;
        for (Map<String, Object> a : getAccounts()) {
            if (((Number) a.get("id")).intValue() == id) {
                Object b = a.get("balance");
                if (b instanceof Number n) balance = n.doubleValue();
                break;
            }
        }
        res.put("balance", balance);
        return res;
    }

    /** Esegue una COUNT(*) che espone la colonna "n" e ne restituisce il valore. */
    private long countOf(String sql, Object... params) throws SQLException {
        Map<String, Object> row = queryOne(sql, params);
        return row != null && row.get("n") instanceof Number n ? n.longValue() : 0L;
    }

    /** Riordina i conti (drag&drop): aggiorna sort_order da una lista {id, sort_order}. */
    public void updateAccountOrder(JsonArray items) throws SQLException {
        inTx(() -> {
            for (var el : items) {
                JsonObject obj = el.getAsJsonObject();
                execute("UPDATE accounts SET sort_order=? WHERE id=?",
                        obj.get("sort_order").getAsInt(), obj.get("id").getAsInt());
            }
            return null;
        });
    }

    /** Elimina un conto (le transazioni collegate cadono in cascata via FK). */
    public Map<String, Object> deleteAccount(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT name FROM accounts WHERE id=?", id);

        // Guardia: i trasferimenti IN ENTRATA verso questo conto hanno account_id su un ALTRO
        // conto, quindi non cadono con la CASCADE su account_id — cadrebbe solo to_account_id,
        // che è ON DELETE SET NULL. Resterebbero righe type='transfer' con to_account_id NULL:
        // il CASE di calcolo del saldo (vedi getAccounts) continua ad applicare "-amount" al
        // conto sorgente, che resterebbe scalato per sempre SENZA contropartita, in modo
        // invisibile. Meglio fermarsi e far decidere all'utente.
        Map<String, Object> inb = queryOne(
                "SELECT COUNT(*) AS n, COALESCE(SUM(amount),0) AS tot FROM transactions " +
                "WHERE to_account_id=? AND account_id<>?", id, id);
        long nIn = inb != null ? ((Number) inb.get("n")).longValue() : 0;
        if (nIn > 0) {
            double tot = ((Number) inb.get("tot")).doubleValue();
            throw new SQLException("Impossibile eliminare il conto: ci sono " + nIn
                    + " trasferimenti in entrata da altri conti (" + fmtEur(tot) + ")."
                    + " Eliminali o riassegnali prima, altrimenti i conti di partenza"
                    + " resterebbero scalati senza contropartita.");
        }

        execute("DELETE FROM accounts WHERE id=?", id);
        touchSyncMeta();
        logger.log("CONTO ELIMINATO", "id:" + id, "nome:" + Giornale.s(old != null ? old.get("name") : null));
        return Map.of("id", id, "deleted", true);
    }

    // ─── Categorie ────────────────────────────────────────────────────────────

    /**
     * Restituisce le categorie ordinate per visualizzazione ad albero:
     * prima le categorie parent (parent_id IS NULL), poi le figlie ordinate per parent.
     * Le sottocategorie ereditano il tipo dal parent.
     */
    public List<Map<String, Object>> getCategories() throws SQLException {
        return queryList("""
            SELECT c.*,
                   p.name           AS parent_name,
                   p.type           AS parent_type,
                   p.color          AS parent_color,
                   p.expense_nature AS parent_expense_nature,
                   (SELECT COUNT(*) FROM transactions t WHERE t.category_id = c.id) AS usage_count
            FROM categories c
            LEFT JOIN categories p ON c.parent_id = p.id
            ORDER BY
                COALESCE(p.name, c.name),
                c.parent_id NULLS FIRST,
                c.name
        """);
    }

    /**
     * Le descrizioni che contengono «#», cioè una chiave, con la data dell'ultimo uso e quante
     * volte compaiono: il modale transazione ne ricava le chiavi da suggerire, le più recenti
     * per prime. Qui si filtra solo sul carattere: riconoscere la chiave è compito di
     * {@code descKey} in utils.js, così la regola sta in un posto solo e il resoconto
     * «Per chiave #» e i suggerimenti non possono divergere.
     * Esclude le transazioni-somma della manutenzione ("[RAGGRUPPATE …", vedi groupTransactions).
     */
    public List<Map<String, Object>> getKeyedDescriptions() throws SQLException {
        return queryList("""
            SELECT TRIM(description) AS description, MAX(date) AS last_date, COUNT(*) AS usage_count
            FROM transactions
            WHERE description LIKE '%#%'
              AND TRIM(description) NOT LIKE '[RAGGRUPPATE %'
            GROUP BY TRIM(description)
            ORDER BY last_date DESC
            """);
    }

    /**
     * Le descrizioni con «#» di transazioni <b>e pianificate</b>, con quante righe di ciascuna
     * le portano: la ✕ di un suggerimento ne ricava cosa diventa ogni descrizione togliendo la
     * chiave ({@code descSenzaChiave} in utils.js) e quanti movimenti tocca. Le pianificate
     * contano perché ogni registrazione ricopia la loro descrizione: lasciate com'erano,
     * rimetterebbero in giro la chiave appena tolta. Si filtra solo sul carattere, come in
     * {@link #getKeyedDescriptions}, e per lo stesso motivo.
     */
    public List<Map<String, Object>> getHashDescriptions() throws SQLException {
        return queryList("""
            SELECT description, SUM(tx) AS movimenti, SUM(sc) AS pianificate
            FROM (
                SELECT TRIM(description) AS description, 1 AS tx, 0 AS sc
                FROM transactions
                WHERE description LIKE '%#%'
                  AND TRIM(description) NOT LIKE '[RAGGRUPPATE %'
                UNION ALL
                SELECT TRIM(description), 0, 1
                FROM scheduled_transactions
                WHERE description LIKE '%#%'
            )
            GROUP BY description
            """);
    }

    /**
     * Toglie una chiave # da tutte le descrizioni: ogni coppia {@code {da, a}} riscrive le
     * transazioni e le pianificate la cui descrizione, senza spazi ai bordi, è esattamente
     * {@code da}. Cosa diventa ogni descrizione lo decide utils.js ({@code descSenzaChiave}),
     * perché la regola delle chiavi sta lì sola: qui c'è solo la scrittura, e {@code chiave}
     * serve all'annotazione in cronologia.
     *
     * <p>Il confronto esatto fa anche da guardia: una descrizione cambiata fra la lettura e
     * questa scrittura non corrisponde più e resta com'è. È un gesto solo, quindi si annulla
     * in un colpo dalla Cronologia.</p>
     */
    public Map<String, Object> replaceDescriptions(String chiave, JsonArray coppie) throws SQLException {
        return inTx(() -> {
            int movimenti = 0, pianificate = 0;
            for (var el : coppie) {
                JsonObject o = el.getAsJsonObject();
                String da = o.get("da").getAsString(), a = o.get("a").getAsString();
                if (!da.contains("#") || da.equals(a)) continue;
                execute("""
                    UPDATE transactions SET description=?
                    WHERE TRIM(description)=? AND TRIM(description) NOT LIKE '[RAGGRUPPATE %'
                    """, a, da);
                // changes() conta le sole righe toccate dall'UPDATE, non quelle che i trigger
                // del giornale aggiungono a change_log; ed è esatto perché fra le due istruzioni
                // non può scrivere nessun altro (lockScrittura è già nostro).
                movimenti += ((Number) queryOne("SELECT changes() AS n").get("n")).intValue();
                execute("UPDATE scheduled_transactions SET description=? WHERE TRIM(description)=?", a, da);
                pianificate += ((Number) queryOne("SELECT changes() AS n").get("n")).intValue();
            }
            // Niente da riscrivere → niente scrittura: touchSyncMeta da solo basterebbe a far
            // ricaricare il DB a OneDrive per intero.
            if (movimenti + pianificate > 0) {
                touchSyncMeta();
                logger.log("CHIAVE TOLTA",
                    "chiave:" + chiave,
                    "movimenti:" + movimenti,
                    "pianificate:" + pianificate);
            }
            return Map.of("movimenti", movimenti, "pianificate", pianificate);
        });
    }

    /** Crea una categoria; le sottocategorie ereditano il tipo dal parent. */
    public Map<String, Object> addCategory(JsonObject p) throws SQLException {
        Integer parentId = intVal(p, "parent_id");
        // Le sottocategorie ereditano il tipo dal parent
        String type = str(p, "type");
        if (parentId != null) {
            Map<String, Object> parent = queryOne("SELECT type FROM categories WHERE id=?", parentId);
            if (parent != null) type = (String) parent.get("type");
        }
        int excluded = intVal(p, "excluded_from_budget") != null && intVal(p, "excluded_from_budget") != 0 ? 1 : 0;
        int mobile   = intVal(p, "mobile_favorite") != null && intVal(p, "mobile_favorite") != 0 ? 1 : 0;
        long id = execute(
            "INSERT INTO categories(name,type,icon,color,parent_id,expense_nature,excluded_from_budget,mobile_favorite) VALUES(?,?,?,?,?,?,?,?)",
            str(p,"name"), type, str(p,"icon"), str(p,"color"), parentId, str(p,"expense_nature"), excluded, mobile);
        logger.log("CATEGORIA AGGIUNTA", "id:" + id, "nome:" + str(p,"name"), "tipo:" + type);
        return queryOne("SELECT * FROM categories WHERE id=?", id);
    }

    /**
     * Aggiorna una categoria (eredita il tipo dal parent); vieta di toccare Trasferimento.
     *
     * Sulle categorie marcate da una {@code system_key} non c'è nessun vincolo in più: nome,
     * icona, colore, parent e caselle sono liberi come su ogni altra categoria. Il codice le
     * ritrova dalla chiave, che questo UPDATE non tocca — quindi rinominare "Plusvalenze" è
     * un'operazione sicura, non una trappola come lo era fino alla v24.
     */
    public Map<String, Object> updateCategory(int id, JsonObject p) throws SQLException {
        Map<String, Object> existing = queryOne("SELECT * FROM categories WHERE id=?", id);
        if (existing != null && "transfer".equals(existing.get("type")))
            throw new SQLException("La categoria Trasferimento non può essere modificata");

        Integer parentId = intVal(p, "parent_id");
        String type = str(p, "type");
        if (parentId != null) {
            Map<String, Object> parent = queryOne("SELECT type FROM categories WHERE id=?", parentId);
            if (parent != null) type = (String) parent.get("type");
        }
        int excluded = intVal(p, "excluded_from_budget") != null && intVal(p, "excluded_from_budget") != 0 ? 1 : 0;
        int mobile   = intVal(p, "mobile_favorite") != null && intVal(p, "mobile_favorite") != 0 ? 1 : 0;
        execute("UPDATE categories SET name=?,type=?,icon=?,color=?,parent_id=?,expense_nature=?,excluded_from_budget=?,mobile_favorite=? WHERE id=?",
                str(p,"name"), type, str(p,"icon"), str(p,"color"), parentId, str(p,"expense_nature"), excluded, mobile, id);
        logger.log("CATEGORIA MODIFICATA", "id:" + id, "nome:" + str(p,"name"), "tipo:" + type);
        return queryOne("SELECT * FROM categories WHERE id=?", id);
    }

    /**
     * Attiva/disattiva il flag "usabile da Android" su una categoria — toggle rapido dalla lista,
     * senza aprire il modale (marcarne una decina a mano sarebbe tedioso).
     * Ha senso solo sulle sottocategorie: l'app Android propone unicamente quelle.
     */
    public Map<String, Object> setCategoryMobile(int id, boolean on) throws SQLException {
        execute("UPDATE categories SET mobile_favorite=? WHERE id=?", on ? 1 : 0, id);
        Map<String, Object> row = queryOne("SELECT * FROM categories WHERE id=?", id);
        logger.log("CATEGORIA ANDROID", "id:" + id,
                   "nome:" + Giornale.s(row != null ? row.get("name") : null), "attiva:" + on);
        return row;
    }

    /**
     * Elimina una categoria (figlie in cascata); vieta di eliminare la sola Trasferimento.
     *
     * Nessun divieto sulle categorie con una system_key: sono categorie normali. Qui ci si
     * arriva solo quando la categoria non è usata da niente (lo verifica la UI con
     * getCategoryUsage), quindi non c'è nulla da perdere: la chiave sparisce con la riga e la
     * prossima operazione su titoli ricrea la categoria da zero. Se invece è usata si passa da
     * {@link #reassignCategory}, che porta la chiave sulla destinazione scelta dall'utente.
     */
    public Map<String, Object> deleteCategory(int id) throws SQLException {
        Map<String, Object> existing = queryOne("SELECT * FROM categories WHERE id=?", id);
        if (existing != null && "transfer".equals(existing.get("type")))
            throw new SQLException("La categoria Trasferimento non può essere eliminata");
        logger.log("CATEGORIA ELIMINATA", "id:" + id, "nome:" + Giornale.s(existing != null ? existing.get("name") : null));
        execute("DELETE FROM categories WHERE id=?", id);
        return Map.of("id", id, "deleted", true);
    }

    /**
     * Report spese per "natura" (fissa/variabile/ecc.): aggrega le uscite nel periodo
     * sia per natura sia per categoria, unendo transazioni semplici e righe split.
     */
    public Map<String, Object> getExpenseNatureReport(JsonObject p) throws SQLException {
        String df = p.has("date_from") && !str(p,"date_from").isBlank() ? str(p,"date_from") : null;
        String dt = p.has("date_to")   && !str(p,"date_to").isBlank()   ? str(p,"date_to")   : null;

        // Filtro data per le transazioni (usato in entrambi i rami UNION)
        String dateWhere = "";
        List<Object> dp = new ArrayList<>();
        if (df != null) { dateWhere += " AND t.date >= ?"; dp.add(df); }
        if (dt != null) { dateWhere += " AND t.date <= ?"; dp.add(dt); }

        // Ogni UNION ha lo stesso filtro data → params duplicati
        List<Object> p2 = new ArrayList<>(dp); p2.addAll(dp);

        String byNatureSQL =
            "SELECT nature, SUM(total) AS total, SUM(tx_count) AS tx_count FROM (" +
            // ramo 1: transazioni normali (senza split)
            "SELECT COALESCE(c.expense_nature,pc.expense_nature,'') AS nature," +
            " SUM(t.amount) AS total, COUNT(*) AS tx_count" +
            " FROM transactions t LEFT JOIN categories c ON t.category_id=c.id" +
            " LEFT JOIN categories pc ON c.parent_id=pc.id" +
            " WHERE t.type='expense' AND NOT EXISTS(SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id=t.id)" +
            " AND COALESCE(c.excluded_from_budget,0)=0" +
            dateWhere +
            " GROUP BY COALESCE(c.expense_nature,pc.expense_nature,'')" +
            " UNION ALL " +
            // ramo 2: righe split
            "SELECT COALESCE(sc.expense_nature,spc.expense_nature,'') AS nature," +
            " SUM(ts.amount) AS total, COUNT(DISTINCT t.id) AS tx_count" +
            " FROM transactions t JOIN transaction_splits ts ON ts.transaction_id=t.id" +
            " LEFT JOIN categories sc ON ts.category_id=sc.id" +
            " LEFT JOIN categories spc ON sc.parent_id=spc.id" +
            " WHERE t.type='expense'" + dateWhere +
            " AND COALESCE(sc.excluded_from_budget,0)=0" +
            " GROUP BY COALESCE(sc.expense_nature,spc.expense_nature,'')" +
            ") GROUP BY nature ORDER BY total DESC";

        String byCatSQL =
            "SELECT nature, cat_id, cat_name, parent_name, color, icon, SUM(total) AS total, SUM(tx_count) AS tx_count FROM (" +
            // ramo 1: transazioni normali
            "SELECT COALESCE(c.expense_nature,pc.expense_nature,'') AS nature," +
            " c.id AS cat_id, COALESCE(c.name,'—') AS cat_name, pc.name AS parent_name," +
            " COALESCE(c.color,'#888') AS color, COALESCE(c.icon,'📁') AS icon," +
            " SUM(t.amount) AS total, COUNT(*) AS tx_count" +
            " FROM transactions t LEFT JOIN categories c ON t.category_id=c.id" +
            " LEFT JOIN categories pc ON c.parent_id=pc.id" +
            " WHERE t.type='expense' AND NOT EXISTS(SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id=t.id)" +
            " AND COALESCE(c.excluded_from_budget,0)=0" +
            dateWhere +
            " GROUP BY c.id, COALESCE(c.expense_nature,pc.expense_nature,'')" +
            " UNION ALL " +
            // ramo 2: righe split
            "SELECT COALESCE(sc.expense_nature,spc.expense_nature,'') AS nature," +
            " sc.id AS cat_id, COALESCE(sc.name,'—') AS cat_name, spc.name AS parent_name," +
            " COALESCE(sc.color,'#888') AS color, COALESCE(sc.icon,'📁') AS icon," +
            " SUM(ts.amount) AS total, COUNT(DISTINCT t.id) AS tx_count" +
            " FROM transactions t JOIN transaction_splits ts ON ts.transaction_id=t.id" +
            " LEFT JOIN categories sc ON ts.category_id=sc.id" +
            " LEFT JOIN categories spc ON sc.parent_id=spc.id" +
            " WHERE t.type='expense'" + dateWhere +
            " AND COALESCE(sc.excluded_from_budget,0)=0" +
            " GROUP BY sc.id, COALESCE(sc.expense_nature,spc.expense_nature,'')" +
            ") GROUP BY cat_id, nature ORDER BY nature, total DESC";

        Map<String, Object> result = new java.util.HashMap<>();
        result.put("by_nature",   queryList(byNatureSQL, p2.toArray()));
        result.put("by_category", queryList(byCatSQL,    p2.toArray()));
        return result;
    }

    /** Conta transazioni, righe split, pianificate, budget e figli associati a questa categoria
     *  (e ai suoi figli). Le righe split contano quanto le transazioni: sono importi veri nei
     *  report per categoria, e ignorarle faceva apparire "0 transazioni" categorie che invece
     *  erano usate — vedi {@link #reassignCategory}. */
    public Map<String, Object> getCategoryUsage(int id) throws SQLException {
        String selfOrChild = "(category_id=? OR category_id IN (SELECT id FROM categories WHERE parent_id=?))";
        var tx    = queryOne("SELECT COUNT(*) AS n FROM transactions WHERE category_id=?", id);
        var sp    = queryOne("SELECT COUNT(*) AS n FROM transaction_splits WHERE " + selfOrChild, id, id);
        var sc    = queryOne("SELECT COUNT(*) AS n FROM scheduled_transactions WHERE " + selfOrChild, id, id);
        var bg    = queryOne("SELECT COUNT(*) AS n FROM budgets WHERE category_id=?", id);
        var ch    = queryOne("SELECT COUNT(*) AS n FROM categories WHERE parent_id=?", id);
        var chTxR = queryOne("SELECT COUNT(*) AS n FROM transactions WHERE category_id IN (SELECT id FROM categories WHERE parent_id=?)", id);
        return Map.of(
            "tx_count",        tx    != null ? ((Number) tx.get("n")).longValue()    : 0,
            "split_count",     sp    != null ? ((Number) sp.get("n")).longValue()    : 0,
            "scheduled_count", sc    != null ? ((Number) sc.get("n")).longValue()    : 0,
            "budget_count",    bg    != null ? ((Number) bg.get("n")).longValue()    : 0,
            "child_count",     ch    != null ? ((Number) ch.get("n")).longValue()    : 0,
            "child_tx_count",  chTxR != null ? ((Number) chTxR.get("n")).longValue() : 0
        );
    }

    /** Conta le righe di `table` che soddisfano `where`, con fromId bindato due volte
     *  (il predicato selfOrChild di {@link #reassignCategory} usa due volte lo stesso id). */
    private long countRows(String table, String where, int fromId) throws SQLException {
        Map<String, Object> r = queryOne("SELECT COUNT(*) AS n FROM " + table + " WHERE " + where, fromId, fromId);
        return r != null ? ((Number) r.get("n")).longValue() : 0;
    }

    /**
     * Sposta su toId tutto ciò che punta a fromId (e ai suoi figli), poi elimina la categoria.
     *
     * Oltre alle transazioni sposta anche le RIGHE SPLIT e le PIANIFICATE: entrambe le colonne
     * sono ON DELETE SET NULL, quindi senza questi UPDATE la DELETE finale le lasciava a NULL.
     * Per gli split significava far sparire quegli importi da tutti i report per categoria
     * (budget, torta, tabella categorie/mese, confronto periodi) pur restando nel totale annuo
     * della dashboard — una differenza silenziosa e impossibile da spiegare a posteriori.
     *
     * I budgets della categoria vecchia cadono invece in CASCADE (scelta esistente, non toccata):
     * il budget della categoria di destinazione resta quello suo, senza somme automatiche.
     *
     * ⚠️ Porta con sé anche la {@code system_key}, se ce n'è una — vedi
     * {@link #carrySystemKeys}. Questo gesto ("sposta le plusvalenze su X ed elimina") è
     * esattamente il modo in cui l'utente dice DOVE vanno registrate d'ora in poi.
     */
    public void reassignCategory(int fromId, int toId) throws SQLException {
        // Guardie prima di aprire la transazione. La UI le rispetta già tutte e tre (il menu a
        // tendina esclude sé stessa, le figlie e gli altri tipi), ma il Bridge è raggiungibile
        // anche via HTTP dalla LAN: qui gli esiti sarebbero silenziosi e definitivi.
        Map<String, Object> fromCat = queryOne("SELECT name, type FROM categories WHERE id=?", fromId);
        Map<String, Object> toCat   = queryOne("SELECT name, type, parent_id FROM categories WHERE id=?", toId);
        if (fromCat == null) throw new SQLException("Categoria di partenza inesistente (id:" + fromId + ")");
        if (toCat   == null) throw new SQLException("Categoria di destinazione inesistente (id:" + toId + ")");
        // Stessa categoria: gli UPDATE non farebbero nulla e la DELETE finale la cancellerebbe
        // con tutto dentro, lasciando le sue transazioni senza categoria (ON DELETE SET NULL).
        if (fromId == toId)
            throw new SQLException("Origine e destinazione coincidono: sposteresti «"
                    + fromCat.get("name") + "» su sé stessa e la categoria verrebbe comunque eliminata.");
        // Destinazione figlia dell'origine: la CASCADE su parent_id la eliminerebbe insieme alla
        // madre subito dopo averci spostato tutto — transazioni senza categoria e chiave persa.
        Object toParent = toCat.get("parent_id");
        if (toParent != null && ((Number) toParent).intValue() == fromId)
            throw new SQLException("«" + toCat.get("name") + "» è una sottocategoria di «"
                    + fromCat.get("name") + "»: verrebbe eliminata insieme a lei."
                    + " Scegli una categoria fuori da questo ramo.");
        // Tipi diversi: porterebbe una chiave di sistema (es. le plusvalenze, che sono entrate)
        // su una categoria di uscita, e da lì in poi l'app scriverebbe entrate in una categoria
        // di spesa. Nessun report lo segnalerebbe.
        if (!String.valueOf(fromCat.get("type")).equals(String.valueOf(toCat.get("type"))))
            throw new SQLException("«" + fromCat.get("name") + "» è di tipo "
                    + String.valueOf(fromCat.get("type")) + " e «" + toCat.get("name") + "» di tipo "
                    + String.valueOf(toCat.get("type")) + ": si può spostare solo su una categoria dello stesso tipo.");

        inTx(() -> {
            // "categoria stessa OPPURE una sua figlia": i figli vengono eliminati dalla CASCADE
            // sulla DELETE finale, quindi vanno riassegnati anche loro.
            String selfOrChild = "(category_id=? OR category_id IN (SELECT id FROM categories WHERE parent_id=?))";
            // Conteggi PRIMA degli UPDATE, per il log: execute() ritorna la chiave generata,
            // non il numero di righe modificate. Siamo dentro inTx, quindi la fotografia è coerente.
            long nTx    = countRows("transactions",           selfOrChild, fromId);
            long nSplit = countRows("transaction_splits",     selfOrChild, fromId);
            long nSched = countRows("scheduled_transactions", selfOrChild, fromId);
            execute("UPDATE transactions           SET category_id=? WHERE " + selfOrChild, toId, fromId, fromId);
            execute("UPDATE transaction_splits     SET category_id=? WHERE " + selfOrChild, toId, fromId, fromId);
            execute("UPDATE scheduled_transactions SET category_id=? WHERE " + selfOrChild, toId, fromId, fromId);
            // PRIMA della DELETE: dopo, le chiavi da spostare non sarebbero più leggibili.
            carrySystemKeys(fromId, toId);
            execute("DELETE FROM categories WHERE id=?", fromId);
            touchSyncMeta();
            logger.log("CATEGORIA RIASSEGNATA", "da:" + Giornale.s(fromCat.get("name")),
                       "a:" + Giornale.s(toCat.get("name")),
                       "transazioni:" + nTx, "split:" + nSplit, "pianificate:" + nSched);
            return null;
        });
    }

    /**
     * Trasferisce su toId le system_key della categoria fromId e delle sue figlie, che stanno
     * per essere eliminate. È il pezzo che rende sicuro "sposta ed elimina" senza vietarlo:
     * i movimenti finiscono su toId e, insieme a loro, ci finisce l'indirizzo a cui il codice
     * scriverà i prossimi. Senza, la categoria rinascerebbe vuota al primo movimento e la
     * storia resterebbe spezzata in due.
     *
     * Se toId ha già una chiave sua la nuova NON la sovrascrive (fondere due categorie di
     * sistema in una sola non è rappresentabile: la colonna ne tiene una). In quel caso la
     * chiave si perde e la categoria verrà ricreata al primo movimento — esito imperfetto ma
     * innocuo, e registrato nel log invece di passare inosservato.
     */
    private void carrySystemKeys(int fromId, int toId) throws SQLException {
        List<Map<String, Object>> keys = queryList("""
            SELECT id, name, system_key FROM categories
             WHERE (id=? OR parent_id=?) AND system_key IS NOT NULL AND system_key <> ''
             ORDER BY id
        """, fromId, fromId);
        if (keys.isEmpty()) return;

        Map<String, Object> dest = queryOne("SELECT name, system_key FROM categories WHERE id=?", toId);
        String destKey = dest != null && dest.get("system_key") != null ? dest.get("system_key").toString() : "";
        String destName = dest != null ? String.valueOf(dest.get("name")) : String.valueOf(toId);

        for (Map<String, Object> k : keys) {
            String key = String.valueOf(k.get("system_key"));
            if (!destKey.isBlank()) {
                logger.log("CHIAVE DI SISTEMA PERSA", "chiave:" + key,
                           "da:" + Giornale.s(k.get("name")),
                           "motivo:la destinazione «" + destName + "» ha già la chiave «" + destKey + "»");
                continue;
            }
            // La riga di partenza viene eliminata subito dopo, ma l'indice UNIQUE parziale su
            // system_key vale già ora: si azzera prima la vecchia, poi si scrive la nuova.
            execute("UPDATE categories SET system_key=NULL WHERE id=?", ((Number) k.get("id")).intValue());
            execute("UPDATE categories SET system_key=? WHERE id=?", key, toId);
            destKey = key;
            logger.log("CHIAVE DI SISTEMA SPOSTATA", "chiave:" + key,
                       "da:" + Giornale.s(k.get("name")), "a:" + destName);
        }
    }

    // ─── Transazioni ──────────────────────────────────────────────────────────

    /**
     * Elenco transazioni con filtri dinamici (periodo, tipo, conto/i, categoria/e,
     * tag, ricerca testo, allegati, ecc.) costruiti via WHERE incrementale + parametri
     * bindati. Gestisce anche le righe split per il filtro/somma per categoria.
     */
    public List<Map<String, Object>> getTransactions(JsonObject f) throws SQLException {
        // Pre-calcola il filtro categoria: serve sia nella SELECT (filtered_split_amount) che nella WHERE
        // Supporta sia category_id singolo sia category_ids array (padre + figli)
        List<Integer> filterCatIds = new ArrayList<>();
        if (f.has("category_ids") && f.get("category_ids").isJsonArray()) {
            f.getAsJsonArray("category_ids").forEach(e -> filterCatIds.add(e.getAsInt()));
        } else if (f.has("category_id") && !f.get("category_id").isJsonNull()) {
            filterCatIds.add(f.get("category_id").getAsInt());
        }
        Integer filterCatId = filterCatIds.isEmpty() ? null : filterCatIds.get(0);
        String catInClause = filterCatIds.isEmpty() ? "" :
                filterCatIds.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));

        // Quando si filtra per categoria, aggiunge importo/nome/icona dello split corrispondente
        String filteredSplitCol = !filterCatIds.isEmpty()
                ? ",\n                (SELECT SUM(ts.amount) FROM transaction_splits ts" +
                  " WHERE ts.transaction_id=t.id AND ts.category_id IN (" + catInClause + ")" +
                  ") AS filtered_split_amount" +
                  ",\n                (SELECT sc.name FROM transaction_splits ts" +
                  " JOIN categories sc ON sc.id=ts.category_id" +
                  " WHERE ts.transaction_id=t.id AND ts.category_id IN (" + catInClause + ") LIMIT 1) AS filtered_split_category_name" +
                  ",\n                (SELECT sc.icon FROM transaction_splits ts" +
                  " JOIN categories sc ON sc.id=ts.category_id" +
                  " WHERE ts.transaction_id=t.id AND ts.category_id IN (" + catInClause + ") LIMIT 1) AS filtered_split_category_icon" +
                  ",\n                (SELECT ts.category_id FROM transaction_splits ts" +
                  " WHERE ts.transaction_id=t.id AND ts.category_id IN (" + catInClause + ") LIMIT 1) AS filtered_split_category_id"
                : "";

        StringBuilder sql = new StringBuilder(
            "SELECT t.*,\n" +
            "                c.name  AS category_name, c.icon AS category_icon, c.color AS category_color,\n" +
            "                pc.name AS parent_category_name,\n" +
            "                a.name  AS account_name,  a.color AS account_color,\n" +
            "                ta.name AS to_account_name,\n" +
            "                GROUP_CONCAT(CASE WHEN tg.id IS NOT NULL\n" +
            "                    THEN tg.id || '\u00A7' || tg.name || '\u00A7' || tg.color END, '||') AS tags_concat,\n" +
            // Split e portfolio_id come subquery CORRELATE invece che LEFT JOIN su una derived
            // table con GROUP BY: quest'ultima non \u00e8 appiattibile, quindi SQLite materializzava
            // per intero TUTTI gli split e TUTTI i movimenti di portafoglio a ogni chiamata, anche
            // quando il filtro restituisce 40 righe. Le correlate usano idx_splits_tx/idx_porttx_tx
            // e vengono valutate solo sulle righe che servono (stesso schema gi\u00e0 usato pi\u00f9 sotto
            // da filteredSplitCol).
            // NULLIF(...,0) su split_count per riprodurre esattamente il vecchio comportamento:
            // col LEFT JOIN una transazione senza split otteneva NULL (nessuna riga in sp), mentre
            // COUNT(*) di zero righe darebbe 0. GROUP_CONCAT e MIN su zero righe danno gi\u00e0 NULL.
            "                NULLIF((SELECT COUNT(*) FROM transaction_splits ts\n" +
            "                         WHERE ts.transaction_id = t.id), 0) AS split_count,\n" +
            "                (SELECT GROUP_CONCAT(COALESCE(sc.icon,'') || ' ' || COALESCE(sc.name,'?') || ' (' || PRINTF('%.2f', ts.amount) || '\u20ac)', ' \u00b7 ')\n" +
            "                   FROM transaction_splits ts LEFT JOIN categories sc ON sc.id = ts.category_id\n" +
            "                  WHERE ts.transaction_id = t.id) AS splits_summary,\n" +
            "                (SELECT MIN(pt.portfolio_id) FROM portfolio_transactions pt\n" +
            "                  WHERE pt.transaction_id = t.id) AS portfolio_id" +
            filteredSplitCol + "\n" +
            "            FROM transactions t\n" +
            "            LEFT JOIN categories c  ON t.category_id    = c.id\n" +
            "            LEFT JOIN categories pc ON c.parent_id      = pc.id\n" +
            "            LEFT JOIN accounts   a  ON t.account_id     = a.id\n" +
            "            LEFT JOIN accounts   ta ON t.to_account_id  = ta.id\n" +
            "            LEFT JOIN transaction_tags tt ON tt.transaction_id = t.id\n" +
            "            LEFT JOIN tags tg ON tg.id = tt.tag_id\n" +
            "            WHERE 1=1\n");
        List<Object> params = new ArrayList<>();

        if (f.has("date_from") && !str(f,"date_from").isBlank()) {
            sql.append(" AND t.date >= ?"); params.add(str(f,"date_from"));
        }
        if (f.has("date_to") && !str(f,"date_to").isBlank()) {
            sql.append(" AND t.date <= ?"); params.add(str(f,"date_to"));
        }
        if (!f.has("date_from") && !f.has("date_to")) {
            // Intervallo semiaperto [inizio, inizioSuccessivo) invece di strftime() sulla colonna:
            // le date sono TEXT ISO, quindi il confronto lessicografico è equivalente ma resta
            // sargable e può usare idx_tx_date. Con strftime() SQLite deve leggere ogni riga.
            if (f.has("month") && f.has("year")) {
                LocalDate from = LocalDate.of(f.get("year").getAsInt(), f.get("month").getAsInt(), 1);
                sql.append(" AND t.date >= ? AND t.date < ?");
                params.add(from.toString());
                params.add(from.plusMonths(1).toString());
            } else if (f.has("year")) {
                LocalDate from = LocalDate.of(f.get("year").getAsInt(), 1, 1);
                sql.append(" AND t.date >= ? AND t.date < ?");
                params.add(from.toString());
                params.add(from.plusYears(1).toString());
            }
        }
        if (f.has("type") && !f.get("type").getAsString().isBlank()) {
            sql.append(" AND t.type=?"); params.add(str(f,"type"));
        }
        if (f.has("account_ids") && f.get("account_ids").isJsonArray()
                && f.getAsJsonArray("account_ids").size() > 0) {
            com.google.gson.JsonArray ids = f.getAsJsonArray("account_ids");
            String placeholders = "?,".repeat(ids.size()).replaceAll(",$", "");
            sql.append(" AND (t.account_id IN (").append(placeholders)
               .append(") OR t.to_account_id IN (").append(placeholders).append("))");
            ids.forEach(e -> params.add(e.getAsInt()));
            ids.forEach(e -> params.add(e.getAsInt()));
        } else if (f.has("account_id") && !f.get("account_id").isJsonNull()) {
            sql.append(" AND (t.account_id=? OR t.to_account_id=?)");
            int aid = f.get("account_id").getAsInt();
            params.add(aid); params.add(aid);
        }
        if (!filterCatIds.isEmpty()) {
            sql.append(" AND (t.category_id IN (" + catInClause + ") OR t.id IN (SELECT ts.transaction_id FROM transaction_splits ts WHERE ts.category_id IN (" + catInClause + ")))");
        }
        if (f.has("tag_id") && !f.get("tag_id").isJsonNull()) {
            sql.append(" AND t.id IN (SELECT transaction_id FROM transaction_tags WHERE tag_id=?)");
            params.add(f.get("tag_id").getAsInt());
        }
        if (f.has("id") && !f.get("id").isJsonNull()) {
            sql.append(" AND t.id=?"); params.add(f.get("id").getAsLong());
        }
        if (f.has("search") && !f.get("search").getAsString().isBlank()) {
            sql.append(" AND t.description LIKE ?");
            params.add("%" + str(f,"search") + "%");
        }
        if (f.has("has_attachment") && !f.get("has_attachment").getAsString().isBlank()) {
            if ("1".equals(str(f,"has_attachment"))) {
                sql.append(" AND t.attachment_path IS NOT NULL AND t.attachment_path != ''");
            } else {
                sql.append(" AND (t.attachment_path IS NULL OR t.attachment_path = '')");
            }
        }
        if (f.has("reconciled") && !f.get("reconciled").isJsonNull()) {
            sql.append(" AND t.reconciled=?"); params.add(f.get("reconciled").getAsInt());
        }
        sql.append(" GROUP BY t.id");
        // Sort whitelistato (mai concat raw, protezione SQL injection)
        String sortCol = f.has("sort_col") && !f.get("sort_col").isJsonNull()
                         ? f.get("sort_col").getAsString() : "date";
        boolean asc = !(f.has("sort_dir") && "desc".equalsIgnoreCase(f.get("sort_dir").getAsString()))
                      && !(f.has("sort_desc") && f.get("sort_desc").getAsBoolean());
        String dir = asc ? "ASC" : "DESC";
        String orderBy = switch (sortCol) {
            case "amount"      -> "t.amount " + dir + ", t.date " + dir + ", t.id " + dir;
            case "type"        -> "t.type " + dir + ", t.date " + dir + ", t.id " + dir;
            case "category"    -> "LOWER(COALESCE(c.name,'')) " + dir + ", t.date " + dir + ", t.id " + dir;
            case "account"     -> "LOWER(COALESCE(a.name,'')) " + dir + ", t.date " + dir + ", t.id " + dir;
            case "description" -> "LOWER(COALESCE(t.description,'')) " + dir + ", t.date " + dir + ", t.id " + dir;
            default            -> "t.date " + dir + ", t.id " + dir;  // date
        };
        sql.append(" ORDER BY ").append(orderBy);
        if (f.has("limit")) { sql.append(" LIMIT ?"); params.add(f.get("limit").getAsInt()); }

        List<Map<String, Object>> rows = parseTags(queryList(sql.toString(), params.toArray()));

        // Calcola saldo progressivo quando si filtra per un singolo conto (non investment)
        if (f.has("account_id") && !f.get("account_id").isJsonNull()
                && !f.get("account_id").getAsString().isBlank()) {
            int accountId = f.get("account_id").getAsInt();
            Map<String, Object> acc = queryOne("SELECT initial_balance, type FROM accounts WHERE id=?", accountId);
            if ("investment".equals(acc != null ? acc.get("type") : null)) return rows; // saldo progressivo non applicabile
            double init = acc != null && acc.get("initial_balance") != null
                    ? ((Number) acc.get("initial_balance")).doubleValue() : 0.0;
            // Window function SQLite: saldo cumulativo per ogni tx del conto, calcolato lato DB
            List<Map<String, Object>> balRows = queryList("""
                SELECT id, ? + SUM(CASE
                    WHEN type='income'                       THEN  amount
                    WHEN type='expense'                      THEN -amount
                    WHEN type='transfer' AND account_id=?    THEN -amount
                    WHEN type='transfer' AND to_account_id=? THEN  amount
                    ELSE 0 END) OVER (ORDER BY date, id) AS balance
                FROM transactions
                WHERE account_id=? OR to_account_id=?
            """, init, accountId, accountId, accountId, accountId);
            Map<Long, Double> balMap = new java.util.HashMap<>(balRows.size());
            for (Map<String, Object> r : balRows) {
                balMap.put(((Number) r.get("id")).longValue(),
                           ((Number) r.get("balance")).doubleValue());
            }
            for (Map<String, Object> row : rows) {
                long id = ((Number) row.get("id")).longValue();
                row.put("balance", balMap.getOrDefault(id, null));
            }
        }

        return rows;
    }

    /** Inserisce una transazione con eventuali tag e split, in un'unica transazione SQL. */
    public Map<String, Object> addTransaction(JsonObject p) throws SQLException {
        return inTx(() -> insertTransactionNoTx(p));
    }

    /**
     * Corpo di {@link #addTransaction} SENZA aprire una transazione SQL.
     * Estratto perché {@code inTx} non è rientrante: chi è già dentro una transazione
     * (vedi {@link #addTransactionAndAdvanceScheduled}) deve poter inserire senza annidare.
     * Non chiamarlo fuori da un {@code inTx}.
     */
    private Map<String, Object> insertTransactionNoTx(JsonObject p) throws SQLException {
        int reconciled = p.has("reconciled") && !p.get("reconciled").isJsonNull()
                ? p.get("reconciled").getAsInt() : 0;
        long id = execute("""
            INSERT INTO transactions(date,amount,type,category_id,account_id,to_account_id,description,color,reconciled)
            VALUES(?,?,?,?,?,?,?,?,?)
        """, str(p,"date"), dbl2(p,"amount"), str(p,"type"),
                intVal(p,"category_id"), p.get("account_id").getAsInt(),
                intVal(p,"to_account_id"),
                str(p,"description") != null ? str(p,"description") : "",
                str(p,"color"), reconciled);
        saveTags(id, p);
        saveSplits(id, p);
        touchSyncMeta();
        Map<String, Object> tx = getTransactionById(id);
        logger.log("TRANSAZIONE AGGIUNTA",
            "id:" + id,
            "data:" + str(p,"date"),
            "tipo:" + str(p,"type"),
            "importo:" + Giornale.amt(dbl2(p,"amount")),
            "conto:" + Giornale.s(tx != null ? tx.get("account_name") : null),
            "categoria:" + logCategoria(id, tx),
            "descrizione:" + Giornale.s(str(p,"description")));
        return tx;
    }

    /**
     * "Esegui ora" una pianificata: inserisce la transazione E avanza la pianificata
     * in un'UNICA transazione SQL.
     *
     * Prima il frontend faceva due chiamate separate (addTransaction, poi advanceScheduled):
     * se la seconda falliva — o se l'app si chiudeva nel mezzo — la transazione era già
     * committata ma la pianificata restava alla stessa data. Al tentativo successivo l'utente
     * la ritrovava da registrare e la registrava di nuovo: **doppia registrazione**, con un
     * movimento in più nei saldi e nei report, e niente che segnalasse l'accaduto.
     * Essendo tutto in una sola transazione, ora o valgono entrambe o nessuna delle due.
     */
    public Map<String, Object> addTransactionAndAdvanceScheduled(
            JsonObject p, int scheduledId, String registeredDate) throws SQLException {
        // Calcolo della prossima occorrenza fuori dalla transazione (sola lettura + date)
        AdvancePlan plan = planAdvance(scheduledId, registeredDate);
        return inTx(() -> {
            Map<String, Object> tx = insertTransactionNoTx(p);
            Integer txId = tx != null && tx.get("id") != null
                    ? ((Number) tx.get("id")).intValue() : null;
            applyAdvance(plan, txId, registeredDate);
            return tx;
        });
    }

    // ── Import coda pendenti da Android (pending.jsonl) ──────────────────────────
    // Android non scrive mai nel DB condiviso: accoda le transazioni in un file JSON-lines
    // `pending.jsonl` accanto al DB su OneDrive (via Microsoft Graph, vedi CLAUDE.md «Android»).
    // Qui, all'avvio, le importiamo nel DB vero.
    // Ogni riga ha un `id` (UUID) usato per l'idempotenza (tabella imported_pending): se il DB
    // è già stato aggiornato e sincronizzato ma la riga della coda non è ancora arrivata marcata
    // `applied` sul telefono, l'id già registrato ci impedisce di importarla due volte.

    /** Path del file coda, accanto al DB corrente. */
    private Path pendingQueuePath() {
        Path db = Paths.get(currentDbPath);
        Path dir = db.getParent();
        return (dir != null ? dir : Paths.get(".")).resolve("pending.jsonl");
    }

    /**
     * Crea pending.jsonl vuoto accanto al DB se non esiste. Nato quando il telefono scriveva via
     * SAF, che non sa creare documenti su OneDrive; dal 2026-12-09 il telefono scrive via Graph e
     * il file lo sa creare da sé (PUT con If-None-Match: *), quindi questo non è più necessario,
     * solo innocuo: un file già lì fa rispondere 412 al telefono, che rilegge e riprova.
     * Best-effort: se la creazione fallisce (permessi, path), non è fatale.
     */
    private void ensurePendingQueueExists() {
        Path queue = pendingQueuePath();
        if (Files.exists(queue)) return;
        try {
            Files.createFile(queue);
            logger.log("CODA CREATA", "file:" + queue);
        } catch (IOException e) {
            logger.log("CODA — ERRORE CREAZIONE", "file:" + queue, "err:" + e.getMessage());
        }
    }

    /**
     * Importa le transazioni della coda pending.jsonl non ancora applicate.
     * Ritorna la lista delle transazioni importate ora (vuota se nessuna o file assente).
     *
     * Idempotente: le righe con id già presente in `imported_pending` non vengono reimportate,
     * ma vengono comunque **ri-marcate `applied`** nel file. Quest'ultima parte era promessa dal
     * javadoc e non fatta: senza, una riga importata in una sessione precedente la cui
     * riscrittura non era mai arrivata al telefono restava `applied:false` per sempre — Android
     * continuava a scalarne l'importo dal saldo mostrato e la riga non diventava mai eleggibile
     * per la pulizia dei 30 giorni.
     */
    public List<Map<String, Object>> importPending() throws SQLException {
        Path queue = pendingQueuePath();
        ensurePendingQueueExists();   // il file c'è da subito, anche prima del primo invio dal telefono
        if (!Files.exists(queue)) return List.of();

        // Impronta (size+mtime) PRIMA della lettura: la riscrittura in fondo sostituisce il file
        // con le sole righe lette qui, quindi va saltata se nel frattempo OneDrive ha portato
        // altre righe dal telefono — riscrivere le cancellerebbe DEFINITIVAMENTE, e l'import
        // parte al boot, cioè nel momento di massima attività di sync.
        long sizeBefore, mtimeBefore;
        try {
            sizeBefore  = Files.size(queue);
            mtimeBefore = Files.getLastModifiedTime(queue).toMillis();
        } catch (IOException e) {
            logger.log("IMPORT CODA — ERRORE LETTURA", "file:" + queue, "err:" + e.getMessage());
            return List.of();
        }

        List<String> lines;
        try {
            lines = Files.readAllLines(queue, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.log("IMPORT CODA — ERRORE LETTURA", "file:" + queue, "err:" + e.getMessage());
            return List.of();
        }

        // Tabella di idempotenza (fuori dallo schema versionato: CREATE IF NOT EXISTS locale).
        execute("CREATE TABLE IF NOT EXISTS imported_pending (id TEXT PRIMARY KEY, imported_at TEXT)");

        int phoneTagId = phoneTagId();
        // Soglia pulizia: le righe già applicate più vecchie di 30 giorni vengono rimosse dal file
        // (così non cresce all'infinito). 30 giorni è ben oltre qualsiasi ritardo di sync OneDrive,
        // quindi nessun rischio di doppio conteggio del saldo su Android. L'id resta comunque in
        // imported_pending → anche se una riga vecchia riapparisse, l'idempotenza la bloccherebbe.
        java.time.Instant cleanupBefore = java.time.Instant.now().minus(30, java.time.temporal.ChronoUnit.DAYS);
        List<Map<String, Object>> imported = new ArrayList<>();
        boolean fileChanged = false;
        List<String> rewritten = new ArrayList<>(lines.size());

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;   // salta righe vuote (non le riscriviamo)

            JsonObject o;
            try {
                o = com.google.gson.JsonParser.parseString(trimmed).getAsJsonObject();
            } catch (Exception e) {
                rewritten.add(line);           // riga illeggibile: conservala com'è, non perderla
                continue;
            }

            boolean applied = o.has("applied") && o.get("applied").getAsBoolean();
            String id = o.has("id") && !o.get("id").isJsonNull() ? o.get("id").getAsString() : null;

            // Riga ANNULLATA dal telefono (✕ in PendingActivity): Android la marca
            // applied:true + cancelled:true invece di cancellarla fisicamente, perché il file
            // coda non può accorciarsi dal lato Android (scrittura SAF senza truncate).
            // Il ramo di import qui sotto la salta già grazie ad applied; la logghiamo una volta
            // sola, la prima volta che la vediamo, così resta traccia di perché non è mai arrivata.
            boolean cancelled = o.has("cancelled") && !o.get("cancelled").isJsonNull()
                                && o.get("cancelled").getAsBoolean();
            if (cancelled && id != null && !alreadyImported(id)) {
                execute("INSERT OR IGNORE INTO imported_pending(id,imported_at) VALUES(?,?)",
                        id, adesso());
                logger.log("CODA — RIGA ANNULLATA DAL TELEFONO", "id:" + id,
                           "data:" + Giornale.s(o.has("date") ? o.get("date").getAsString() : null),
                           "importo:" + Giornale.s(o.has("amount") ? o.get("amount").getAsString() : null),
                           "descrizione:" + Giornale.s(o.has("description") ? o.get("description").getAsString() : null));
            }

            // Pulizia: riga già applicata e abbastanza vecchia → non riscriverla (rimossa dal file).
            if (applied && isOlderThan(o, cleanupBefore)) {
                fileChanged = true;
                continue;
            }

            if (!applied && id != null && !alreadyImported(id)) {
                // Ordine voluto: prima la transazione (in una sua inTx atomica), poi registra l'id.
                // Non annidiamo le inTx (l'implementazione di inTx non è rientrante). Nel caso raro
                // in cui addTransaction committi ma l'INSERT sotto fallisca, un futuro ri-import
                // produrrebbe un DUPLICATO VISIBILE (tag phone, compare nella notifica) — che noti e
                // cancelli — invece di una perdita silenziosa: preferibile per un'app personale.
                // try/catch PER RIGA: una voce malformata (campo mancante, importo non numerico)
                // non deve interrompere l'import delle righe successive. La riga fallita NON viene
                // marcata "applied" né registrata in imported_pending → resta in coda e verrà
                // ritentata al prossimo import (se corretta a monte).
                try {
                    Map<String, Object> tx = applyPendingEntry(o, phoneTagId);
                    execute("INSERT OR IGNORE INTO imported_pending(id,imported_at) VALUES(?,?)",
                            id, adesso());
                    if (tx != null) imported.add(tx);
                    o.addProperty("applied", true);
                    fileChanged = true;
                } catch (Exception e) {
                    System.err.println("Database.importPending: riga coda non applicata (id=" + id
                            + "): " + e.getMessage());
                    logger.log("IMPORT CODA — RIGA SALTATA", "id:" + id, "err:" + e.getMessage());
                    // riga conservata invariata sotto (rewritten.add) per ritentare in futuro
                }
            } else if (!applied && id != null) {
                // Riga GIÀ IMPORTATA in una sessione precedente ma ancora `applied:false` nel file:
                // succede quando il DB è stato aggiornato e sincronizzato mentre la riscrittura
                // della coda non è mai arrivata al telefono (errore di scrittura, oppure la
                // riscrittura saltata dalla guardia size+mtime poco più sotto).
                //
                // Prima non veniva ri-marcata: il ramo sopra è l'unico che scriveva `applied` ed
                // è escluso da alreadyImported(). Conseguenze, entrambe permanenti:
                //   - Android considera la riga ancora pendente e continua a scalarne l'importo
                //     dal saldo mostrato PER SEMPRE, mentre nel DB la transazione c'è già → saldo
                //     del telefono sbagliato in modo stabile;
                //   - restando `applied:false` non diventa mai eleggibile per la pulizia dei 30
                //     giorni, quindi la coda cresce senza limite.
                // Nessun rischio di doppio import: l'id è in imported_pending, quindi la
                // transazione non viene ricreata — qui si allinea solo il marcatore nel file.
                o.addProperty("applied", true);
                fileChanged = true;
                logger.log("CODA — RIGA RI-MARCATA APPLIED", "id:" + id,
                           "motivo:già importata in una sessione precedente");
            }
            rewritten.add(o.toString());
        }

        if (fileChanged) {
            try {
                // Rileggi l'impronta: se il file è cambiato durante l'import (OneDrive che
                // completa il download di righe nuove, o il telefono che accoda mentre siamo
                // qui), `rewritten` NON le contiene e la Files.write le distruggerebbe.
                // Saltare è sicuro: le transazioni lette sono già nel DB e i loro id sono in
                // imported_pending, quindi il prossimo import non le duplica e ri-marca applied.
                long sizeNow  = Files.size(queue);
                long mtimeNow = Files.getLastModifiedTime(queue).toMillis();
                if (sizeNow != sizeBefore || mtimeNow != mtimeBefore) {
                    logger.log("IMPORT CODA — RISCRITTURA SALTATA (file modificato)", "file:" + queue,
                               "size:" + sizeBefore + "→" + sizeNow,
                               "mtime:" + mtimeBefore + "→" + mtimeNow);
                } else {
                    Files.write(queue, rewritten, java.nio.charset.StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                // La scrittura del file "applied" è best-effort: le transazioni sono già nel DB e
                // registrate in imported_pending, quindi anche se qui fallisce non c'è doppio import.
                logger.log("IMPORT CODA — ERRORE SCRITTURA applied", "file:" + queue, "err:" + e.getMessage());
            }
        }

        if (!imported.isEmpty())
            logger.log("IMPORT CODA", "importate:" + imported.size());
        return imported;
    }

    /**
     * Legge la coda pending.jsonl senza applicarla (per la visualizzazione in Impostazioni).
     * Ritorna una riga per ogni entry valida, con i campi grezzi + `applied`. Le righe illeggibili
     * sono saltate. I nomi di conto/categoria li risolve il frontend.
     */
    public List<Map<String, Object>> readPendingRaw() {
        Path queue = pendingQueuePath();
        if (!Files.exists(queue)) return List.of();
        List<String> lines;
        try {
            lines = Files.readAllLines(queue, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            try {
                JsonObject o = com.google.gson.JsonParser.parseString(trimmed).getAsJsonObject();
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id",            o.has("id") && !o.get("id").isJsonNull() ? o.get("id").getAsString() : null);
                r.put("created",       o.has("created") && !o.get("created").isJsonNull() ? o.get("created").getAsString() : null);
                r.put("applied",       o.has("applied") && o.get("applied").getAsBoolean());
                // Annullata dal telefono: è applied come le importate, ma per motivi opposti —
                // il frontend la distingue così invece di mostrarla come "già importata".
                r.put("cancelled",     o.has("cancelled") && !o.get("cancelled").isJsonNull()
                                       && o.get("cancelled").getAsBoolean());
                r.put("date",          o.has("date") ? o.get("date").getAsString() : null);
                r.put("amount",        o.has("amount") ? o.get("amount").getAsDouble() : 0.0);
                r.put("type",          o.has("type") ? o.get("type").getAsString() : null);
                r.put("category_id",   o.has("category_id") && !o.get("category_id").isJsonNull() ? o.get("category_id").getAsInt() : null);
                r.put("account_id",    o.has("account_id") ? o.get("account_id").getAsInt() : null);
                r.put("to_account_id", o.has("to_account_id") && !o.get("to_account_id").isJsonNull() ? o.get("to_account_id").getAsInt() : null);
                r.put("description",   o.has("description") && !o.get("description").isJsonNull() ? o.get("description").getAsString() : "");
                out.add(r);
            } catch (Exception e) {
                // Riga della coda illeggibile: saltala ma logga (import da telefono robusto,
                // una riga malformata non deve bloccare le altre né sparire in silenzio).
                System.err.println("Database.readPendingRaw: riga illeggibile saltata: " + e.getMessage());
            }
        }
        return out;
    }

    private boolean alreadyImported(String id) throws SQLException {
        return queryOne("SELECT 1 FROM imported_pending WHERE id=?", id) != null;
    }

    /** True se il campo `created` (ISO-8601) della riga è precedente alla soglia. Se manca o è
     *  illeggibile ritorna false (per prudenza la riga viene conservata, non rimossa). */
    private boolean isOlderThan(JsonObject o, java.time.Instant threshold) {
        if (!o.has("created") || o.get("created").isJsonNull()) return false;
        try {
            return java.time.Instant.parse(o.get("created").getAsString()).isBefore(threshold);
        } catch (Exception e) {
            return false;
        }
    }

    /** Id del tag di sistema "phone" (creato da {@link #ensureSystemTags}, chiamato da initSchema). */
    private int phoneTagId() throws SQLException {
        Map<String, Object> r = queryOne("SELECT id FROM tags WHERE system_key='phone' LIMIT 1");
        return r != null ? ((Number) r.get("id")).intValue() : 0;
    }

    /** Applica una singola entry della coda come nuova transazione, taggata "phone". */
    private Map<String, Object> applyPendingEntry(JsonObject e, int phoneTagId) throws SQLException {
        // Valida i campi obbligatori con un messaggio chiaro: se manca qualcosa il chiamante
        // (importPending, try/catch per riga) logga questo errore leggibile invece di una
        // criptica UnsupportedOperationException/NPE di Gson, e salta la sola riga.
        for (String req : new String[]{"date", "amount", "type", "account_id"}) {
            if (!e.has(req) || e.get(req).isJsonNull())
                throw new IllegalArgumentException("campo obbligatorio mancante: " + req);
        }
        JsonObject p = new JsonObject();
        p.addProperty("date", e.get("date").getAsString());
        p.addProperty("amount", e.get("amount").getAsDouble());
        p.addProperty("type", e.get("type").getAsString());
        if (e.has("category_id") && !e.get("category_id").isJsonNull())
            p.addProperty("category_id", e.get("category_id").getAsInt());
        p.addProperty("account_id", e.get("account_id").getAsInt());
        if (e.has("to_account_id") && !e.get("to_account_id").isJsonNull())
            p.addProperty("to_account_id", e.get("to_account_id").getAsInt());
        p.addProperty("description",
                e.has("description") && !e.get("description").isJsonNull() ? e.get("description").getAsString() : "");
        // reconciled=1: il tag "phone" è già il segnale di "da telefono da controllare" (notifica
        // dedicata). Marcarla anche "da verificare" sarebbe un doppione; inoltre reconciled=1 la
        // include nel saldo riconciliato.
        p.addProperty("reconciled", 1);
        if (phoneTagId > 0) {
            JsonArray tags = new JsonArray();
            tags.add(phoneTagId);
            p.add("tag_ids", tags);
        }
        return addTransaction(p);
    }

    /** Aggiorna una transazione (tag, split, e prezzo dello storico portfolio se collegato). */
    public Map<String, Object> updateTransaction(int id, JsonObject p) throws SQLException {
        // Guardia speculare a quella di deleteTransaction (D3), per la stessa ragione.
        // L'UPDATE più sotto allinea portfolio_transactions.price SOLO per 'coupon'/'expense':
        // per un acquisto o una vendita, cambiare l'importo lasciava lo storico e soprattutto
        // portfolio.avg_price fermi al valore vecchio, perché non c'è nulla che li ricalcoli
        // (lo fa solo deletePortfolioTransaction). Risultato: costo di carico sbagliato su cui
        // si basa tutto il P&L successivo, senza alcun segnale.
        //
        // Guardia GRADUATA, come per la delete: si blocca solo se cambia davvero un campo che
        // sposta la posizione (importo). Data, descrizione, colore, tag, categoria e stato di
        // riconciliazione restano modificabili: non toccano quantity/avg_price.
        // ⚠️ Vale anche per le righe FIGLIE di una vendita (parent_pt_id non nullo, oggi la
        // plusvalenza): il loro importo non è un dato libero, è quello che tiene a zero il conto
        // titoli sulla posizione chiusa. Cambiarlo qui lo sbilancia in silenzio, e la vendita
        // continuerebbe a raccontare un guadagno diverso da quello registrato.
        Map<String, Object> ptLink = queryOne(
            "SELECT pt.type, pt.price, pt.parent_pt_id, COALESCE(p2.ticker, p2.name, '?') AS titolo, " +
            "       t.amount AS old_amount " +
            "FROM portfolio_transactions pt " +
            "LEFT JOIN portfolio p2 ON p2.id = pt.portfolio_id " +
            "JOIN transactions t ON t.id = pt.transaction_id " +
            "WHERE pt.transaction_id=? AND (pt.type IN ('buy','sell') OR pt.parent_pt_id IS NOT NULL) LIMIT 1", id);
        if (ptLink != null) {
            double oldAmount = ((Number) ptLink.get("old_amount")).doubleValue();
            double newAmount = dbl2(p, "amount");
            if (Math.abs(oldAmount - newAmount) > 0.005) {
                if (ptLink.get("parent_pt_id") != null)
                    throw new SQLException("Questo movimento è la contropartita di una vendita di "
                            + ptLink.get("titolo") + " (" + ptRowLabel(ptLink) + "): cambiarne l'importo"
                            + " sbilancerebbe il conto investimenti, che sulla posizione chiusa deve"
                            + " tornare a zero. Correggi l'operazione dalla scheda del titolo.");
                boolean acquisto = "buy".equals(ptLink.get("type"));
                throw new SQLException("Questa transazione è " + (acquisto ? "un acquisto" : "una vendita")
                        + " di " + ptLink.get("titolo") + ": cambiarne l'importo lascerebbe la posizione"
                        + " in portafoglio con prezzo medio sbagliato."
                        + " Correggi l'operazione dalla scheda del titolo.");
            }
        }
        return inTx(() -> {
            int reconciled = p.has("reconciled") && !p.get("reconciled").isJsonNull()
                    ? p.get("reconciled").getAsInt() : 0;
            execute("""
                UPDATE transactions SET date=?,amount=?,type=?,category_id=?,account_id=?,
                    to_account_id=?,description=?,color=?,reconciled=? WHERE id=?
            """, str(p,"date"), dbl2(p,"amount"), str(p,"type"),
                    intVal(p,"category_id"), p.get("account_id").getAsInt(),
                    intVal(p,"to_account_id"),
                    str(p,"description") != null ? str(p,"description") : "",
                    str(p,"color"), reconciled, id);
            saveTags(id, p);
            saveSplits(id, p);
            // Allinea l'importo nello storico del titolo per i movimenti autonomi: cedola,
            // dividendo, imposta e spesa. Senza 'dividend' e 'tax' (che prima mancavano) la
            // scheda del titolo continuava a mostrare la cifra vecchia mentre il conto era già
            // stato corretto — due numeri diversi per lo stesso movimento.
            // 'buy'/'sell' e le righe figlie non compaiono qui: l'importo non è modificabile,
            // lo impedisce la guardia sopra.
            execute("UPDATE portfolio_transactions SET price=? WHERE transaction_id=? AND type IN ('coupon','dividend','tax','expense')",
                    dbl2(p,"amount"), id);
            touchSyncMeta();
            Map<String, Object> tx = getTransactionById(id);
            logger.log("TRANSAZIONE MODIFICATA",
                "id:" + id,
                "data:" + str(p,"date"),
                "tipo:" + str(p,"type"),
                "importo:" + Giornale.amt(dbl2(p,"amount")),
                "conto:" + Giornale.s(tx != null ? tx.get("account_name") : null),
                "categoria:" + logCategoria(id, tx),
                "descrizione:" + Giornale.s(str(p,"description")));
            return tx;
        });
    }

    /** Imposta lo stato di conciliazione di una transazione. */
    public Map<String, Object> updateTransactionReconciled(int id, boolean reconciled) throws SQLException {
        execute("UPDATE transactions SET reconciled=? WHERE id=?", reconciled ? 1 : 0, id);
        touchSyncMeta();
        logger.log("CONCILIAZIONE", "id:" + id, "stato:" + (reconciled ? "conciliata" : "non conciliata"));
        return Map.of("ok", true);
    }

    /** Saldo totale e saldo conciliato di un conto (per gli investment: valore di mercato). */
    public Map<String, Object> getAccountSummary(int accountId) throws SQLException {
        Map<String, Object> acc = queryOne("SELECT initial_balance, type FROM accounts WHERE id=?", accountId);
        // Per i conti investment il saldo è il valore di mercato del portfolio, non le transazioni
        if (acc != null && "investment".equals(acc.get("type"))) {
            Map<String, Object> portVal = queryOne(
                "SELECT COALESCE(SUM(" + SQL_POSITION_MARKET_VALUE + "), 0) AS val " +
                "FROM portfolio p WHERE p.account_id=?", accountId);
            double val = portVal != null ? ((Number) portVal.get("val")).doubleValue() : 0.0;
            // market_value: la barra di Transazioni deve chiamarlo "Valore di mercato", non
            // "Saldo" — non è la somma dei movimenti, e i due numeri non si confrontano.
            return Map.of("balance", val, "reconciled_balance", val, "market_value", true);
        }
        double init = acc != null && acc.get("initial_balance") != null
                ? ((Number) acc.get("initial_balance")).doubleValue() : 0.0;
        Map<String, Object> tot = queryOne("""
            SELECT COALESCE(SUM(CASE
                WHEN type='income'                             THEN  amount
                WHEN type='expense'                            THEN -amount
                WHEN type='transfer' AND account_id=?          THEN -amount
                WHEN type='transfer' AND to_account_id=?       THEN  amount
                ELSE 0 END), 0) AS delta
            FROM transactions WHERE account_id=? OR to_account_id=?
        """, accountId, accountId, accountId, accountId);
        Map<String, Object> rec = queryOne("""
            SELECT COALESCE(SUM(CASE
                WHEN type='income'                             THEN  amount
                WHEN type='expense'                            THEN -amount
                WHEN type='transfer' AND account_id=?          THEN -amount
                WHEN type='transfer' AND to_account_id=?       THEN  amount
                ELSE 0 END), 0) AS delta
            FROM transactions WHERE (account_id=? OR to_account_id=?) AND reconciled=1
        """, accountId, accountId, accountId, accountId);
        double balance = init + ((Number) tot.get("delta")).doubleValue();
        double reconciledBalance = init + ((Number) rec.get("delta")).doubleValue();
        return Map.of("balance", balance, "reconciled_balance", reconciledBalance);
    }

    /**
     * Elimina una transazione (tag e split cadono in cascata via FK).
     *
     * Rifiuta le transazioni generate da un acquisto o da una vendita di titoli.
     * portfolio_transactions.transaction_id è ON DELETE CASCADE, quindi la riga di storico
     * cadrebbe insieme alla transazione, ma la POSIZIONE resterebbe intatta: portfolio.quantity
     * e avg_price non vengono ricalcolati da nessuna parte. Il risultato è un portafoglio che
     * dichiara titoli non più pagati (patrimonio gonfiato) e un costo di carico su cui si basa
     * tutto il P&L successivo. Non è nemmeno annullabile: l'undo ricrea la transazione con un
     * id nuovo, quindi il legame con la posizione è perso per sempre.
     * La strada corretta è annullare l'operazione dalla scheda del titolo, che aggiorna
     * quantità e prezzo medio insieme allo storico (vedi deletePortfolioTransaction).
     *
     * Cedole, dividendi, imposte e spese ('coupon'/'dividend'/'tax'/'expense') restano
     * eliminabili quando sono movimenti AUTONOMI: non toccano quantity/avg_price, e la riga di
     * storico se ne va con loro (transaction_id è ON DELETE CASCADE), quindi non resta niente
     * di scoordinato.
     *
     * ⚠️ Le righe FIGLIE di una vendita invece no. La plusvalenza è la contropartita che tiene
     * a zero il conto titoli sulla posizione chiusa (carico + plusvalenza − accredito = 0):
     * eliminandone la transazione la CASCADE porta via anche la riga di storico, ma la vendita
     * resta in piedi — e il conto titoli resta scoperto di quell'importo, senza un solo segnale.
     * Si riconoscono da parent_pt_id, non dal tipo: vale per qualunque riga generata insieme a
     * un'altra, anche quelle che si aggiungessero in futuro.
     */
    /** Nome in italiano di una riga di storico titoli, per i messaggi d'errore. Il tipo 'gain'
     *  vale sia plusvalenza sia minusvalenza: le distingue il segno di price. */
    private static String ptRowLabel(Map<String, Object> pt) {
        String type = (String) pt.get("type");
        Object price = pt.get("price");
        double v = price instanceof Number n ? n.doubleValue() : 0;
        return switch (type == null ? "" : type) {
            case "gain"     -> v >= 0 ? "la plusvalenza" : "la minusvalenza";
            case "tax"      -> "l'imposta";
            case "expense"  -> "la commissione";
            case "coupon"   -> "la cedola";
            case "dividend" -> "il dividendo";
            default         -> "il movimento";
        };
    }

    public Map<String, Object> deleteTransaction(int id) throws SQLException {
        Map<String, Object> link = queryOne(
            "SELECT pt.type, pt.price, pt.parent_pt_id, COALESCE(p.ticker, p.name, '?') AS titolo " +
            "FROM portfolio_transactions pt LEFT JOIN portfolio p ON p.id=pt.portfolio_id " +
            "WHERE pt.transaction_id=? AND (pt.type IN ('buy','sell') OR pt.parent_pt_id IS NOT NULL) LIMIT 1", id);
        if (link != null && link.get("parent_pt_id") != null) {
            throw new SQLException("Questo movimento è la contropartita di una vendita di "
                    + link.get("titolo") + " (" + ptRowLabel(link) + "):"
                    + " eliminarlo lascerebbe la vendita senza la sua contropartita e il conto"
                    + " investimenti scoperto di quell'importo."
                    + " Annulla l'intera vendita dalla scheda del titolo.");
        }
        if (link != null) {
            boolean acquisto = "buy".equals(link.get("type"));
            throw new SQLException("Questa transazione è " + (acquisto ? "un acquisto" : "una vendita")
                    + " di " + link.get("titolo") + ": eliminarla lascerebbe la posizione in"
                    + " portafoglio con quantità e prezzo medio sbagliati."
                    + " Annulla l'operazione dalla scheda del titolo.");
        }

        Map<String, Object> tx = queryOne(
            "SELECT t.date, t.amount, t.type, t.description, a.name AS account_name " +
            "FROM transactions t LEFT JOIN accounts a ON a.id=t.account_id WHERE t.id=?", id);
        execute("DELETE FROM transactions WHERE id=?", id);
        touchSyncMeta();
        logger.log("TRANSAZIONE ELIMINATA",
            "id:" + id,
            "data:" + Giornale.s(tx != null ? tx.get("date") : null),
            "tipo:" + Giornale.s(tx != null ? tx.get("type") : null),
            "importo:" + Giornale.amt(tx != null ? tx.get("amount") : null),
            "conto:" + Giornale.s(tx != null ? tx.get("account_name") : null),
            "descrizione:" + Giornale.s(tx != null ? tx.get("description") : null));
        return Map.of("id", id, "deleted", true);
    }

    // ─── Tag ──────────────────────────────────────────────────────────────────

    /** Tutti i tag ordinati per nome. */
    public List<Map<String, Object>> getTags() throws SQLException {
        return queryList("SELECT * FROM tags ORDER BY name");
    }

    /** Crea un tag utente. */
    public Map<String, Object> addTag(JsonObject p) throws SQLException {
        long id = execute("INSERT INTO tags(name,color) VALUES(?,?)",
                str(p,"name"), str(p,"color") != null ? str(p,"color") : "#58a6ff");
        logger.log("TAG AGGIUNTO", "id:" + id, "nome:" + str(p,"name"));
        return queryOne("SELECT * FROM tags WHERE id=?", id);
    }

    /** Aggiorna nome/colore di un tag. */
    public Map<String, Object> updateTag(int id, JsonObject p) throws SQLException {
        execute("UPDATE tags SET name=?,color=? WHERE id=?", str(p,"name"), str(p,"color"), id);
        logger.log("TAG MODIFICATO", "id:" + id, "nome:" + str(p,"name"));
        return queryOne("SELECT * FROM tags WHERE id=?", id);
    }

    /** Elimina un tag utente; i tag di sistema non sono eliminabili. */
    public Map<String, Object> deleteTag(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT name, is_system FROM tags WHERE id=?", id);
        if (old != null && Integer.valueOf(1).equals(old.get("is_system")))
            throw new SQLException("Il tag '" + old.get("name") + "' è di sistema e non può essere eliminato.");
        execute("DELETE FROM tags WHERE id=?", id);
        logger.log("TAG ELIMINATO", "id:" + id, "nome:" + Giornale.s(old != null ? old.get("name") : null));
        return Map.of("id", id, "deleted", true);
    }

    // ─── Note ─────────────────────────────────────────────────────────────────

    /** Restituisce tutte le note con tag_ids aggregati. Ordine: pinned DESC, updated_at DESC. */
    public List<Map<String, Object>> getNotes() throws SQLException {
        List<Map<String, Object>> rows = queryList("""
            SELECT n.*, GROUP_CONCAT(nt.tag_id) AS tag_ids_csv
            FROM notes n
            LEFT JOIN note_tags nt ON nt.note_id = n.id
            GROUP BY n.id
            ORDER BY n.pinned DESC, n.sort_order, n.updated_at DESC
        """);
        for (Map<String, Object> r : rows) {
            String csv = (String) r.get("tag_ids_csv");
            List<Integer> ids = new ArrayList<>();
            if (csv != null && !csv.isBlank())
                for (String s : csv.split(",")) ids.add(Integer.parseInt(s.trim()));
            r.put("tag_ids", ids);
            r.remove("tag_ids_csv");
        }
        return rows;
    }

    /** Una singola nota con la lista dei suoi tag_ids. */
    public Map<String, Object> getNote(int id) throws SQLException {
        Map<String, Object> n = queryOne("SELECT * FROM notes WHERE id=?", id);
        if (n == null) return null;
        List<Map<String, Object>> tagRows = queryList("SELECT tag_id FROM note_tags WHERE note_id=?", id);
        List<Integer> ids = new ArrayList<>();
        for (Map<String, Object> t : tagRows) ids.add(((Number) t.get("tag_id")).intValue());
        n.put("tag_ids", ids);
        return n;
    }

    /**
     * Crea o aggiorna una nota (in base alla presenza di id) e ne sostituisce i tag.
     *
     * Tutto in un'unica transazione: la sostituzione dei tag è un DELETE seguito da N INSERT, e
     * senza transazione un errore fra i due (o una chiusura a metà) lasciava la nota **senza
     * alcun tag** — cancellati e mai riscritti. Silenzioso e irrecuperabile, perché il DELETE era
     * già committato.
     */
    public Map<String, Object> saveNote(JsonObject p) throws SQLException {
        return inTx(() -> {
            Integer id  = intVal(p, "id");
            String title   = str(p, "title")   != null ? str(p, "title")   : "";
            String content = str(p, "content") != null ? str(p, "content") : "";
            String color   = str(p, "color")   != null ? str(p, "color")   : "";
            int pinned     = intVal(p, "pinned") != null ? intVal(p, "pinned") : 0;
            String now = adesso();
            long newId;
            if (id != null) {
                execute("UPDATE notes SET title=?, content=?, color=?, pinned=?, updated_at=? WHERE id=?",
                        title, content, color, pinned, now, id);
                newId = id;
                logger.log("NOTA MODIFICATA", "id:" + id, "titolo:" + Giornale.s(title));
            } else {
                newId = execute("INSERT INTO notes(title,content,color,pinned,updated_at) VALUES(?,?,?,?,?)",
                        title, content, color, pinned, now);
                logger.log("NOTA AGGIUNTA", "id:" + newId, "titolo:" + Giornale.s(title));
            }
            // Tag (sostituisce tutti)
            if (p.has("tag_ids") && p.get("tag_ids").isJsonArray()) {
                execute("DELETE FROM note_tags WHERE note_id=?", newId);
                for (var el : p.get("tag_ids").getAsJsonArray())
                    execute("INSERT OR IGNORE INTO note_tags(note_id,tag_id) VALUES(?,?)", newId, el.getAsInt());
            }
            touchSyncMeta();
            return getNote((int) newId);
        });
    }

    /** Elimina una nota (tag collegati in cascata via FK). */
    public Map<String, Object> deleteNote(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT title FROM notes WHERE id=?", id);
        execute("DELETE FROM notes WHERE id=?", id);
        touchSyncMeta();
        logger.log("NOTA ELIMINATA", "id:" + id, "titolo:" + Giornale.s(old != null ? old.get("title") : null));
        return Map.of("id", id, "deleted", true);
    }

    /** Fissa/sfissa una nota in cima all'elenco. */
    public Map<String, Object> setNotePinned(int id, boolean pinned) throws SQLException {
        execute("UPDATE notes SET pinned=? WHERE id=?", pinned ? 1 : 0, id);
        touchSyncMeta();
        return getNote(id);
    }

    // ─── Range Preset ─────────────────────────────────────────────────────────

    /** Preset di intervalli date salvati dall'utente (per i filtri rapidi). */
    public List<Map<String, Object>> getRangePresets() throws SQLException {
        return queryList("SELECT * FROM range_presets ORDER BY sort_order, label COLLATE NOCASE");
    }

    /** Crea un preset di intervallo. */
    public Map<String, Object> addRangePreset(JsonObject p) throws SQLException {
        long id = execute("INSERT INTO range_presets(label,range_key,sort_order) VALUES(?,?,?)",
                str(p,"label"), str(p,"range_key"), intVal(p,"sort_order") != null ? intVal(p,"sort_order") : 0);
        logger.log("RANGE PRESET AGGIUNTO", "id:" + id, "chiave:" + str(p,"range_key"), "etichetta:" + str(p,"label"));
        return queryOne("SELECT * FROM range_presets WHERE id=?", id);
    }

    /** Aggiorna un preset di intervallo. */
    public Map<String, Object> updateRangePreset(int id, JsonObject p) throws SQLException {
        execute("UPDATE range_presets SET label=?,range_key=?,sort_order=? WHERE id=?",
                str(p,"label"), str(p,"range_key"), intVal(p,"sort_order") != null ? intVal(p,"sort_order") : 0, id);
        logger.log("RANGE PRESET MODIFICATO", "id:" + id, "chiave:" + str(p,"range_key"), "etichetta:" + str(p,"label"));
        return queryOne("SELECT * FROM range_presets WHERE id=?", id);
    }

    /** Elimina un preset di intervallo. */
    public Map<String, Object> deleteRangePreset(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT label FROM range_presets WHERE id=?", id);
        execute("DELETE FROM range_presets WHERE id=?", id);
        logger.log("RANGE PRESET ELIMINATO", "id:" + id, "etichetta:" + Giornale.s(old != null ? old.get("label") : null));
        return Map.of("id", id, "deleted", true);
    }

    // ─── Resoconti ────────────────────────────────────────────────────────────

    /** Resoconti salvati (filtri + raggruppamento + tipo grafico). */
    public List<Map<String, Object>> getReports() throws SQLException {
        return queryList("SELECT * FROM reports ORDER BY name COLLATE NOCASE");
    }

    /** Crea o aggiorna un resoconto salvato. */
    public Map<String, Object> saveReport(JsonObject p) throws SQLException {
        Integer id         = intVal(p, "id");
        String name        = str(p, "name");
        String filtersJson = p.has("filters_json") ? p.get("filters_json").getAsString() : "{}";
        String groupby     = str(p, "groupby")    != null ? str(p, "groupby")    : "none";
        String chartType   = str(p, "chart_type") != null ? str(p, "chart_type") : "none";
        long newId;
        if (id != null) {
            execute("UPDATE reports SET name=?, filters_json=?, groupby=?, chart_type=? WHERE id=?",
                    name, filtersJson, groupby, chartType, id);
            newId = id;
            logger.log("REPORT MODIFICATO", "id:" + id, "nome:" + name);
        } else {
            newId = execute(
                "INSERT INTO reports(name, filters_json, groupby, chart_type) VALUES(?,?,?,?)",
                name, filtersJson, groupby, chartType);
            logger.log("REPORT SALVATO", "id:" + newId, "nome:" + name);
        }
        return queryOne("SELECT * FROM reports WHERE id=?", newId);
    }

    /** Elimina un resoconto salvato. */
    public Map<String, Object> deleteReport(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT name FROM reports WHERE id=?", id);
        execute("DELETE FROM reports WHERE id=?", id);
        logger.log("REPORT ELIMINATO", "id:" + id, "nome:" + Giornale.s(old != null ? old.get("name") : null));
        return Map.of("id", id, "deleted", true);
    }

    /**
     * Sostituisce tutti i tag di una transazione con quelli passati in p.tag_ids, poi applica
     * l'eventuale flag p.oneoff (movimento straordinario).
     * <p>
     * La DELETE è volutamente totale: il modale rimanda indietro anche i tag di sistema che la
     * transazione già possiede (li mostra col lucchetto, deselezionabili), quindi una DELETE
     * parziale toglierebbe la possibilità di rimuoverli.
     */
    private void saveTags(long txId, JsonObject p) throws SQLException {
        execute("DELETE FROM transaction_tags WHERE transaction_id=?", txId);
        if (p.has("tag_ids") && p.get("tag_ids").isJsonArray()) {
            for (var el : p.get("tag_ids").getAsJsonArray()) {
                execute("INSERT OR IGNORE INTO transaction_tags(transaction_id,tag_id) VALUES(?,?)",
                        txId, el.getAsInt());
            }
        }
        // Flag straordinario dal modale. Applicato DOPO gli inserimenti così vince sempre sul
        // contenuto di tag_ids, ed è opzionale: le chiamate che non lo mandano (import da
        // telefono, undo di una delete, duplica) lasciano la marcatura decisa da tag_ids.
        if (p.has("oneoff") && !p.get("oneoff").isJsonNull())
            applyOneoffTag(txId, p.get("oneoff").getAsBoolean());
    }

    /** Aggiunge o toglie il tag di sistema "oneoff" a una transazione. */
    private void applyOneoffTag(long txId, boolean oneoff) throws SQLException {
        Integer tagId = getSystemTagIdByKey("oneoff");
        if (tagId == null) { ensureSystemTags(); tagId = getSystemTagIdByKey("oneoff"); }
        if (tagId == null) return;   // DB senza il tag di sistema: non è motivo per far fallire il salvataggio
        if (oneoff) execute("INSERT OR IGNORE INTO transaction_tags(transaction_id,tag_id) VALUES(?,?)", txId, tagId);
        else        execute("DELETE FROM transaction_tags WHERE transaction_id=? AND tag_id=?", txId, tagId);
    }

    /**
     * Sostituisce tutte le righe split di una transazione con quelle in p.splits.
     *
     * Valida che la somma delle voci coincida con l'importo della transazione. Il controllo
     * esisteva SOLO lato JS (transactions.js, nel modale), quindi ogni percorso che non passa da
     * lì — riga di `pending.jsonl` scritta da Android, chiamata via HTTP dalla LAN — poteva
     * scrivere split che non quadrano. Una volta dentro il DB la differenza è permanente e
     * silenziosa: i totali complessivi usano `transactions.amount`, i report per categoria
     * sommano le righe split, quindi le due viste divergono per sempre senza che nulla lo segnali.
     *
     * Tolleranza di mezzo centesimo (0,005): gli importi sono già arrotondati a 2 decimali da
     * r2(), quindi qualunque scarto reale è ≥ 0,01 mentre quel che resta è solo rumore binario
     * della somma in virgola mobile.
     */
    private void saveSplits(long txId, JsonObject p) throws SQLException {
        execute("DELETE FROM transaction_splits WHERE transaction_id=?", txId);
        if (p.has("splits") && p.get("splits").isJsonArray()) {
            var splits = p.get("splits").getAsJsonArray();
            if (splits.isEmpty()) return;

            double somma = 0;
            for (var el : splits) somma += r2(el.getAsJsonObject().get("amount").getAsDouble());
            somma = r2(somma);
            double totale = r2(dbl2(p, "amount"));
            if (Math.abs(somma - totale) >= 0.005) {
                throw new SQLException(String.format(
                        "Le voci della suddivisione (%.2f) non corrispondono all'importo della"
                        + " transazione (%.2f): differenza di %.2f.",
                        somma, totale, totale - somma));
            }

            for (var el : splits) {
                JsonObject s = el.getAsJsonObject();
                execute("INSERT INTO transaction_splits(transaction_id,category_id,amount,description) VALUES(?,?,?,?)",
                        txId,
                        s.has("category_id") && !s.get("category_id").isJsonNull() ? s.get("category_id").getAsInt() : null,
                        r2(s.get("amount").getAsDouble()),
                        s.has("description") && !s.get("description").isJsonNull() ? s.get("description").getAsString() : "");
            }
        }
    }

    /**
     * Valore "categoria:" per il log di una transazione. Se la transazione è suddivisa
     * (category_id null sul record principale) elenca categorie e importi degli split,
     * es. "[suddivisa] Regali/Donazioni 10,00; Prestiti e anticipi 39,99"; altrimenti il
     * nome della categoria singola.
     */
    private String logCategoria(long id, Map<String, Object> tx) throws SQLException {
        Object catName = tx != null ? tx.get("category_name") : null;
        if (catName != null) return Giornale.s(catName);
        List<Map<String, Object>> splits = getTransactionSplits((int) id);
        if (splits.isEmpty()) return Giornale.s(null);
        StringBuilder sb = new StringBuilder("[suddivisa] ");
        for (int i = 0; i < splits.size(); i++) {
            Map<String, Object> s = splits.get(i);
            if (i > 0) sb.append("; ");
            Object name = s.get("category_name");
            sb.append(name != null ? name : "-")
              .append(' ')
              .append(Giornale.amt(s.get("amount")));
        }
        return sb.toString();
    }

    /** Righe split di una transazione, con i dati della categoria di ciascuna. */
    public List<Map<String, Object>> getTransactionSplits(int txId) throws SQLException {
        return queryList("""
            SELECT ts.*, c.name AS category_name, c.icon AS category_icon, c.color AS category_color
            FROM transaction_splits ts
            LEFT JOIN categories c ON ts.category_id = c.id
            WHERE ts.transaction_id = ?
            ORDER BY ts.id
        """, txId);
    }

    /** Carica una singola transazione completa di categoria, conti e tag (usata dopo insert/update). */
    private Map<String, Object> getTransactionById(long id) throws SQLException {
        List<Map<String, Object>> r = parseTags(queryList("""
            SELECT t.*,
                c.name AS category_name, c.icon AS category_icon, c.color AS category_color,
                pc.name AS parent_category_name,
                a.name AS account_name, a.color AS account_color, ta.name AS to_account_name,
                GROUP_CONCAT(CASE WHEN tg.id IS NOT NULL
                    THEN tg.id || '\u00A7' || tg.name || '\u00A7' || tg.color END, '||') AS tags_concat
            FROM transactions t
            LEFT JOIN categories c  ON t.category_id   = c.id
            LEFT JOIN categories pc ON c.parent_id     = pc.id
            LEFT JOIN accounts   a  ON t.account_id    = a.id
            LEFT JOIN accounts   ta ON t.to_account_id = ta.id
            LEFT JOIN transaction_tags tt ON tt.transaction_id = t.id
            LEFT JOIN tags tg ON tg.id = tt.tag_id
            WHERE t.id=? GROUP BY t.id
        """, id));
        return r.isEmpty() ? null : r.get(0);
    }

    /** Espande la colonna aggregata tags_concat (id§nome§colore||...) in una lista di oggetti tag. */
    private List<Map<String, Object>> parseTags(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            String tc = (String) row.remove("tags_concat");
            List<Map<String, Object>> tags = new ArrayList<>();
            if (tc != null && !tc.isEmpty()) {
                for (String part : tc.split("\\|\\|")) {
                    String[] bits = part.split("\u00A7", 3);
                    if (bits.length == 3) {
                        Map<String, Object> tag = new LinkedHashMap<>();
                        tag.put("id", Long.parseLong(bits[0].trim()));
                        tag.put("name", bits[1]);
                        tag.put("color", bits[2]);
                        tags.add(tag);
                    }
                }
            }
            row.put("tags", tags);
        }
        return rows;
    }

    // ─── Budget ───────────────────────────────────────────────────────────────

    /** Imposta (upsert) il budget di una categoria per uno specifico mese/anno. */
    public Map<String, Object> setBudget(JsonObject p) throws SQLException {
        int catId = p.get("category_id").getAsInt();
        int month = p.get("month").getAsInt();
        int year  = p.get("year").getAsInt();
        execute("""
            INSERT INTO budgets(category_id,amount,month,year) VALUES(?,?,?,?)
            ON CONFLICT(category_id,month,year) DO UPDATE SET amount=excluded.amount
        """, catId, dbl2(p,"amount"), month, year);
        Map<String, Object> cat = queryOne("SELECT name FROM categories WHERE id=?", catId);
        logger.log("BUDGET IMPOSTATO",
            "categoria:" + Giornale.s(cat != null ? cat.get("name") : catId),
            "mese:" + month + "/" + year,
            "importo:" + Giornale.amt(dbl2(p,"amount")));
        return queryOne("SELECT * FROM budgets WHERE category_id=? AND month=? AND year=?", catId, month, year);
    }


    /** Restituisce budget e consuntivo per tutte le categorie in un anno. */
    public Map<String, Object> getBudgetYear(int year) throws SQLException {
        List<Map<String, Object>> budgets = queryList(
            "SELECT category_id, month, amount FROM budgets WHERE year=? ORDER BY category_id, month",
            year);
        List<Map<String, Object>> actuals = queryList("""
            WITH cat_amounts AS (
                SELECT t.category_id AS cat_id, t.type,
                       CAST(strftime('%m', t.date) AS INTEGER) AS month, t.amount
                FROM transactions t
                WHERE t.category_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('expense','income')
                UNION ALL
                SELECT ts.category_id AS cat_id, t.type,
                       CAST(strftime('%m', t.date) AS INTEGER) AS month, ts.amount
                FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('expense','income')
            )
            SELECT cat_id AS category_id, month, SUM(amount) AS total
            FROM cat_amounts
            GROUP BY cat_id, month
        """, yearStart(year), yearEnd(year), yearStart(year), yearEnd(year));
        List<Map<String, Object>> categories = queryList("""
            SELECT c.id, c.name, c.icon, c.color, c.type, c.parent_id, p.name AS parent_name
            FROM categories c
            LEFT JOIN categories p ON c.parent_id = p.id
            WHERE c.type != 'transfer'
              AND COALESCE(c.excluded_from_budget,0)=0
              AND COALESCE(p.excluded_from_budget,0)=0
            -- Entrate in cima, poi le uscite. Il parent "Entrate" è alfabeticamente in mezzo
            -- alle uscite e andava cercato ogni volta; dentro ciascun blocco l'ordine resta
            -- quello di prima (alfabetico per nome del parent). Il tipo si prende dal parent
            -- (COALESCE) così le figlie restano attaccate al proprio gruppo: è la stessa
            -- nozione che budget.js usa per decidere dove finisce una banda di sezione.
            ORDER BY CASE WHEN COALESCE(p.type, c.type) = 'income' THEN 0 ELSE 1 END,
                     COALESCE(p.name, c.name), c.parent_id NULLS FIRST, c.name
        """);
        List<Map<String, Object>> configs = queryList(
            "SELECT category_id, mode, master_amount FROM budget_config WHERE year=?", year);
        return Map.of("budgets", budgets, "actuals", actuals, "categories", categories, "configs", configs);
    }

    /** Genera il budget per tutte le categorie.
     *  Se fromHistory=true copia i consuntivi dall'anno precedente. */
    public void generateBudget(int year, boolean fromHistory) throws SQLException {
        if (!fromHistory) return;

        int prevYear = year - 1;
        List<Map<String, Object>> actuals = queryList("""
            WITH cat_amounts AS (
                SELECT t.category_id, t.date, t.amount FROM transactions t
                WHERE t.category_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('expense','income')
                UNION ALL
                SELECT ts.category_id, t.date, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('expense','income')
            )
            SELECT category_id, CAST(strftime('%m', date) AS INTEGER) AS month, SUM(amount) AS total
            FROM cat_amounts GROUP BY category_id, strftime('%m', date)
        """, yearStart(prevYear), yearEnd(prevYear), yearStart(prevYear), yearEnd(prevYear));

        Map<Object, Map<Integer, Double>> map = new HashMap<>();
        for (var a : actuals) {
            Object catId = a.get("category_id");
            int month = ((Number) a.get("month")).intValue();
            double total = ((Number) a.get("total")).doubleValue();
            map.computeIfAbsent(catId, k -> new HashMap<>()).put(month, total);
        }

        for (var cat : queryList("SELECT id FROM categories WHERE type != 'transfer'")) {
            Object catId = cat.get("id");
            Map<Integer, Double> months = map.getOrDefault(catId, Map.of());
            for (int m = 1; m <= 12; m++) {
                double amount = months.getOrDefault(m, 0.0);
                if (amount > 0) {
                    execute("""
                        INSERT INTO budgets(category_id,amount,month,year) VALUES(?,?,?,?)
                        ON CONFLICT(category_id,month,year) DO UPDATE SET amount=excluded.amount
                    """, catId, amount, m, year);
                }
            }
        }
        logger.log("BUDGET GENERATO", "anno:" + year, "da_storico:" + prevYear);
    }

    /** Copia il budget (budgets + budget_config) da sourceYear a year.
     *  In transazione: le due INSERT sono due facce della stessa copia — con solo la prima
     *  committata l'anno avrebbe i valori mensili ma non la configurazione mensile/annuale,
     *  cioè un budget che si comporta in modo diverso da quello copiato. */
    public void copyBudgetFromYear(int year, int sourceYear) throws SQLException {
        inTx(() -> {
            // Copia i valori mensili
            execute("""
                INSERT INTO budgets(category_id, amount, month, year)
                SELECT category_id, amount, month, ?
                FROM budgets WHERE year=?
                ON CONFLICT(category_id, month, year) DO UPDATE SET amount=excluded.amount
            """, year, sourceYear);
            // Copia la configurazione (mode, master_amount)
            execute("""
                INSERT INTO budget_config(category_id, year, mode, master_amount)
                SELECT category_id, ?, mode, master_amount
                FROM budget_config WHERE year=?
                ON CONFLICT(category_id, year) DO UPDATE SET mode=excluded.mode, master_amount=excluded.master_amount
            """, year, sourceYear);
            logger.log("BUDGET COPIATO", "anno:" + year, "da_anno:" + sourceYear);
            return null;
        });
    }

    /** Restituisce gli anni per cui esiste almeno una riga in budgets o budget_config. */
    public List<Integer> getBudgetYears() throws SQLException {
        List<Map<String, Object>> rows = queryList("""
            SELECT DISTINCT year FROM budgets
            UNION
            SELECT DISTINCT year FROM budget_config
            ORDER BY year DESC
        """);
        return rows.stream().map(r -> ((Number) r.get("year")).intValue()).toList();
    }

    /** Imposta la modalità (mensile/annuale) e l'importo master per una categoria in un anno. */
    public void setBudgetConfig(int categoryId, int year, String mode, double masterAmount) throws SQLException {
        execute("""
            INSERT INTO budget_config(category_id, year, mode, master_amount) VALUES(?,?,?,?)
            ON CONFLICT(category_id, year) DO UPDATE SET mode=excluded.mode, master_amount=excluded.master_amount
        """, categoryId, year, mode, r2(masterAmount));
        Map<String, Object> cat = queryOne("SELECT name FROM categories WHERE id=?", categoryId);
        logger.log("BUDGET CONFIG", "categoria:" + Giornale.s(cat != null ? cat.get("name") : categoryId),
                   "anno:" + year, "modalita:" + mode, "importo:" + Giornale.amt(masterAmount));
    }

    /** Imposta i 12 valori mensili per una categoria in un anno (0/null = rimuove).
     *  In transazione: erano 12 commit separati, quindi un errore a metà lasciava mezzo anno
     *  aggiornato e mezzo no — con il risultato che i totali del budget non tornavano e non
     *  c'era modo di sapere quali mesi fossero stati scritti. Ora è tutto o niente
     *  (e in più è un solo commit invece di 12 su OneDrive). */
    public void setBudgetBulk(int categoryId, int year, com.google.gson.JsonArray amounts) throws SQLException {
        inTx(() -> {
            for (int m = 1; m <= 12; m++) {
                var el = amounts.get(m - 1);
                if (el.isJsonNull() || el.getAsDouble() <= 0) {
                    execute("DELETE FROM budgets WHERE category_id=? AND year=? AND month=?",
                            categoryId, year, m);
                } else {
                    execute("""
                        INSERT INTO budgets(category_id,amount,month,year) VALUES(?,?,?,?)
                        ON CONFLICT(category_id,month,year) DO UPDATE SET amount=excluded.amount
                    """, categoryId, r2(el.getAsDouble()), m, year);
                }
            }
            Map<String, Object> cat = queryOne("SELECT name FROM categories WHERE id=?", categoryId);
            logger.log("BUDGET BULK", "categoria:" + Giornale.s(cat != null ? cat.get("name") : categoryId),
                       "anno:" + year);
            return null;
        });
    }

    /** Rimuove tutti i budget e configurazioni per un intero anno.
     *  In transazione: con solo la prima DELETE committata resterebbero le `budget_config`
     *  orfane, cioè un anno "eliminato" che però ricompare configurato. */
    public Map<String, Object> deleteBudgetYear(int year) throws SQLException {
        return inTx(() -> {
            execute("DELETE FROM budgets WHERE year=?", year);
            execute("DELETE FROM budget_config WHERE year=?", year);
            logger.log("BUDGET ANNO ELIMINATO", "anno:" + year);
            return Map.of("year", year, "deleted", true);
        });
    }

    /** Rimuove il budget per una singola cella (categoria + mese + anno). */
    public void deleteBudgetMonth(int categoryId, int month, int year) throws SQLException {
        execute("DELETE FROM budgets WHERE category_id=? AND month=? AND year=?",
                categoryId, month, year);
        Map<String, Object> cat = queryOne("SELECT name FROM categories WHERE id=?", categoryId);
        logger.log("BUDGET MESE ELIMINATO", "categoria:" + Giornale.s(cat != null ? cat.get("name") : categoryId),
                   "mese:" + month + "/" + year);
    }

    // ─── Saldo automatico carte di credito ────────────────────────────────────

    /** Totale speso su una carta in un mese: solo income/expense, i trasferimenti sono esclusi.
     *  Il pagamento della carta È un trasferimento, quindi escluderlo evita che il saldo del mese
     *  scorso entri nel conteggio del mese in cui viene addebitato. Stessa regola del modale
     *  "Chiudi mese" lato JS (_creditCardMonthTotal), qui replicata in SQL. */
    private double creditCardMonthTotal(int cardId, java.time.YearMonth ym) throws SQLException {
        Map<String, Object> r = queryOne("""
            SELECT COALESCE(SUM(amount),0) AS tot FROM transactions
            WHERE account_id=? AND type IN ('income','expense')
              AND strftime('%Y-%m', date)=?
        """, cardId, ym.toString());
        return r2(num(r == null ? null : r.get("tot")));
    }

    /**
     * Allinea le pianificate di "saldo carta" per ogni carta con auto_settle attivo.
     * Chiamata da {@link #getScheduled()}, cioè a ogni lettura delle pianificate: l'importo
     * si riallinea da sé appena si registra una spesa sulla carta, senza aspettare un riavvio.
     * Resta esposta anche come operazione del Bridge ("syncCardSettlements"), invocata all'avvio.
     * Non serve uno scheduler.
     *
     * <p>Progettata per essere chiamata spesso: esce subito se nessuna carta ha l'automatismo
     * attivo, e quando l'importo è già corretto non scrive nulla (nessun UPDATE, nessun
     * touchSyncMeta). Il costo a regime è una SELECT indicizzata per carta.
     *
     * <p>Per ogni carta e per ogni mese saldato mantiene una pianificata, marcata col tag di
     * sistema "cardsettle": trasferimento dal conto di pagamento alla carta, il giorno
     * payment_day del mese successivo a quello saldato. Fra il 1° e il giorno di addebito ne
     * convivono due (il mese scorso non ancora registrato + quello appena maturato); più carte
     * restano indipendenti anche se condividono lo stesso giorno di saldo.
     *
     * <p>L'importo è quello dell'<b>ultimo mese chiuso</b>, mai del mese in corso: finché il
     * mese non è finito il totale è parziale e scriverlo significherebbe mostrare una cifra
     * che non verrà addebitata. Essendo un trasferimento non entra in nessuna previsione
     * (getForecast somma solo income/expense), quindi riscriverlo ogni volta è innocuo.
     *
     * <p>Idempotente: la pianificata si ritrova da tag + carta + data di addebito, non dalla
     * descrizione (che l'utente può riscrivere). Se esiste la aggiorna, altrimenti la crea; se
     * è già stata registrata (is_active=0) la lascia stare. Se il totale del mese è 0
     * (carta non usata) la rimuove invece di lasciare un addebito da 0.
     *
     * @return numero di pianificate create/aggiornate/rimosse
     */
    public int syncCardSettlements() throws SQLException {
        // Prima la query più economica: chi non ha carte con l'automatismo attivo (il caso di
        // gran lunga più comune) esce subito. Girando a ogni lettura delle pianificate, questa
        // uscita anticipata è ciò che rende il meccanismo gratuito per tutti gli altri.
        var cards = queryList("""
            SELECT id, name, payment_day, payment_account_id FROM accounts
            WHERE type='credit' AND auto_settle=1 AND is_closed=0
              AND payment_day IS NOT NULL AND payment_account_id IS NOT NULL
        """);
        if (cards.isEmpty()) return 0;

        Integer tagId = getSystemTagIdByKey("cardsettle");
        if (tagId == null) return 0;   // tag assente: DB inatteso, meglio non inventare pianificate

        // Categoria di sistema "Trasferimento" (type='transfer'), la stessa che usano i bonifici
        // creati da buyPortfolio/sellPortfolio: senza, la colonna Categoria in Pianificate resta
        // vuota. Se manca si lascia null, come fanno gli altri chiamanti.
        var transferCat = queryOne("SELECT id FROM categories WHERE type='transfer' LIMIT 1");
        Integer transferCatId = transferCat != null ? ((Number) transferCat.get("id")).intValue() : null;

        // Ultimo mese chiuso: se oggi è il 1° agosto, è luglio. L'addebito cade il mese dopo.
        java.time.YearMonth settled = java.time.YearMonth.from(LocalDate.now()).minusMonths(1);
        int changed = 0;

        for (var card : cards) {
            int cardId = ((Number) card.get("id")).intValue();
            int srcId  = ((Number) card.get("payment_account_id")).intValue();
            int payDay = ((Number) card.get("payment_day")).intValue();
            String cardName = (String) card.get("name");

            // Data addebito: payment_day del mese successivo a quello saldato, troncato all'ultimo
            // giorno se il mese è più corto (payment_day=31 a febbraio → 28/29).
            java.time.YearMonth payMonth = settled.plusMonths(1);
            LocalDate payDate = payMonth.atDay(Math.min(payDay, payMonth.lengthOfMonth()));
            String desc = "Saldo carta " + cardName + " — " + settled;

            // La pianificata di QUESTA carta per QUESTO mese. L'identità include il mese saldato
            // (via start_date): fra il 1° e il giorno di addebito convivono due saldi — quello del
            // mese scorso non ancora registrato e quello appena maturato. Cercare solo per carta
            // farebbe riscrivere il saldo pendente con quello nuovo, e il mese vecchio non
            // verrebbe mai pagato.
            Map<String, Object> existing = queryOne("""
                SELECT s.id, s.is_active, s.amount, s.account_id, s.category_id
                FROM scheduled_transactions s
                JOIN scheduled_transaction_tags st ON st.scheduled_id = s.id
                WHERE st.tag_id=? AND s.to_account_id=? AND s.start_date=? LIMIT 1
            """, tagId, cardId, payDate.toString());

            // Saldo già registrato: registerScheduled porta le "once" a is_active=0. Va lasciato
            // stare — riscriverlo (o riattivarlo) farebbe ricomparire un pagamento già fatto.
            if (existing != null && !Integer.valueOf(1).equals(existing.get("is_active"))) continue;

            double total = creditCardMonthTotal(cardId, settled);

            // Carta non usata nel mese: niente da saldare. Se era rimasta la pianificata di questo
            // stesso mese (spese poi cancellate) va tolta, altrimenti resta un addebito fantasma.
            // Il filtro su start_date garantisce che non si cancelli il saldo di un ALTRO mese.
            if (total <= 0) {
                if (existing != null) {
                    int oldId = ((Number) existing.get("id")).intValue();
                    execute("DELETE FROM scheduled_transactions WHERE id=?", oldId);
                    logger.log("SALDO CARTA RIMOSSO", "carta:" + Giornale.s(cardName),
                               "mese:" + settled, "motivo:nessuna spesa");
                    changed++;
                }
                continue;
            }

            if (existing != null) {
                // Già allineata: nessuna scrittura. Essendo chiamata a ogni lettura delle
                // pianificate (vedi getScheduled) il caso normale è questo, e deve costare
                // solo la SELECT del totale — niente UPDATE, niente touchSyncMeta.
                // La categoria entra nel confronto per recuperare le pianificate create prima
                // che venisse impostata (category_id NULL): senza, l'importo già corretto le
                // farebbe saltare per sempre e resterebbero senza categoria.
                Object curCat = existing.get("category_id");
                boolean catOk = transferCatId == null
                        ? curCat == null
                        : curCat != null && ((Number) curCat).intValue() == transferCatId;
                if (r2(num(existing.get("amount"))) == total
                        && srcId == ((Number) existing.get("account_id")).intValue()
                        && catOk) {
                    continue;
                }
                // start_date NON si tocca: è la chiave d'identità del saldo (vedi la query sopra).
                // Aggiornare la data qui significherebbe spostare il saldo su un altro mese.
                int schedId = ((Number) existing.get("id")).intValue();
                execute("""
                    UPDATE scheduled_transactions
                       SET amount=?, description=?, account_id=?, category_id=?
                     WHERE id=?
                """, total, desc, srcId, transferCatId, schedId);
                logger.log("SALDO CARTA AGGIORNATO", "carta:" + Giornale.s(cardName),
                           "mese:" + settled, "importo:" + Giornale.amt(total),
                           "data:" + payDate);
            } else {
                long schedId = execute("""
                    INSERT INTO scheduled_transactions
                        (type,amount,description,account_id,to_account_id,category_id,
                         frequency,start_date,is_active,reconciled)
                    VALUES('transfer',?,?,?,?,?,'once',?,1,0)
                """, total, desc, srcId, cardId, transferCatId, payDate.toString());
                execute("INSERT OR IGNORE INTO scheduled_transaction_tags(scheduled_id,tag_id) VALUES(?,?)",
                        schedId, tagId);
                logger.log("SALDO CARTA CREATO", "carta:" + Giornale.s(cardName),
                           "mese:" + settled, "importo:" + Giornale.amt(total),
                           "data:" + payDate);
            }
            changed++;
        }
        if (changed > 0) touchSyncMeta();
        return changed;
    }

    // ─── Transazioni Pianificate ──────────────────────────────────────────────

    /** Tutte le transazioni pianificate con categoria, conti e tag.
     *  Prima di leggere riallinea i saldi carta: così l'importo è aggiornato appena si registra
     *  una spesa sulla carta, senza aspettare il riavvio. Nel caso normale (importo già giusto)
     *  syncCardSettlements non scrive nulla, quindi il costo è una SELECT indicizzata per carta.
     *  Il fallimento non deve impedire di leggere le pianificate: loggato e ignorato. */
    public List<Map<String, Object>> getScheduled() throws SQLException {
        try { syncCardSettlements(); }
        catch (SQLException e) { System.err.println("Database.getScheduled: syncCardSettlements: " + e.getMessage()); }
        return parseTags(queryList("""
            SELECT s.*, c.name AS category_name, c.icon AS category_icon,
                   p.name AS parent_category_name,
                   a.name AS account_name, a.icon AS account_icon,
                   ta.name AS to_account_name,
                   GROUP_CONCAT(t.id || '\u00A7' || t.name || '\u00A7' || t.color, '||') AS tags_concat
            FROM scheduled_transactions s
            LEFT JOIN categories c ON s.category_id = c.id
            LEFT JOIN categories p ON c.parent_id = p.id
            LEFT JOIN accounts   a ON s.account_id  = a.id
            LEFT JOIN accounts  ta ON s.to_account_id = ta.id
            LEFT JOIN scheduled_transaction_tags stt ON stt.scheduled_id = s.id
            LEFT JOIN tags t ON t.id = stt.tag_id
            GROUP BY s.id
            ORDER BY s.start_date, s.id
        """));
    }

    /** Sostituisce i tag di una pianificata con quelli in p.tag_ids. */
    private void saveSchedTags(long schedId, JsonObject p) throws SQLException {
        execute("DELETE FROM scheduled_transaction_tags WHERE scheduled_id=?", schedId);
        if (p.has("tag_ids") && p.get("tag_ids").isJsonArray()) {
            for (var el : p.get("tag_ids").getAsJsonArray()) {
                execute("INSERT OR IGNORE INTO scheduled_transaction_tags(scheduled_id,tag_id) VALUES(?,?)",
                        schedId, el.getAsInt());
            }
        }
    }

    /** Crea una transazione pianificata (ricorrente) con i suoi tag.
     *  In transazione: senza, un errore su saveSchedTags lasciava la pianificata creata ma
     *  senza tag, e i tag sulle pianificate servono a ritrovarle e a filtrarle. */
    public Map<String, Object> addScheduled(JsonObject p) throws SQLException {
        return inTx(() -> addScheduledNoTx(p));
    }

    private Map<String, Object> addScheduledNoTx(JsonObject p) throws SQLException {
        long id = execute("""
            INSERT INTO scheduled_transactions
                (description,amount,type,category_id,account_id,to_account_id,
                 frequency,start_date,end_date,is_active,color,reconciled,portfolio_id,original_start_date)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, str(p,"description"), dbl2(p,"amount"), str(p,"type"),
                intVal(p,"category_id"), p.get("account_id").getAsInt(),
                intVal(p,"to_account_id"), str(p,"frequency"),
                str(p,"start_date"), str(p,"end_date"),
                p.has("is_active") ? p.get("is_active").getAsInt() : 1,
                str(p,"color"),
                p.has("reconciled") && !p.get("reconciled").isJsonNull() ? p.get("reconciled").getAsInt() : 1,
                intVal(p,"portfolio_id"),
                str(p,"start_date"));
        saveSchedTags(id, p);
        logger.log("PIANIFICATA AGGIUNTA", "id:" + id, "descrizione:" + str(p,"description"),
                   "tipo:" + str(p,"type"), "importo:" + Giornale.amt(dbl2(p,"amount")),
                   "frequenza:" + str(p,"frequency"), "inizio:" + str(p,"start_date"));
        return queryOne("SELECT * FROM scheduled_transactions WHERE id=?", id);
    }

    /** Aggiorna una pianificata e i suoi tag (non tocca original_start_date).
     *  In transazione: saveSchedTags cancella e riscrive i tag, quindi un errore fra i due
     *  passaggi lasciava la pianificata senza tag (stesso difetto di saveNote). */
    public Map<String, Object> updateScheduled(int id, JsonObject p) throws SQLException {
        return inTx(() -> updateScheduledNoTx(id, p));
    }

    private Map<String, Object> updateScheduledNoTx(int id, JsonObject p) throws SQLException {
        execute("""
            UPDATE scheduled_transactions SET
                description=?,amount=?,type=?,category_id=?,account_id=?,to_account_id=?,
                frequency=?,start_date=?,end_date=?,is_active=?,color=?,reconciled=?
            WHERE id=?
        """, str(p,"description"), dbl2(p,"amount"), str(p,"type"),
                intVal(p,"category_id"), p.get("account_id").getAsInt(),
                intVal(p,"to_account_id"), str(p,"frequency"),
                str(p,"start_date"), str(p,"end_date"),
                p.has("is_active") ? p.get("is_active").getAsInt() : 1,
                str(p,"color"),
                p.has("reconciled") && !p.get("reconciled").isJsonNull() ? p.get("reconciled").getAsInt() : 1,
                id);
        saveSchedTags(id, p);
        logger.log("PIANIFICATA MODIFICATA", "id:" + id, "descrizione:" + str(p,"description"),
                   "tipo:" + str(p,"type"), "importo:" + Giornale.amt(dbl2(p,"amount")),
                   "frequenza:" + str(p,"frequency"), "attiva:" + p.get("is_active"));
        return queryOne("SELECT * FROM scheduled_transactions WHERE id=?", id);
    }

    /** Elimina una transazione pianificata. */
    public Map<String, Object> deleteScheduled(int id) throws SQLException {
        Map<String, Object> old = queryOne("SELECT description, amount, type FROM scheduled_transactions WHERE id=?", id);
        execute("DELETE FROM scheduled_transactions WHERE id=?", id);
        logger.log("PIANIFICATA ELIMINATA", "id:" + id,
                   "descrizione:" + Giornale.s(old != null ? old.get("description") : null),
                   "importo:" + Giornale.amt(old != null ? old.get("amount") : null));
        return Map.of("id", id, "deleted", true);
    }

    /** Parse difensivo di una data ISO (yyyy-MM-dd): ritorna null se assente o malformata,
     *  loggando la riga incriminata. Evita che una singola riga con data corrotta (import
     *  Android, edit manuale del DB, sync parziale OneDrive) faccia esplodere con
     *  DateTimeParseException l'intera lista/proiezione. Il chiamante decide come reagire al null.
     *  `ctx` identifica la riga nel log: è l'id della pianificata nella maggior parte dei casi,
     *  ma il metodo è usato anche per le scadenze obbligazionarie (getForecastPortfolioEvents),
     *  quindi il messaggio resta volutamente generico. */
    private LocalDate tryParseDate(Object value, Object ctx) {
        if (value == null) return null;
        try {
            return LocalDate.parse(value.toString());
        } catch (Exception e) {
            System.err.println("Database: data non valida (rif=" + ctx
                    + ", valore='" + value + "'): riga saltata — " + e.getMessage());
            return null;
        }
    }

    /** Ultimo giorno del mese che si ottiene sommando `months` mesi a `start`.
     *  Usato dalla frequenza "monthly_last" (es. "l'ultimo giorno di ogni mese"). */
    private static LocalDate lastDayOfMonthAfter(LocalDate start, long months) {
        LocalDate m = start.plusMonths(months);
        return m.withDayOfMonth(m.lengthOfMonth());
    }

    /** Prima occorrenza di una pianificata a partire da `from` (compreso), data la frequenza.
     *  Per "once" ritorna null se la data singola è già passata rispetto a `from`.
     *
     *  Ogni occorrenza è calcolata SEMPRE da `start` (l'àncora), mai dall'occorrenza precedente:
     *  LocalDate.plusMonths() clampa all'ultimo giorno del mese di arrivo (31 gen +1 mese = 28 feb)
     *  e il clamping NON è reversibile — 28 feb +1 mese = 28 mar, non 31 mar. Derivare a catena
     *  farebbe quindi "contagiare" da febbraio tutti i mesi successivi:
     *    a catena:    31 gen → 28 feb → 28 mar → 28 apr → 28 mag   (sbagliato)
     *    dall'àncora: 31 gen → 28 feb → 31 mar → 30 apr → 31 mag   (corretto)
     *  Vale per tutte le frequenze basate sui mesi; weekly/biweekly/daily sono aritmetica su
     *  giorni e non clampano mai. Vedi anche {@link #nextOccurrence}. */
    private LocalDate firstOccurrenceFrom(LocalDate start, String freq, LocalDate from) {
        LocalDate cur = start;
        if (!cur.isBefore(from)) return cur;
        switch (freq) {
            case "monthly" -> {
                long months = java.time.temporal.ChronoUnit.MONTHS.between(start, from);
                cur = start.plusMonths(months);
                if (cur.isBefore(from)) cur = start.plusMonths(months + 1);
            }
            case "monthly_last" -> {
                long months = java.time.temporal.ChronoUnit.MONTHS.between(start, from);
                cur = lastDayOfMonthAfter(start, months);
                if (cur.isBefore(from)) cur = lastDayOfMonthAfter(start, months + 1);
            }
            case "yearly" -> {
                long years = java.time.temporal.ChronoUnit.YEARS.between(start, from);
                cur = start.plusYears(years);
                if (cur.isBefore(from)) cur = start.plusYears(years + 1);
            }
            case "bimonthly" -> {
                long months = java.time.temporal.ChronoUnit.MONTHS.between(start, from);
                long b = months / 2;
                cur = start.plusMonths(b * 2);
                if (cur.isBefore(from)) cur = start.plusMonths((b + 1) * 2);
            }
            case "quarterly" -> {
                long months = java.time.temporal.ChronoUnit.MONTHS.between(start, from);
                long q = months / 3;
                cur = start.plusMonths(q * 3);
                if (cur.isBefore(from)) cur = start.plusMonths((q + 1) * 3);
            }
            case "semiannual" -> {
                long months = java.time.temporal.ChronoUnit.MONTHS.between(start, from);
                long s = months / 6;
                cur = start.plusMonths(s * 6);
                if (cur.isBefore(from)) cur = start.plusMonths((s + 1) * 6);
            }
            case "weekly" -> {
                long days = java.time.temporal.ChronoUnit.DAYS.between(start, from);
                long w = days / 7;
                cur = start.plusWeeks(w);
                if (cur.isBefore(from)) cur = cur.plusWeeks(1);
            }
            case "biweekly" -> {
                long days = java.time.temporal.ChronoUnit.DAYS.between(start, from);
                long bw = days / 14;
                cur = start.plusWeeks(bw * 2);
                if (cur.isBefore(from)) cur = cur.plusWeeks(2);
            }
            case "daily" -> cur = from;
            case "once" -> { return start.isBefore(from) ? null : start; }
        }
        return cur;
    }

    /**
     * Occorrenza successiva a `cur`, calcolata SEMPRE dall'àncora `anchor` (la start_date
     * originale della pianificata) e mai da `cur`. È l'unico modo corretto di far avanzare i
     * cicli di espansione delle occorrenze: derivare a catena con un semplice plusMonths(1)
     * resterebbe bloccato sul giorno clampato dopo ogni mese corto
     * (31 gen → 28 feb → 28 mar → 28 apr …, invece di 31 gen → 28 feb → 31 mar → 30 apr …).
     *
     * Ritorna null quando non c'è una data successiva utile ("once", frequenza sconosciuta,
     * o comunque un risultato non strettamente maggiore di `cur`): i cicli chiamanti trattano
     * il null come "basta", quindi la guardia evita anche il rischio di loop infinito.
     */
    private LocalDate nextOccurrence(LocalDate anchor, String freq, LocalDate cur) {
        LocalDate next = firstOccurrenceFrom(anchor, freq, cur.plusDays(1));
        return (next != null && next.isAfter(cur)) ? next : null;
    }

    /** Pianificate attive con almeno un'occorrenza negli ultimi 30 giorni (scadute/da registrare). */
    public List<Map<String, Object>> getOverdue() throws SQLException {
        var scheds = getScheduled().stream()
            .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
            .toList();
        LocalDate today    = LocalDate.now();
        LocalDate lookback = today.minusDays(30);
        LocalDate yesterday = today.minusDays(1);
        List<Map<String, Object>> overdue = new ArrayList<>();
        for (var s : scheds) {
            LocalDate start = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            String freq = (String) s.get("frequency");
            String edStr = (String) s.get("end_date");
            LocalDate endDate = edStr != null ? tryParseDate(edStr, s.get("id")) : yesterday;
            if (endDate == null) endDate = yesterday;  // end_date corrotto: usa il default
            if (endDate.isAfter(yesterday)) endDate = yesterday;
            LocalDate from = start.isBefore(lookback) ? firstOccurrenceFrom(start, freq, lookback) : start;
            if (from == null || from.isAfter(endDate)) continue;
            Map<String, Object> occ = new HashMap<>(s);
            occ.put("date", from.toString());
            overdue.add(occ);
        }
        overdue.sort(Comparator.comparing(o -> (String) o.get("date")));
        return overdue;
    }

    /** Pianificate attive con start_date = oggi. Dopo {@link #advanceScheduled} start_date è
     *  la prossima occorrenza, quindi per le pianificate registrate puntualmente coincide con
     *  "prossima occorrenza oggi"; quelle mai registrate restano indietro e sono coperte da
     *  {@link #getOverdue}. */
    public List<Map<String, Object>> getDueToday() throws SQLException {
        String today = LocalDate.now().toString();
        return getScheduled().stream()
                .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
                .filter(s -> today.equals(s.get("start_date")))
                .collect(java.util.stream.Collectors.toList());
    }

    /** Transazioni che hanno il tag di sistema con la system_key data (es. "phone"). */
    public List<Map<String, Object>> getTransactionsWithTag(String systemKey) throws SQLException {
        return queryList("""
            SELECT t.id, t.date, t.description, t.amount, t.type
            FROM transactions t
            JOIN transaction_tags tt ON tt.transaction_id = t.id
            JOIN tags tg ON tg.id = tt.tag_id
            WHERE tg.system_key = ?
            ORDER BY t.date DESC
        """, systemKey);
    }

    // ─── Svecchiamento (raggruppamento transazioni vecchie) ────────────────────

    /**
     * Anteprima dello svecchiamento: ritorna la lista piatta delle transazioni
     * "semplici" candidate al raggruppamento nel range [from,to] per le categorie date.
     * Sono escluse (e quindi NON ritornate): trasferimenti (to_account_id non nullo),
     * transazioni con split, con allegato, legate al portfolio, e quelle già RAGGRUPPATE.
     * Ogni riga include id, data, categoria, conto, tipo, importo, descrizione, tag (CSV)
     * e una chiave di gruppo (mese|categoria|conto|tipo) per stimare le aggregate risultanti.
     * Ritorna anche il conteggio delle transazioni escluse, per trasparenza in UI.
     */
    public Map<String, Object> archivePreview(String from, String to, List<Integer> categoryIds) throws SQLException {
        if (categoryIds == null || categoryIds.isEmpty())
            return Map.of("rows", List.of(), "excluded", 0);

        String inClause = categoryIds.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        Integer archivedTagId = getSystemTagIdByKey("archived");
        int archId = archivedTagId != null ? archivedTagId : -1;

        // Predicato "transazione semplice e non già raggruppata": riusato sia per le candidate
        // sia (negato) per contare quelle escluse. Concatenazione esplicita con spazi (i text block
        // strippano lo spazio finale prima di """, rompendo l'SQL).
        String simple =
            "t.to_account_id IS NULL "
            + "AND (t.attachment_path IS NULL OR t.attachment_path = '') "
            + "AND NOT EXISTS (SELECT 1 FROM transaction_splits s WHERE s.transaction_id = t.id) "
            + "AND NOT EXISTS (SELECT 1 FROM portfolio_transactions pt WHERE pt.transaction_id = t.id) "
            + "AND NOT EXISTS (SELECT 1 FROM transaction_tags ta WHERE ta.transaction_id = t.id AND ta.tag_id = " + archId + ") ";

        List<Map<String, Object>> rows = queryList(
            "SELECT t.id, t.date, t.amount, t.type, t.category_id, "
            + "c.name AS category_name, t.account_id, a.name AS account_name, t.description, "
            + "(SELECT GROUP_CONCAT(tg.name, ', ') FROM transaction_tags tt JOIN tags tg ON tg.id = tt.tag_id "
            + " WHERE tt.transaction_id = t.id AND tg.is_system = 0) AS tags, "
            + "substr(t.date,1,7) AS month "
            + "FROM transactions t "
            + "LEFT JOIN categories c ON c.id = t.category_id "
            + "LEFT JOIN accounts a ON a.id = t.account_id "
            + "WHERE t.date >= ? AND t.date <= ? "
            + "AND t.category_id IN (" + inClause + ") "
            + "AND " + simple
            + "ORDER BY substr(t.date,1,7), c.name, a.name, t.type, t.date",
            from, to);

        // Chiave di gruppo per stimare quante transazioni aggregate verranno create
        for (Map<String, Object> r : rows) {
            r.put("group", r.get("month") + "|" + r.get("category_id") + "|" + r.get("account_id") + "|" + r.get("type"));
        }

        // Conteggio escluse: transazioni nel range/categorie che NON sono semplici o già raggruppate
        Map<String, Object> exc = queryOne(
            "SELECT COUNT(*) AS c FROM transactions t "
            + "WHERE t.date >= ? AND t.date <= ? "
            + "AND t.category_id IN (" + inClause + ") "
            + "AND NOT (" + simple + ")",
            from, to);
        int excluded = exc != null ? ((Number) exc.get("c")).intValue() : 0;

        return Map.of("rows", rows, "excluded", excluded);
    }

    /** Formatta un importo in stile italiano (1.234,50) per i commenti aggregati. */
    private static String fmtEur(double v) {
        return String.format(java.util.Locale.ITALY, "%,.2f", v);
    }

    /**
     * Esegue il raggruppamento sugli ID transazione passati (quelli confermati in anteprima).
     * Raggruppa per mese + categoria + conto + tipo: per ogni gruppo crea UNA transazione-somma
     * con un commento strutturato che preserva descrizione, importo e tag di ogni voce originale,
     * applica il tag di sistema RAGGRUPPATE alla nuova transazione ed elimina le originali.
     * Tutto in un'unica transazione SQLite. Ritorna n° aggregate create e n° originali eliminate.
     */
    public Map<String, Object> archiveTransactions(List<Integer> ids) throws SQLException {
        if (ids == null || ids.isEmpty())
            return Map.of("created", 0, "deleted", 0);

        String inClause = ids.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));

        // Rilegge gli ID dal DB (non ci si fida dei valori passati dal client) applicando
        // di nuovo il filtro "semplice": difende da split/allegati/portfolio/già-raggruppate
        // eventualmente cambiate tra anteprima ed esecuzione.
        Integer archivedTagId = getSystemTagIdByKey("archived");
        if (archivedTagId == null) { ensureSystemTags(); archivedTagId = getSystemTagIdByKey("archived"); }
        final int tagId = archivedTagId;

        List<Map<String, Object>> rows = queryList(
            "SELECT t.id, t.date, t.amount, t.type, t.category_id, t.account_id, t.description, "
            + "substr(t.date,1,7) AS month, "
            + "(SELECT GROUP_CONCAT(tg.name, ', ') FROM transaction_tags tt JOIN tags tg ON tg.id = tt.tag_id "
            + " WHERE tt.transaction_id = t.id AND tg.is_system = 0) AS tags "
            + "FROM transactions t "
            + "WHERE t.id IN (" + inClause + ") "
            + "AND t.to_account_id IS NULL "
            + "AND (t.attachment_path IS NULL OR t.attachment_path = '') "
            + "AND NOT EXISTS (SELECT 1 FROM transaction_splits s WHERE s.transaction_id = t.id) "
            + "AND NOT EXISTS (SELECT 1 FROM portfolio_transactions pt WHERE pt.transaction_id = t.id) "
            + "AND NOT EXISTS (SELECT 1 FROM transaction_tags ta WHERE ta.transaction_id = t.id AND ta.tag_id = ?) "
            + "ORDER BY substr(t.date,1,7), t.category_id, t.account_id, t.type, t.date",
            tagId);

        if (rows.isEmpty()) return Map.of("created", 0, "deleted", 0);

        // Raggruppa per mese|categoria|conto|tipo mantenendo l'ordine di inserimento
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String key = r.get("month") + "|" + r.get("category_id") + "|" + r.get("account_id") + "|" + r.get("type");
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }

        return inTx(() -> {
            int created = 0, deleted = 0;
            for (var entry : groups.entrySet()) {
                List<Map<String, Object>> g = entry.getValue();
                if (g.size() < 2) continue; // un solo elemento: nessun vantaggio a raggruppare, lo lascio intatto

                Map<String, Object> first = g.get(0);
                String month       = (String) first.get("month");        // "yyyy-MM"
                String newDate      = month + "-01";                      // primo giorno del mese
                String type        = (String) first.get("type");
                Object categoryId  = first.get("category_id");
                Object accountId   = first.get("account_id");

                // Le voci con descrizione vengono elencate singolarmente (per non perdere
                // l'informazione); quelle senza commento sono accorpate in un'unica riga
                // riassuntiva con conteggio e somma, per non gonfiare il commento.
                double sum = 0;
                int blankCount = 0;
                double blankSum = 0;
                StringBuilder sb = new StringBuilder();
                for (Map<String, Object> r : g) {
                    double amt = ((Number) r.get("amount")).doubleValue();
                    sum += amt;
                    String desc = (String) r.get("description");
                    String tags = (String) r.get("tags");
                    if (desc == null || desc.isBlank()) {
                        blankCount++;
                        blankSum += amt;
                        continue;
                    }
                    sb.append("\n• ").append(desc.strip());
                    if (tags != null && !tags.isBlank()) sb.append(" [").append(tags).append("]");
                    sb.append(" — ").append(fmtEur(amt));
                }
                if (blankCount > 0) {
                    sb.append("\n• ").append(blankCount)
                      .append(blankCount == 1 ? " voce senza commento — " : " voci senza commento — ")
                      .append(fmtEur(r2(blankSum)));
                }
                sum = r2(sum);
                String header = "[RAGGRUPPATE " + g.size() + " voci · " + month + "]";
                String description = header + sb;

                long newId = execute(
                    "INSERT INTO transactions(date, amount, type, category_id, account_id, to_account_id, description, reconciled) "
                    + "VALUES(?,?,?,?,?,NULL,?,1)",
                    newDate, sum, type, categoryId, accountId, description);
                execute("INSERT OR IGNORE INTO transaction_tags(transaction_id, tag_id) VALUES(?,?)", newId, tagId);
                created++;

                for (Map<String, Object> r : g) {
                    execute("DELETE FROM transactions WHERE id = ?", r.get("id"));
                    deleted++;
                }
            }
            touchSyncMeta();
            logger.log("SVECCHIAMENTO", "aggregate:" + created + " eliminate:" + deleted);
            return Map.of("created", created, "deleted", deleted);
        });
    }

    /**
     * Avanza start_date alla prossima occorrenza dopo registeredDate.
     * Chiamato dopo aver registrato un'occorrenza pianificata: in questo modo
     * le occorrenze passate non vengono più generate e non risultano scadute.
     * Se la frequenza è "once", marca la transazione come inattiva.
     *
     * La prossima data è calcolata dall'ÀNCORA (original_start_date) e non dalla data appena
     * registrata: quest'ultima può essere il risultato di un clamping (31 gen → 28 feb) e
     * derivarne il passo successivo cristallizzerebbe il giorno sbagliato nel DB per sempre —
     * un affitto del 31 diventerebbe "il 28 di ogni mese" dopo il primo febbraio.
     * Fallback su start_date per le righe create prima che original_start_date esistesse:
     * lì l'àncora originale non è recuperabile, ma almeno il drift non peggiora.
     */
    public void advanceScheduled(int scheduledId, String registeredDate, Integer transactionId) throws SQLException {
        AdvancePlan plan = planAdvance(scheduledId, registeredDate);
        if (plan == null) return;
        inTx(() -> {
            applyAdvance(plan, transactionId, registeredDate);
            return null;
        });
    }

    /** Cosa fare per avanzare una pianificata: la riga letta + la prossima occorrenza calcolata.
     *  Separato dalla scrittura per poter riusare l'applicazione dentro una transazione altrui
     *  (inTx non è rientrante) — vedi {@link #addTransactionAndAdvanceScheduled}. */
    private record AdvancePlan(int scheduledId, Map<String, Object> row, String freq, LocalDate next) {}

    /** Parte in sola lettura di {@link #advanceScheduled}: legge la pianificata e calcola la
     *  prossima occorrenza. Ritorna null se la pianificata non esiste. */
    private AdvancePlan planAdvance(int scheduledId, String registeredDate) throws SQLException {
        Map<String, Object> s = queryOne(
                "SELECT frequency, start_date, original_start_date, description, portfolio_id "
                + "FROM scheduled_transactions WHERE id=?", scheduledId);
        if (s == null) return null;
        String freq = (String) s.get("frequency");
        LocalDate registered = LocalDate.parse(registeredDate);
        LocalDate anchor = tryParseDate(s.get("original_start_date"), scheduledId);
        if (anchor == null) anchor = tryParseDate(s.get("start_date"), scheduledId);
        if (anchor == null) anchor = registered;   // entrambe illeggibili: comportamento precedente
        LocalDate next = "once".equals(freq) ? null : nextOccurrence(anchor, freq, registered);
        return new AdvancePlan(scheduledId, s, freq, next);
    }

    /** Parte in scrittura di {@link #advanceScheduled}. DEVE girare dentro un inTx. */
    private void applyAdvance(AdvancePlan plan, Integer transactionId, String registeredDate)
            throws SQLException {
        if (plan == null) return;
        Map<String, Object> s = plan.row();
        int scheduledId = plan.scheduledId();

        // Se la pianificata è collegata a un titolo e abbiamo il transaction_id, registra nello storico portfolio
        if (transactionId != null && s.get("portfolio_id") != null) {
            int portfolioId = ((Number) s.get("portfolio_id")).intValue();
            var tx = queryOne("SELECT amount, date FROM transactions WHERE id=?", transactionId);
            if (tx != null) {
                execute("""
                    INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                    VALUES(?,?,?,?,?,?,?)
                """, portfolioId, "coupon", 0, tx.get("amount"), tx.get("date"), transactionId,
                        Giornale.s(s.get("description")));
                // Come ogni altra transazione nata dal portafoglio: senza, la cedola registrata
                // da qui restava l'unica senza tag (registerCoupon lo mette da sempre).
                tagInvestment(transactionId);
            }
        }

        if ("once".equals(plan.freq())) {
            execute("UPDATE scheduled_transactions SET is_active=0 WHERE id=?", scheduledId);
            logger.log("PIANIFICATA COMPLETATA", "id:" + scheduledId,
                       "descrizione:" + Giornale.s(s.get("description")));
        } else if (plan.next() != null) {
            execute("UPDATE scheduled_transactions SET start_date=? WHERE id=?",
                    plan.next().toString(), scheduledId);
            logger.log("PIANIFICATA AVANZATA", "id:" + scheduledId,
                       "descrizione:" + Giornale.s(s.get("description")),
                       "registrata:" + registeredDate, "prossima:" + plan.next());
        }
    }

    /** Occorrenze degli ultimi 30 giorni + prossime N future, ciascuna con flag overdue. */
    public List<Map<String, Object>> getUpcomingAll(int futureLimit) throws SQLException {
        var scheds = getScheduled().stream()
            .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
            .toList();
        LocalDate today    = LocalDate.now();
        LocalDate lookback = today.minusDays(30);
        LocalDate horizon  = today.plusYears(2);
        List<Map<String, Object>> all = new ArrayList<>();
        for (var s : scheds) {
            LocalDate start = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            String freq = (String) s.get("frequency");
            LocalDate endDate = s.get("end_date") != null ? tryParseDate(s.get("end_date"), s.get("id")) : horizon;
            if (endDate == null) endDate = horizon;
            if (endDate.isAfter(horizon)) endDate = horizon;
            LocalDate startFrom = start.isBefore(lookback) ? firstOccurrenceFrom(start, freq, lookback) : start;
            if (startFrom == null) continue;
            LocalDate cur = startFrom;
            while (!cur.isAfter(endDate)) {
                Map<String, Object> occ = new HashMap<>(s);
                occ.put("date", cur.toString());
                occ.put("overdue", cur.isBefore(today));
                all.add(occ);
                if ("once".equals(freq)) break;
                cur = nextOccurrence(start, freq, cur);
                if (cur == null) break;
            }
        }
        all.sort(Comparator.comparing(o -> (String) o.get("date")));
        List<Map<String, Object>> overdue = all.stream().filter(o -> Boolean.TRUE.equals(o.get("overdue"))).collect(Collectors.toList());
        List<Map<String, Object>> future  = all.stream().filter(o -> !Boolean.TRUE.equals(o.get("overdue"))).limit(futureLimit).collect(Collectors.toList());
        List<Map<String, Object>> result  = new ArrayList<>(overdue);
        result.addAll(future);
        result.sort(Comparator.comparing(o -> (String) o.get("date")));
        return result;
    }

    /**
     * Proiezione saldi: per ogni conto selezionato, ritorna una lista di
     * {date, account_id, balance} con saldo giornaliero nel periodo.
     * accountIds = "1,2,3" oppure "" per tutti.
     */
    public Map<String, Object> getProjection(String fromDate, String toDate, String accountIds, boolean forceDaily) throws SQLException {
        LocalDate from = LocalDate.parse(fromDate);
        LocalDate to   = LocalDate.parse(toDate);
        // Current real balances
        List<Map<String, Object>> accounts = queryList("SELECT id, name, icon FROM accounts");
        Set<Integer> filter = new HashSet<>();
        if (accountIds != null && !accountIds.isBlank())
            for (String id : accountIds.split(",")) filter.add(Integer.parseInt(id.trim()));
        if (!filter.isEmpty()) accounts = accounts.stream()
            .filter(a -> filter.contains(((Number)a.get("id")).intValue())).collect(Collectors.toList());

        // Starting balance: sempre saldo reale di oggi (getAccounts), sia per daily che monthly.
        // Le pianificate partono da domani in entrambe le modalità.
        // La differenza daily/monthly è solo nella granularità dei punti del grafico.
        LocalDate schedFrom = from.plusDays(1);
        Map<Integer, Double> balance = new HashMap<>();
        for (var a : getAccounts()) {
            int aid = ((Number) a.get("id")).intValue();
            if (!filter.isEmpty() && !filter.contains(aid)) continue;
            balance.put(aid, ((Number) a.get("balance")).doubleValue());
        }
        for (var a : accounts) {
            int aid = ((Number) a.get("id")).intValue();
            balance.putIfAbsent(aid, 0.0);
        }

        // Expand scheduled transactions into allDeltas
        var scheds = getScheduled().stream()
            .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
            .toList();
        Map<String, Map<Integer, Double>> allDeltas = new TreeMap<>();
        for (var s : scheds) {
            int aid = ((Number) s.get("account_id")).intValue();
            Integer toAid = s.get("to_account_id") != null ? ((Number) s.get("to_account_id")).intValue() : null;
            if (!filter.isEmpty() && !filter.contains(aid) && (toAid == null || !filter.contains(toAid))) continue;
            String freq = (String) s.get("frequency");
            LocalDate start = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            LocalDate endDate = s.get("end_date") != null ? tryParseDate(s.get("end_date"), s.get("id")) : to;
            if (endDate == null) endDate = to;
            if (endDate.isAfter(to)) endDate = to;
            LocalDate cur = firstOccurrenceFrom(start, freq, schedFrom);
            if (cur == null) continue;
            double amount = ((Number) s.get("amount")).doubleValue();
            String type = (String) s.get("type");
            while (!cur.isAfter(endDate)) {
                String ds = cur.toString();
                allDeltas.computeIfAbsent(ds, k -> new HashMap<>());
                if ("income".equals(type) && (filter.isEmpty() || filter.contains(aid))) {
                    allDeltas.get(ds).merge(aid, amount, Double::sum);
                } else if ("expense".equals(type) && (filter.isEmpty() || filter.contains(aid))) {
                    allDeltas.get(ds).merge(aid, -amount, Double::sum);
                } else if ("transfer".equals(type)) {
                    if (filter.isEmpty() || filter.contains(aid))
                        allDeltas.get(ds).merge(aid, -amount, Double::sum);
                    if (toAid != null && (filter.isEmpty() || filter.contains(toAid)))
                        allDeltas.get(ds).merge(toAid, amount, Double::sum);
                }
                if ("once".equals(freq)) break;
                cur = nextOccurrence(start, freq, cur);
                if (cur == null) break;
            }
        }

        // Build time series
        List<Map<String, Object>> series = new ArrayList<>();
        Map<Integer, Double> running = new HashMap<>(balance);
        List<String> deltaKeys = new ArrayList<>(allDeltas.keySet());
        int di = 0;

        if (forceDaily) {
            // Giornaliero: un punto per ogni giorno
            LocalDate c = from;
            while (!c.isAfter(to)) {
                String cs = c.toString();
                while (di < deltaKeys.size() && deltaKeys.get(di).compareTo(cs) <= 0) {
                    for (var e : allDeltas.get(deltaKeys.get(di)).entrySet())
                        running.merge(e.getKey(), e.getValue(), Double::sum);
                    di++;
                }
                for (var a : accounts) {
                    int aid = ((Number) a.get("id")).intValue();
                    Map<String, Object> pt = new HashMap<>();
                    pt.put("date", cs); pt.put("account_id", aid);
                    pt.put("account_name", a.get("name"));
                    pt.put("balance", running.getOrDefault(aid, 0.0));
                    series.add(pt);
                }
                c = c.plusDays(1);
            }
        } else {
            // Mensile: primo punto = oggi (saldo reale), poi fine di ogni mese.
            String todayStr = from.toString();
            for (var a : accounts) {
                int aid = ((Number) a.get("id")).intValue();
                Map<String, Object> pt = new HashMap<>();
                pt.put("date", todayStr); pt.put("account_id", aid);
                pt.put("account_name", a.get("name"));
                pt.put("balance", running.getOrDefault(aid, 0.0));
                series.add(pt);
            }
            // Poi un punto per ogni fine mese nel periodo
            LocalDate c = from;
            while (!c.isAfter(to)) {
                LocalDate eom = c.withDayOfMonth(c.lengthOfMonth());
                if (eom.isAfter(to)) eom = to;
                if (eom.equals(from)) { c = eom.plusDays(1); continue; } // salta se oggi è già fine mese
                String es = eom.toString();
                while (di < deltaKeys.size() && deltaKeys.get(di).compareTo(es) <= 0) {
                    for (var e : allDeltas.get(deltaKeys.get(di)).entrySet())
                        running.merge(e.getKey(), e.getValue(), Double::sum);
                    di++;
                }
                for (var a : accounts) {
                    int aid = ((Number) a.get("id")).intValue();
                    Map<String, Object> pt = new HashMap<>();
                    pt.put("date", es); pt.put("account_id", aid);
                    pt.put("account_name", a.get("name"));
                    pt.put("balance", running.getOrDefault(aid, 0.0));
                    series.add(pt);
                }
                c = eom.plusDays(1);
            }
        }

        // Monthly cash flow
        Map<String, double[]> cashflow = new TreeMap<>();
        for (var s : getScheduled().stream()
                .filter(sc -> Integer.valueOf(1).equals(sc.get("is_active"))).toList()) {
            int aid = ((Number) s.get("account_id")).intValue();
            if (!filter.isEmpty() && !filter.contains(aid)) continue;
            String freq = (String) s.get("frequency");
            LocalDate start = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            LocalDate endDate = s.get("end_date") != null ? tryParseDate(s.get("end_date"), s.get("id")) : to;
            if (endDate == null) endDate = to;
            if (endDate.isAfter(to)) endDate = to;
            LocalDate cur2 = firstOccurrenceFrom(start, freq, from);
            if (cur2 == null) continue;
            double amount = ((Number) s.get("amount")).doubleValue();
            String type = (String) s.get("type");
            while (!cur2.isAfter(endDate)) {
                String month = cur2.toString().substring(0, 7);
                cashflow.computeIfAbsent(month, k -> new double[]{0,0});
                if ("income".equals(type))  cashflow.get(month)[0] += amount;
                if ("expense".equals(type)) cashflow.get(month)[1] += amount;
                if ("once".equals(freq)) break;
                cur2 = nextOccurrence(start, freq, cur2);
                if (cur2 == null) break;
            }
        }
        List<Map<String, Object>> cfList = new ArrayList<>();
        cashflow.forEach((month, vals) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("month", month); m.put("income", vals[0]); m.put("expense", vals[1]);
            cfList.add(m);
        });

        return Map.of("series", series, "cashflow", cfList, "accounts", accounts);
    }

    // ─── Portafoglio ──────────────────────────────────────────────────────────

    /**
     * Tutte le posizioni del portafoglio con aggregati storici (buy/sell/cedole/dividendi/
     * spese/commissioni) e il P&L realizzato, calcolato con un walk-through cronologico
     * dei buy/sell che ricostruisce il costo medio runtime (corretto anche con vendite parziali).
     */
    /**
     * Commissione pagata su ogni compravendita, in rapporto al controvalore: una riga per
     * operazione, {asset_type, rate} con rate in frazione (0.0015 = 0,15%). Serve a stimare la
     * commissione di una vendita non ancora fatta (colonna "Netto se vendi" in portfolio.js,
     * che ne prende la mediana per tipo). Solo lettura: la stima la fa il JS.
     * La commissione d'acquisto sta sulla riga 'buy'; quella di vendita sulla figlia 'expense'
     * con nota 'Commissione' — legata da parent_pt_id, o (righe pre-v24) da titolo + data.
     * Le operazioni senza commissione registrata (posizioni caricate a mano) non dicono niente
     * sulla tariffa e si escludono.
     */
    public List<Map<String, Object>> getPortfolioCommissionRates() throws SQLException {
        return queryList("""
            SELECT p.asset_type, pt.commission / (pt.quantity * pt.price
                       / (CASE WHEN p.asset_type = 'bond' THEN 100.0 ELSE 1.0 END)) AS rate
            FROM portfolio_transactions pt
            JOIN portfolio p ON p.id = pt.portfolio_id
            WHERE pt.type = 'buy' AND pt.commission > 0 AND pt.quantity * pt.price > 0
            UNION ALL
            SELECT p.asset_type, SUM(c.commission) / (s.quantity * s.price
                       / (CASE WHEN p.asset_type = 'bond' THEN 100.0 ELSE 1.0 END)) AS rate
            FROM portfolio_transactions s
            JOIN portfolio p ON p.id = s.portfolio_id
            JOIN portfolio_transactions c
              ON c.type = 'expense' AND c.notes = 'Commissione' AND c.commission > 0
             AND (c.parent_pt_id = s.id
                  OR (c.parent_pt_id IS NULL AND c.portfolio_id = s.portfolio_id AND c.date = s.date))
            WHERE s.type = 'sell' AND s.quantity * s.price > 0
            GROUP BY s.id
        """);
    }

    public List<Map<String, Object>> getPortfolio() throws SQLException {
        // Aggregati storici per posizione: somme di buy/sell/cedole/dividendi/spese/commissioni
        // I valori principal (qty*price) sono sommati grezzi: JS converte per bond (÷100)
        // Gli aggregati stanno in una derived table raggruppata per portfolio_id invece che in 9
        // subquery correlate: quelle venivano rivalutate una volta PER POSIZIONE (9 × N scansioni
        // di portfolio_transactions), qui portfolio_transactions viene letta UNA volta sola.
        // COALESCE fuori dal LEFT JOIN perché una posizione senza movimenti non ha riga in agg:
        // le somme devono restare 0 come prima, non NULL. MIN(CASE...) su first_buy_date resta
        // NULL se non ci sono buy, esattamente come la subquery originale.
        List<Map<String, Object>> positions = queryList("""
            SELECT p.*, a.name AS account_name, a.icon AS account_icon, a.color AS account_color,
                   agg.first_buy_date                             AS first_buy_date,
                   COALESCE(agg.total_buy_principal,    0)        AS total_buy_principal,
                   COALESCE(agg.total_sell_principal,   0)        AS total_sell_principal,
                   COALESCE(agg.total_sold_qty,         0)        AS total_sold_qty,
                   COALESCE(agg.total_coupons,          0)        AS total_coupons,
                   COALESCE(agg.total_dividends,        0)        AS total_dividends,
                   COALESCE(agg.total_expenses,         0)        AS total_expenses,
                   COALESCE(agg.total_other_expenses,   0)        AS total_other_expenses,
                   COALESCE(agg.total_sell_commissions, 0)        AS total_sell_commissions,
                   COALESCE(agg.total_buy_commissions,  0)        AS total_buy_commissions,
                   COALESCE(agg.total_taxes,            0)        AS total_taxes,
                   -- Quante pianificate ATTIVE già coprono le cedole di questa posizione: serve
                   -- solo a dire "0 o non 0" (vedi portfolio.js/init.js, avviso cedola non
                   -- pianificata), non un conteggio storico — per questo è una subquery correlata
                   -- su p.id invece che dentro l'aggregato sopra, che è raggruppato per
                   -- portfolio_transactions e non ha nulla a che fare con scheduled_transactions.
                   (SELECT COUNT(*) FROM scheduled_transactions st
                     WHERE st.portfolio_id = p.id AND st.is_active = 1) AS active_scheduled_count
            FROM portfolio p
            JOIN accounts a ON p.account_id = a.id
            LEFT JOIN (
                SELECT pt.portfolio_id,
                       MIN(CASE WHEN pt.type = 'buy'  THEN pt.date END)                AS first_buy_date,
                       SUM(CASE WHEN pt.type = 'buy'  THEN pt.quantity * pt.price ELSE 0 END) AS total_buy_principal,
                       SUM(CASE WHEN pt.type = 'sell' THEN pt.quantity * pt.price ELSE 0 END) AS total_sell_principal,
                       SUM(CASE WHEN pt.type = 'sell' THEN pt.quantity ELSE 0 END)     AS total_sold_qty,
                       SUM(CASE WHEN pt.type = 'coupon'   THEN pt.price ELSE 0 END)    AS total_coupons,
                       SUM(CASE WHEN pt.type = 'dividend' THEN pt.price ELSE 0 END)    AS total_dividends,
                       SUM(CASE WHEN pt.type = 'expense'  THEN pt.price ELSE 0 END)    AS total_expenses,
                       SUM(CASE WHEN pt.type = 'expense'
                                 AND COALESCE(pt.notes,'') NOT IN ('Commissione','Commissione acquisto','Rateo acquisto')
                                THEN pt.price ELSE 0 END)                              AS total_other_expenses,
                       SUM(CASE WHEN pt.type = 'expense' AND pt.notes = 'Commissione'
                                THEN COALESCE(pt.commission,0) ELSE 0 END)             AS total_sell_commissions,
                       -- Commissioni d'acquisto: lette dalla riga 'buy' stessa, non dalla riga
                       -- 'expense' di contropartita. Le due sono sempre di pari importo, ma le
                       -- posizioni importate via "Carica esistente" hanno solo la riga buy.
                       -- Servono a scorporare la commissione dal P&L mkt, che per definizione
                       -- misura la sola variazione di prezzo (avg_price la include invece già).
                       SUM(CASE WHEN pt.type = 'buy'
                                THEN COALESCE(pt.commission,0) ELSE 0 END)             AS total_buy_commissions,
                       -- Imposte su rendite già pagate (registerPortfolioTax): servono alla
                       -- colonna "Netto se vendi", che dice quanto resta davvero in tasca.
                       SUM(CASE WHEN pt.type = 'tax' THEN pt.price ELSE 0 END)         AS total_taxes
                FROM portfolio_transactions pt
                GROUP BY pt.portfolio_id
            ) agg ON agg.portfolio_id = p.id
            ORDER BY a.name, p.ticker
        """);

        // Realized P&L corretto: walking-through cronologico dei buy/sell con avg_price runtime.
        // L'approccio precedente (sell_revenue − sold_qty × avg_corrente) è errato se l'avg_price
        // è cambiato tra una vendita e l'altra (es. sell parziale seguito da nuovo buy a prezzo diverso).
        // Per posizioni importate via "Carica esistente" (no pt buy rows) si pre-seeda lo stato con
        // la qty importata e l'avg stored, così i sell successivi usano il costo medio corretto.
        var ptRows = queryList("""
            SELECT portfolio_id, type, quantity, price, COALESCE(commission,0) AS commission, date, id
            FROM portfolio_transactions
            WHERE type IN ('buy','sell')
            ORDER BY portfolio_id, date, id
        """);
        // Pre-calcola per-portfolio: total_buy_qty (per dedurre imported_qty)
        Map<Long, Double> totalBuyQty = new HashMap<>();
        for (var r : ptRows) {
            if ("buy".equals(r.get("type"))) {
                long pid = ((Number)r.get("portfolio_id")).longValue();
                totalBuyQty.merge(pid, ((Number)r.get("quantity")).doubleValue(), Double::sum);
            }
        }
        // Seed iniziale: imported_qty = current_qty + sold_qty − bought_qty
        Map<Long, double[]> state = new HashMap<>(); // portfolioId -> [qty, avg, realized]
        Map<Long, Boolean> isBondMap = new HashMap<>();
        for (var pos : positions) {
            long pid = ((Number)pos.get("id")).longValue();
            boolean isBond = "bond".equals(pos.get("asset_type"));
            isBondMap.put(pid, isBond);
            double curQty   = ((Number)pos.get("quantity")).doubleValue();
            double soldQty  = ((Number)pos.get("total_sold_qty")).doubleValue();
            double boughtQ  = totalBuyQty.getOrDefault(pid, 0.0);
            double imported = curQty + soldQty - boughtQ;
            double storedAvg = ((Number)pos.get("avg_price")).doubleValue();
            state.put(pid, imported > 0.00001
                ? new double[]{imported, storedAvg, 0}
                : new double[]{0, 0, 0});
        }
        for (var r : ptRows) {
            long pid = ((Number)r.get("portfolio_id")).longValue();
            boolean isBond = isBondMap.getOrDefault(pid, false);
            double divisor = isBond ? 100.0 : 1.0;
            String type = (String)r.get("type");
            double q  = ((Number)r.get("quantity")).doubleValue();
            double pr = ((Number)r.get("price")).doubleValue();
            double cm = ((Number)r.get("commission")).doubleValue();
            double[] s = state.computeIfAbsent(pid, k -> new double[]{0, 0, 0});
            if ("buy".equals(type)) {
                double newQty = s[0] + q;
                if (newQty > 0) {
                    s[1] = isBond
                        ? (s[0] * s[1] + q * pr + cm * 100) / newQty
                        : (s[0] * s[1] + q * pr + cm) / newQty;
                }
                s[0] = newQty;
            } else { // sell
                s[2] += (pr - s[1]) * q / divisor;
                s[0] -= q;
                if (s[0] < 0.00001) { s[0] = 0; s[1] = 0; }
            }
        }
        for (var pos : positions) {
            long pid = ((Number)pos.get("id")).longValue();
            double[] s = state.get(pid);
            pos.put("realized_pnl", s != null ? r2(s[2]) : 0.0);
        }
        return positions;
    }

    // ⚠️ Qui stava commissionCategoryId(), rimossa: cercava per nome la categoria in cui
    // registrare le commissioni con una cascata di quattro LIKE che finiva sulla "prima
    // categoria di spesa per id". Non la chiamava più nessuno dalla v24, da quando la
    // commissione ha smesso di essere una transazione di spesa a sé ed è entrata nel prezzo di
    // carico (vedi buyStock/sellStock). Tenerla in giro invitava a riusarla: era esattamente il
    // tipo di euristica per nome che la v25 ha eliminato dai percorsi quotidiani.

    // Categorie di sistema delle operazioni su titoli. Sono escluse da budget e report: una
    // plusvalenza muove il patrimonio ma non è reddito pianificabile, e se entrasse nelle medie
    // falserebbe tasso di risparmio, previsioni e Salute Finanziaria. Le cedole invece NO: quelle
    // sono ricorrenti, si pianificano, e restano in "Cedole e dividendi" dentro il budget.
    private static final String CAT_PLUSVALENZE  = "Plusvalenze";
    private static final String CAT_MINUSVALENZE = "Minusvalenze";
    private static final String CAT_IMPOSTE      = "Imposte su rendite";
    private static final String CAT_CEDOLE       = "Cedole e dividendi";
    // v26: rateo lordo di un acquisto obbligazionario. Esclusa da budget come le prime tre —
    // torna con la prima cedola, non è una spesa pianificabile, e nel frattempo distorcerebbe
    // il mese in cui è avvenuto l'acquisto.
    private static final String CAT_RATEO        = "Rateo obbligazioni";

    // Chiavi di sistema (v25): sono il VERO legame fra codice e categoria. Il nome qui sopra è
    // solo il valore iniziale, l'utente può cambiarlo — la chiave no, non è esposta dalla UI.
    // Stesso meccanismo dei tag di sistema (tags.system_key, vedi ensureSystemTags).
    private static final String SK_PLUSVALENZE  = "plusvalenze";
    private static final String SK_MINUSVALENZE = "minusvalenze";
    private static final String SK_IMPOSTE      = "imposte_rendite";
    private static final String SK_CEDOLE       = "cedole_dividendi";
    private static final String SK_RATEO        = "rateo_obbligazioni";

    /**
     * Timbra la system_key sulle categorie degli investimenti già esistenti, riconoscendole
     * per nome — l'ultima volta che il nome viene usato come identificatore.
     *
     * ⚠️ È l'UNICO punto in cui si tira a indovinare. Le euristiche stanno qui, in un blocco
     * che gira una volta sola alla migrazione v25: a runtime la ricerca è per chiave, con al
     * più un ripiego su nomi esatti. Un'euristica nel percorso quotidiano cambierebbe risposta
     * nel tempo — basta che l'utente crei una categoria che assomiglia a quella cercata.
     *
     * Per le cedole c'è un secondo tentativo approssimato: quella categoria è la "Investimenti"
     * del seed rinominata (is_default=1), e in un DB in cui il rinomino è avvenuto prima della
     * v25 il nome esatto non basta a ritrovarla.
     */
    private void backfillCategorySystemKeys() throws SQLException {
        // {system_key, nome storico, tipo}
        String[][] sys = {
            {SK_PLUSVALENZE,  CAT_PLUSVALENZE,  "income"},
            {SK_MINUSVALENZE, CAT_MINUSVALENZE, "expense"},
            {SK_IMPOSTE,      CAT_IMPOSTE,      "expense"},
            {SK_CEDOLE,       CAT_CEDOLE,       "income"},
        };
        for (String[] s : sys) {
            // Il sottoselect con LIMIT 1 evita di timbrare la stessa chiave su due righe se in
            // passato si erano già create categorie doppie con lo stesso nome (era possibile).
            execute("""
                UPDATE categories SET system_key=?
                 WHERE id = (SELECT id FROM categories
                              WHERE name=? AND type=? AND system_key IS NULL
                              ORDER BY id LIMIT 1)
            """, s[0], s[1], s[2]);
        }
        // Cedole: se il nome esatto non ha trovato niente, riconosce la categoria rinominata.
        if (queryOne("SELECT id FROM categories WHERE system_key=?", SK_CEDOLE) == null) {
            execute("""
                UPDATE categories SET system_key=?
                 WHERE id = (SELECT id FROM categories
                              WHERE type='income' AND system_key IS NULL
                                AND (LOWER(name) LIKE '%edole%' OR LOWER(name) LIKE '%dividend%'
                                     OR (LOWER(name) LIKE '%nvestiment%' AND is_default=1))
                              ORDER BY id LIMIT 1)
            """, SK_CEDOLE);
        }
        var stamped = queryList("SELECT system_key, name FROM categories WHERE system_key IS NOT NULL ORDER BY id");
        for (var r : stamped)
            logger.log("CATEGORIA MARCATA DI SISTEMA", "chiave:" + r.get("system_key"),
                       "nome:" + Giornale.s(r.get("name")), "via:migrazione_v25");
    }

    /**
     * Id della categoria a cui è agganciata la chiave data, o null se non esiste.
     *
     * Prima la chiave, poi — solo come rete — il nome ESATTO con cui la categoria nasce.
     * Il ripiego serve al DB in cui la categoria è stata creata fra l'aggiornamento dello
     * schema e il primo movimento, e adotta una categoria che l'utente avesse creato a mano
     * con quel nome preciso: è deterministico, quindi o adotta sempre quella o mai. Trovandola
     * le timbra la chiave, così il ripiego serve una volta sola e poi tace per sempre.
     */
    private Integer systemCategoryIdByKey(String key, String exactName, String type) throws SQLException {
        var cat = queryOne("SELECT id FROM categories WHERE system_key=?", key);
        if (cat != null) return ((Number) cat.get("id")).intValue();
        cat = queryOne("SELECT id FROM categories WHERE name=? AND type=? AND system_key IS NULL ORDER BY id LIMIT 1",
                       exactName, type);
        if (cat == null) return null;
        int id = ((Number) cat.get("id")).intValue();
        execute("UPDATE categories SET system_key=? WHERE id=?", key, id);
        logger.log("CATEGORIA MARCATA DI SISTEMA", "id:" + id, "nome:" + exactName, "chiave:" + key,
                   "via:nome_esatto");
        return id;
    }

    /**
     * Categoria di cedole e dividendi. A differenza delle altre tre NON è esclusa da budget e
     * report: le cedole sono ricorrenti e si pianificano, quindi devono restare nelle previsioni.
     * ⚠️ La catena di fallback esiste perché questa categoria si chiamava "Investimenti" e i
     * punti che la cercavano usavano LIKE '%nvestiment%': dopo il rinomino quel filtro non
     * trovava più nulla e le cedole sarebbero finite nella prima categoria income qualsiasi.
     */
    private int couponCategoryId() throws SQLException {
        Integer byKey = systemCategoryIdByKey(SK_CEDOLE, CAT_CEDOLE, "income");
        if (byKey != null) return byKey;
        // Su un DB nuovo questa categoria esiste già: è la "Investimenti" del seed, di cui
        // "Cedole e dividendi" è solo il rinomino (stessa icona, stesso colore). Adottarla
        // evita di affiancargliene una seconda che fa la stessa cosa. Nome esatto e is_default:
        // una "Investimenti" creata a mano dall'utente non viene toccata.
        var seed = queryOne(
            "SELECT id FROM categories WHERE name='Investimenti' AND type='income' AND is_default=1 AND system_key IS NULL ORDER BY id LIMIT 1");
        if (seed != null) {
            int id = ((Number) seed.get("id")).intValue();
            execute("UPDATE categories SET system_key=? WHERE id=?", SK_CEDOLE, id);
            logger.log("CATEGORIA MARCATA DI SISTEMA", "id:" + id, "nome:Investimenti",
                       "chiave:" + SK_CEDOLE, "via:seed");
            return id;
        }

        var parent = queryOne("SELECT id FROM categories WHERE name='Entrate' AND type='income' AND parent_id IS NULL");
        Integer parentId = parent != null ? ((Number) parent.get("id")).intValue() : null;
        long id = execute("""
            INSERT INTO categories(name,type,icon,color,parent_id,excluded_from_budget,system_key)
            VALUES(?,?,?,?,?,0,?)
        """, CAT_CEDOLE, "income", "📈", "#d29922", parentId, SK_CEDOLE);
        logger.log("CATEGORIA CREATA", "nome:" + CAT_CEDOLE, "tipo:income", "esclusa_da_budget:no",
                   "chiave:" + SK_CEDOLE);
        return (int) id;
    }

    /**
     * Id di una categoria di sistema per gli investimenti; se manca la crea, già marcata come
     * esclusa da budget e report e appesa al parent giusto (Entrate per le entrate, Varie per
     * le uscite).
     * ⚠️ Nessun ripiego su "la prima categoria di spesa che c'è": scriverebbe una plusvalenza da
     * migliaia di euro in una categoria a caso, e nessun report lo segnalerebbe. Se la categoria
     * non esiste la si crea — è l'unica risposta giusta a "dove la metto".
     */
    private int investCategoryId(String key, String name, String type, String icon, String color) throws SQLException {
        Integer byKey = systemCategoryIdByKey(key, name, type);
        if (byKey != null) return byKey;

        String parentName = "income".equals(type) ? "Entrate" : "Varie";
        var parent = queryOne(
            "SELECT id FROM categories WHERE name=? AND type=? AND parent_id IS NULL", parentName, type);
        Integer parentId = parent != null ? ((Number) parent.get("id")).intValue() : null;

        long id = execute("""
            INSERT INTO categories(name,type,icon,color,parent_id,excluded_from_budget,system_key)
            VALUES(?,?,?,?,?,1,?)
        """, name, type, icon, color, parentId, key);
        logger.log("CATEGORIA CREATA", "nome:" + name, "tipo:" + type, "esclusa_da_budget:si",
                   "chiave:" + key);
        return (int) id;
    }

    /** Storico movimenti (buy/sell/cedole/dividendi/spese) di una posizione. */
    public List<Map<String, Object>> getPortfolioTransactions(int portfolioId) throws SQLException {
        return queryList("""
            SELECT pt.*, t.date AS tx_date, a_from.name AS from_account, a_to.name AS to_account
            FROM portfolio_transactions pt
            LEFT JOIN transactions t ON pt.transaction_id = t.id
            LEFT JOIN accounts a_from ON t.account_id = a_from.id
            LEFT JOIN accounts a_to ON t.to_account_id = a_to.id
            WHERE pt.portfolio_id = ?
            ORDER BY pt.date DESC, pt.id DESC
        """, portfolioId);
    }

    /**
     * Registra un acquisto: bonifico (transfer) dal conto liquidità a quello investimenti,
     * crea/aggiorna la posizione ricalcolando il prezzo medio, e registra il movimento "buy".
     * La commissione resta dentro questo bonifico (e dentro avg_price) con solo una riga di
     * storico a parte. L'eventuale rateo lordo (bond) invece esce con una VERA transazione
     * "expense" separata, in una categoria esclusa da budget: non tocca né il bonifico né
     * avg_price, vedi i commenti più sotto.
     */
    public Map<String, Object> buyStock(JsonObject p) throws SQLException {
        int investAccountId  = p.get("account_id").getAsInt();
        int fromAccountId    = p.get("from_account_id").getAsInt();
        String ticker        = p.get("ticker").getAsString().toUpperCase();
        String name          = p.get("name").getAsString();
        double qty           = p.get("quantity").getAsDouble();
        double price         = r4(p.get("price").getAsDouble());
        String date          = p.get("date").getAsString();
        String notes         = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;
        String assetType     = p.has("asset_type") && !p.get("asset_type").isJsonNull() ? p.get("asset_type").getAsString() : "equity";
        // Paese/emittente: serve ai grafici "Esposizione per paese" della tab Analisi, che senza
        // valore accorpano la posizione in "Sconosciuto". Si scrive solo alla CREAZIONE della
        // posizione: su "Acquista altro" il campo arriva già valorizzato e in sola lettura, e un
        // UPDATE qui sovrascriverebbe con un valore vecchio quello corretto a mano da updatePortfolioItem.
        String country       = p.has("country") && !p.get("country").isJsonNull() ? p.get("country").getAsString() : null;
        double faceValue     = r4(p.has("face_value") && !p.get("face_value").isJsonNull() ? p.get("face_value").getAsDouble() : 1.0);
        String maturityDate  = p.has("maturity_date") && !p.get("maturity_date").isJsonNull() ? p.get("maturity_date").getAsString() : null;
        double couponRate    = p.has("coupon_rate") && !p.get("coupon_rate").isJsonNull() ? p.get("coupon_rate").getAsDouble() : 0.0;
        String couponFreq    = p.has("coupon_frequency") && !p.get("coupon_frequency").isJsonNull() ? p.get("coupon_frequency").getAsString() : null;
        double couponTax     = p.has("coupon_tax") && !p.get("coupon_tax").isJsonNull() ? p.get("coupon_tax").getAsDouble() : DEFAULT_COUPON_TAX;
        double commissions   = r2(p.has("commissions") && !p.get("commissions").isJsonNull() ? p.get("commissions").getAsDouble() : 0.0);
        // Rateo lordo pagato al venditore (solo bond): entra nel bonifico ma MAI in avg_price,
        // vedi sotto. Torna con la prima cedola incassata, non è un vero carico del titolo.
        double accruedInterest = r2(p.has("accrued_interest") && !p.get("accrued_interest").isJsonNull() ? p.get("accrued_interest").getAsDouble() : 0.0);
        boolean isBond       = "bond".equals(assetType);
        double pureAmount    = r2(isBond ? qty * price / 100.0 : qty * price);

        // Validazione lato server: qty==0 finiva a denominatore nel calcolo del prezzo medio
        // (sia sul ramo "posizione esistente" sia su quello nuovo) producendo NaN o Infinity in
        // avg_price. Da lì in poi ogni P&L, valorizzazione e totale del portafoglio diventa NaN,
        // e il valore resta nel DB: non c'è nulla che lo ricalcoli. Prima era validato solo lato
        // JS, quindi bastava una chiamata dal browser del telefono o una API diretta per passarci.
        if (!(qty > 0))
            throw new SQLException("Quantità non valida (" + qty + "): deve essere maggiore di zero.");
        if (!(price > 0))
            throw new SQLException("Prezzo non valido (" + price + "): deve essere maggiore di zero.");
        if (accruedInterest < 0)
            throw new SQLException("Rateo non valido (" + accruedInterest + "): non può essere negativo.");

        return inTx(() -> {
            var cat = queryOne("SELECT id FROM categories WHERE type='transfer' LIMIT 1");
            Integer catId = cat != null ? ((Number)cat.get("id")).intValue() : null;

            // Bonifico per l'importo puro PIÙ la commissione: è quello che vale come carico della
            // posizione, ed è anche quanto la commissione vale nel prezzo di carico (avg_price
            // la incorpora, vedi sotto). Così il saldo del conto investimenti coincide sempre col
            // carico delle posizioni, che è la proprietà su cui si regge il calcolo della
            // plus/minusvalenza alla vendita — e su cui quel conto torna a zero quando si chiude.
            // ⚠️ Prima il giroconto era del solo importo puro e la commissione era una
            // transazione di spesa a parte: veniva quindi sottratta due volte dal patrimonio,
            // una come spesa e una dentro il carico. Non si vedeva solo perché la plusvalenza
            // non veniva registrata da nessuna parte.
            // ⚠️ Il rateo NON entra qui: se finisse nello stesso bonifico, il conto investimenti
            // lo terrebbe per sempre (la cedola che lo "restituisce" arriva su un altro conto, non
            // passa da qui), e alla chiusura della posizione quel conto non tornerebbe più a zero.
            // Esce invece dal conto liquidità con una transazione a sé, poco sotto.
            long txId = execute("""
                INSERT INTO transactions(date,amount,type,category_id,account_id,to_account_id,description,reconciled)
                VALUES(?,?,?,?,?,?,?,0)
            """, date, r2(pureAmount + commissions), "transfer", catId, fromAccountId, investAccountId,
                "Acquisto " + ticker);
            tagInvestment(txId);

            var existing = queryOne("SELECT * FROM portfolio WHERE account_id=? AND ticker=?",
                    investAccountId, ticker);
            long portfolioId;
            if (existing != null) {
                double existQty  = ((Number)existing.get("quantity")).doubleValue();
                double existAvg  = ((Number)existing.get("avg_price")).doubleValue();
                double existComm = existing.get("total_commissions") != null
                        ? ((Number)existing.get("total_commissions")).doubleValue() : 0.0;
                double newAvg = r4(isBond
                    ? (existQty * existAvg + qty * price + commissions * 100) / (existQty + qty)
                    : (existQty * existAvg + qty * price + commissions) / (existQty + qty));
                portfolioId = ((Number)existing.get("id")).longValue();
                execute("UPDATE portfolio SET quantity=?, avg_price=?, current_price=?, total_commissions=? WHERE id=?",
                        existQty + qty, newAvg, price, r2(existComm + commissions), portfolioId);
            } else {
                double initAvg = r4(isBond
                    ? price + (commissions > 0 ? commissions * 100 / qty : 0)
                    : (commissions > 0 ? (qty * price + commissions) / qty : price));
                portfolioId = execute("""
                    INSERT INTO portfolio(account_id,ticker,name,quantity,avg_price,current_price,notes,
                                          asset_type,face_value,maturity_date,coupon_rate,coupon_frequency,coupon_tax,total_commissions,country)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, investAccountId, ticker, name, qty, initAvg, price, notes,
                     assetType, faceValue, maturityDate, couponRate, couponFreq, couponTax, commissions, country);
            }

            long buyPtId = execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,commission,accrued_interest)
                VALUES(?,?,?,?,?,?,?,?,?)
            """, portfolioId, "buy", qty, price, date, txId, notes, commissions, accruedInterest);

            if (commissions > 0) {
                // Riga di solo storico, senza transazione collegata: il denaro è già uscito
                // dentro il giroconto qui sopra. Serve a far comparire la commissione nello
                // storico della posizione, dove l'utente si aspetta di vederla.
                // ⚠️ Le note devono restare esattamente "Commissione acquisto": sia il SQL di
                // total_other_expenses sia IS_COMMISSION_NOTE in portfolio.js escludono questa
                // riga dai totali proprio guardando quel testo, perché la commissione è già
                // contata nella riga 'buy' (colonna commission). Cambiarlo la conterebbe due volte.
                execute("""
                    INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,commission,parent_pt_id)
                    VALUES(?,?,?,?,?,?,?,?,?)
                """, portfolioId, "expense", 0, commissions, date, null, "Commissione acquisto", commissions, buyPtId);
                logger.log("COMMISSIONE ACQUISTO", "ticker:" + ticker, "importo:" + Giornale.amt(commissions),
                           "nel giroconto:si");
            }

            if (accruedInterest > 0) {
                // A differenza della commissione, il rateo NON è nel bonifico qui sopra: è una
                // vera uscita a sé dal conto pagante, in una categoria esclusa da budget e report
                // (stesso trattamento di Plusvalenze/Minusvalenze/Imposte, vedi CAT_RATEO) — non
                // è una spesa pianificabile, e nel mese dell'acquisto distorcerebbe il budget per
                // un importo che tornerà con la prima cedola.
                int rateoCatId = investCategoryId(SK_RATEO, CAT_RATEO, "expense", "⏳", "#2f81f7");
                long rateoTxId = execute("""
                    INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                    VALUES(?,?,?,?,?,?,0)
                """, date, accruedInterest, "expense", rateoCatId, fromAccountId, "Rateo acquisto " + ticker);
                tagInvestment(rateoTxId);
                // ⚠️ Le note devono restare esattamente "Rateo acquisto": sia il SQL di
                // total_other_expenses sia IS_ACCRUED_NOTE in portfolio.js escludono questa riga
                // dai totali/dal rendimento del portafoglio guardando quel testo — il rateo non è
                // un vero costo della posizione, torna con la prima cedola.
                execute("""
                    INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,accrued_interest,parent_pt_id)
                    VALUES(?,?,?,?,?,?,?,?,?)
                """, portfolioId, "expense", 0, accruedInterest, date, rateoTxId, "Rateo acquisto", accruedInterest, buyPtId);
                logger.log("RATEO ACQUISTO", "ticker:" + ticker, "importo:" + Giornale.amt(accruedInterest),
                           "nel giroconto:no", "conto:" + fromAccountId);
            }

            logger.log("TITOLO ACQUISTATO", "ticker:" + ticker, "nome:" + name,
                       "quantita:" + qty, "prezzo:" + Giornale.amt(price),
                       "commissioni:" + Giornale.amt(commissions), "rateo:" + Giornale.amt(accruedInterest),
                       "data:" + date);
            return queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        });
    }

    /**
     * Registra una vendita (o il rimborso a scadenza di un'obbligazione, che è una vendita a 100).
     *
     * Genera fino a quattro scritture, tutte sul conto investimenti tranne l'accredito:
     *   1. plusvalenza  → entrata  in "Plusvalenze"        (o uscita in "Minusvalenze")
     *   2. imposta      → uscita   in "Imposte su rendite" (se trattenuta)
     *   3. accredito    → giroconto verso il conto liquidità, per il netto incassato
     *   4. commissione  → sola riga di storico: è già scontata dal ricavo, non è una transazione
     *
     * Il guadagno nasce sul conto investimenti, non su quello di liquidità: è lì che si è
     * prodotto, e così viene registrato anche se i soldi restano sul deposito invece di essere
     * prelevati. Il conto investimenti torna così esattamente a zero sulla posizione chiusa:
     *   carico + plusvalenza − imposta − accredito = 0
     *
     * ⚠️ Prima il giroconto portava via il ricavo LORDO da un conto che conteneva solo il
     * carico: ogni vendita in utile lasciava il conto investimenti sotto di quell'utile, e il
     * guadagno non compariva da nessuna parte se non nella pagina Titoli.
     */
    public Map<String, Object> sellStock(JsonObject p) throws SQLException {
        int portfolioId   = p.get("portfolio_id").getAsInt();
        int toAccountId   = p.get("to_account_id").getAsInt();
        double qty        = p.get("quantity").getAsDouble();
        double price      = r4(p.get("price").getAsDouble());
        String date       = p.get("date").getAsString();
        String notes      = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;
        double commission = p.has("commission") && !p.get("commission").isJsonNull() ? r2(p.get("commission").getAsDouble()) : 0.0;
        // ⚠️ Nessuna imposta qui dentro: la banca addebita il capital gain settimane dopo la
        // vendita, spesso cumulato su più operazioni. Al momento della vendita quel numero non
        // si conosce, e inventarlo significherebbe scrivere un'uscita in una data in cui non è
        // mai avvenuta. Si registra a parte con registerPortfolioTax(), anche a posizione chiusa.

        // Valida prima di aprire la transazione
        var position = queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        if (position == null) throw new SQLException("Posizione non trovata");
        double existQty     = ((Number)position.get("quantity")).doubleValue();
        double avgPrice     = ((Number)position.get("avg_price")).doubleValue();
        int investAccountId = ((Number)position.get("account_id")).intValue();
        String ticker       = (String)position.get("ticker");
        // Limite inferiore oltre a quello superiore: una qty negativa AUMENTEREBBE la posizione
        // (quantity - (-n)), registrando una vendita che crea titoli dal nulla.
        if (!(qty > 0))
            throw new SQLException("Quantità non valida (" + qty + "): deve essere maggiore di zero.");
        if (qty > existQty + 0.00001)
            throw new SQLException("Quantità venduta (" + qty + ") superiore alla disponibile (" + existQty + ")");
        if (commission < 0)
            throw new SQLException("Commissione non valida (" + commission + "): non può essere negativa.");

        boolean isBond = "bond".equals((String)position.get("asset_type"));
        // Convenzione bond: il prezzo è una percentuale del nominale (99,5 = 99,5%).
        double gross  = r2(isBond ? qty * price    / 100.0 : qty * price);
        double carico = r2(isBond ? qty * avgPrice / 100.0 : qty * avgPrice);
        // La commissione riduce il ricavo invece di essere una spesa a sé: è il trattamento
        // fiscale corretto (abbatte la plusvalenza) ed evita di contarla due volte, visto che
        // all'acquisto è già dentro il carico.
        double netProceeds = r2(gross - commission);
        double gain        = r2(netProceeds - carico);
        // Sul conto arriva tutto il ricavo netto: l'imposta la banca la preleva dopo, per conto suo.
        double credited    = netProceeds;

        return inTx(() -> {
            var cat = queryOne("SELECT id FROM categories WHERE type='transfer' LIMIT 1");
            Integer catId = cat != null ? ((Number)cat.get("id")).intValue() : null;

            // La riga 'sell' è la madre: le altre le si appendono con parent_pt_id, così
            // annullare la vendita porta via tutto in un colpo.
            long sellPtId = execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                VALUES(?,?,?,?,?,?,?)
            """, portfolioId, "sell", qty, price, date, null, notes);

            // 1. Plus/minusvalenza realizzata, sul conto investimenti
            if (Math.abs(gain) > 0.005) {
                boolean isGain = gain > 0;
                int gainCatId = isGain
                    ? investCategoryId(SK_PLUSVALENZE,  CAT_PLUSVALENZE,  "income",  "💹", "#3fb950")
                    : investCategoryId(SK_MINUSVALENZE, CAT_MINUSVALENZE, "expense", "📉", "#f85149");
                long gainTxId = execute("""
                    INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                    VALUES(?,?,?,?,?,?,0)
                """, date, Math.abs(gain), isGain ? "income" : "expense", gainCatId, investAccountId,
                     (isGain ? "Plusvalenza " : "Minusvalenza ") + ticker);
                tagInvestment(gainTxId);
                execute("""
                    INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,parent_pt_id)
                    VALUES(?,?,?,?,?,?,?,?)
                """, portfolioId, "gain", 0, gain, date, gainTxId,
                     isGain ? "Plusvalenza" : "Minusvalenza", sellPtId);
            }

            // 2. Accredito sul conto di liquidità: il netto che arriva davvero
            if (credited > 0.005) {
                long txId = execute("""
                    INSERT INTO transactions(date,amount,type,category_id,account_id,to_account_id,description,reconciled)
                    VALUES(?,?,?,?,?,?,?,0)
                """, date, credited, "transfer", catId, investAccountId, toAccountId,
                    "Vendita " + ticker + " x" + qty);
                tagInvestment(txId);
                execute("UPDATE portfolio_transactions SET transaction_id=? WHERE id=?", txId, sellPtId);
            }

            execute("UPDATE portfolio SET quantity=? WHERE id=?", r4(existQty - qty), portfolioId);

            // 4. Commissione: sola riga di storico (è già scontata dal ricavo netto).
            // ⚠️ Le note devono restare esattamente "Commissione": total_sell_commissions in
            // getPortfolio e IS_COMMISSION_NOTE in portfolio.js riconoscono la riga da quel testo.
            if (commission > 0) {
                execute("""
                    INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes,commission,parent_pt_id)
                    VALUES(?,?,?,?,?,?,?,?,?)
                """, portfolioId, "expense", 0, commission, date, null, "Commissione", commission, sellPtId);
                execute("UPDATE portfolio SET total_commissions = total_commissions + ? WHERE id=?", commission, portfolioId);
            }

            logger.log("TITOLO VENDUTO", "ticker:" + ticker,
                       "quantita:" + qty, "prezzo:" + Giornale.amt(price),
                       "ricavo_lordo:" + Giornale.amt(gross),
                       "commissione:" + Giornale.amt(commission),
                       "carico:" + Giornale.amt(carico),
                       "plusvalenza:" + Giornale.amt(gain),
                       "accreditato:" + Giornale.amt(credited), "data:" + date);
            return queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        });
    }

    /**
     * Annulla un movimento di portafoglio (buy/sell/cedola/spesa): ripristina la quantità,
     * ricalcola il prezzo medio dai buy rimanenti, aggiusta le commissioni totali ed elimina
     * la transazione collegata. È l'inverso di buyStock/sellStock/registerCoupon.
     */
    public Map<String, Object> deletePortfolioTransaction(int ptId) throws SQLException {
        return inTx(() -> undoPortfolioTransaction(ptId));
    }

    /**
     * Nucleo dell'annullamento, da chiamare SEMPRE dentro una inTx.
     *
     * ⚠️ Non apre una transazione propria di proposito: {@link #deletePortfolioItem} lo richiama
     * in ciclo per svuotare un titolo, e inTx NON è rientrante (fa commit esplicito). Annidarla
     * committerebbe a metà la transazione del chiamante, lasciando il resto della cancellazione
     * in autocommit — cioè un titolo smontato per metà, senza errore visibile.
     *
     * Anche le validazioni stanno qui e non nel guscio pubblico: devono valere per entrambe le
     * strade, e una validazione dentro la transazione fa comunque rollback quando lancia.
     */
    private Map<String, Object> undoPortfolioTransaction(int ptId) throws SQLException {
        var pt = queryOne("SELECT * FROM portfolio_transactions WHERE id=?", ptId);
        if (pt == null) throw new SQLException("Operazione non trovata (id:" + ptId + ")");

        int portfolioId = ((Number)pt.get("portfolio_id")).intValue();
        String type     = (String)pt.get("type");
        double qty      = ((Number)pt.get("quantity")).doubleValue();
        double comm     = pt.get("commission") != null ? ((Number)pt.get("commission")).doubleValue() : 0.0;
        String ptNotes  = (String) pt.get("notes");
        String ptDate   = (String) pt.get("date");
        Object txIdObj  = pt.get("transaction_id");

        if ("buy".equals(type)) {
            var posQty = queryOne("SELECT quantity FROM portfolio WHERE id=?", portfolioId);
            if (posQty == null) throw new SQLException("Posizione non trovata");
            double curQty = ((Number)posQty.get("quantity")).doubleValue();
            if (r4(curQty - qty) < -0.00001)
                throw new SQLException("Impossibile annullare: la quantità risultante sarebbe negativa (" + r4(curQty - qty) + ")");

            // ⚠️ Annullare un acquisto ricalcola il prezzo medio dai buy rimanenti, ma le
            // plus/minusvalenze già registrate sono state calcolate sul carico di ALLORA e
            // nessuno le ricalcola: resterebbero a dichiarare un guadagno che non torna più coi
            // numeri della posizione, e il conto titoli non chiuderebbe a zero. Si annullano
            // prima le vendite — che è poi l'ordine in cui procede deletePortfolioItem, motivo
            // per cui la cancellazione a cascata non inciampa mai in questo rifiuto.
            var sells = queryOne("""
                SELECT COUNT(*) AS n FROM portfolio_transactions
                 WHERE portfolio_id=? AND type='sell' AND date>=?
            """, portfolioId, ptDate);
            long nSells = sells != null ? ((Number)sells.get("n")).longValue() : 0;
            if (nSells > 0)
                throw new SQLException("Ci sono " + nSells + " vendite in data pari o successiva a questo acquisto: "
                    + "annulla prima quelle. Altrimenti il prezzo medio verrebbe ricalcolato senza di loro, "
                    + "mentre le plusvalenze già registrate resterebbero quelle vecchie.");
        }

        // Una riga figlia (plusvalenza, imposta, commissione di vendita) non si annulla da sola:
        // toglierebbe una scrittura lasciando in piedi le altre, e il conto investimenti non
        // tornerebbe più a zero sulla posizione chiusa. Si annulla l'operazione madre.
        Object parentObj = pt.get("parent_pt_id");
        if (parentObj != null)
            throw new SQLException("Questo movimento fa parte di un'operazione più grande: "
                + "annulla la vendita (id:" + ((Number)parentObj).intValue() + "), non il singolo movimento.");

        var pos = queryOne("SELECT asset_type FROM portfolio WHERE id=?", portfolioId);
        boolean isBond = pos != null && "bond".equals(pos.get("asset_type"));

        if ("sell".equals(type)) {
            execute("UPDATE portfolio SET quantity = quantity + ? WHERE id=?", qty, portfolioId);
        } else if ("buy".equals(type)) {
            execute("UPDATE portfolio SET quantity = quantity - ? WHERE id=?", qty, portfolioId);
            // Ricalcola avg_price dai buy rimanenti includendo le commissioni:
            // Equity: avg = SUM(qty*price + commission) / SUM(qty)
            // Bond:   avg% = (SUM(qty*price) + SUM(commission)*100) / SUM(qty)
            var remaining = queryList(
                "SELECT quantity, price, COALESCE(commission,0) AS commission FROM portfolio_transactions WHERE portfolio_id=? AND type='buy' AND id!=?",
                portfolioId, ptId);
            if (!remaining.isEmpty()) {
                double tqty  = remaining.stream().mapToDouble(r -> ((Number)r.get("quantity")).doubleValue()).sum();
                double tCostNoComm = remaining.stream().mapToDouble(r ->
                    ((Number)r.get("quantity")).doubleValue() * ((Number)r.get("price")).doubleValue()).sum();
                double tComm = remaining.stream().mapToDouble(r ->
                    ((Number)r.get("commission")).doubleValue()).sum();
                double newAvg = 0.0;
                if (tqty > 0) {
                    newAvg = isBond
                        ? r4((tCostNoComm + tComm * 100.0) / tqty)
                        : r4((tCostNoComm + tComm) / tqty);
                }
                execute("UPDATE portfolio SET avg_price=? WHERE id=?", newAvg, portfolioId);
            } else {
                execute("UPDATE portfolio SET avg_price=0 WHERE id=?", portfolioId);
            }
            // Sottrai la commissione del buy eliminato dal totale
            if (comm > 0) {
                execute("UPDATE portfolio SET total_commissions = MAX(0, total_commissions - ?) WHERE id=?", comm, portfolioId);
            }
        } else if ("expense".equals(type) && "Commissione".equals(ptNotes) && comm > 0) {
            // Eliminazione di una commissione di vendita: sottrai dal totale
            execute("UPDATE portfolio SET total_commissions = MAX(0, total_commissions - ?) WHERE id=?", comm, portfolioId);
        }

        // Righe generate insieme a questa (plusvalenza, imposta, commissione di una vendita):
        // vanno via con lei, ognuna con la propria transazione. Il vincolo ON DELETE CASCADE
        // toglierebbe le righe ma NON le transazioni collegate, che resterebbero a muovere il
        // saldo di un conto per un'operazione che non esiste più: le cancello esplicitamente.
        var children = queryList("""
            SELECT id, transaction_id, COALESCE(commission,0) AS commission
            FROM portfolio_transactions WHERE parent_pt_id=?
        """, ptId);
        for (var ch : children) {
            Object cTx = ch.get("transaction_id");
            if (cTx != null) execute("DELETE FROM transactions WHERE id=?", ((Number)cTx).longValue());
            double cComm = ((Number)ch.get("commission")).doubleValue();
            // ⚠️ Solo se la riga madre non portava già la commissione: su un acquisto lo
            // stesso importo sta sia sulla riga 'buy' (dove serve a ricalcolare il prezzo
            // medio) sia sulla riga figlia di storico, e il ramo "buy" qui sopra l'ha già
            // scalato. Senza questa guardia total_commissions verrebbe ridotto due volte.
            if (cComm > 0 && comm <= 0)
                execute("UPDATE portfolio SET total_commissions = MAX(0, total_commissions - ?) WHERE id=?",
                        cComm, portfolioId);
        }
        if (!children.isEmpty())
            execute("DELETE FROM portfolio_transactions WHERE parent_pt_id=?", ptId);

        if (txIdObj != null) {
            long txId = ((Number)txIdObj).longValue();
            execute("DELETE FROM transactions WHERE id=?", txId);
        }

        execute("DELETE FROM portfolio_transactions WHERE id=?", ptId);

        var pos2 = queryOne("SELECT ticker FROM portfolio WHERE id=?", portfolioId);
        String ticker = pos2 != null ? (String)pos2.get("ticker") : "?";
        logger.log("OPERAZIONE PORTFOLIO ANNULLATA", "pt_id:" + ptId, "tipo:" + type, "ticker:" + ticker);
        return Map.of("ok", true, "portfolio_id", portfolioId);
    }

    /**
     * Aggiorna solo il prezzo corrente di mercato di una posizione.
     *
     * <p>⚠️ Annotata con {@code logSistema} e non con {@code log}: la riga di cronologia va
     * scritta in italiano — senza annotazione mostrerebbe {@code updateStockPrice} — ma un
     * prezzo di mercato non è un fatto contabile e non deve far scattare il backup alla
     * chiusura. Vedi {@link Giornale#logSistema}.</p>
     */
    public Map<String, Object> updateStockPrice(int id, double price) throws SQLException {
        execute("UPDATE portfolio SET current_price=? WHERE id=?", r4(price), id);
        Map<String, Object> pos = queryOne("SELECT * FROM portfolio WHERE id=?", id);
        if (pos != null)
            logger.logSistema("PREZZO AGGIORNATO",
                    "ticker:" + pos.get("ticker"), "prezzo:" + r4(price));
        return pos;
    }

    /** Modifica una posizione esistente (tutto tranne ticker). */
    public Map<String, Object> updatePortfolioItem(JsonObject p) throws SQLException {
        int    id            = p.get("id").getAsInt();
        String name          = p.get("name").getAsString();
        int    accountId     = p.get("account_id").getAsInt();
        double quantity      = p.get("quantity").getAsDouble();
        double avgPrice      = r4(p.get("avg_price").getAsDouble());
        double curPrice      = r4(p.has("current_price") && !p.get("current_price").isJsonNull()
                               ? p.get("current_price").getAsDouble() : avgPrice);
        double totalComm     = r2(p.has("total_commissions") && !p.get("total_commissions").isJsonNull()
                               ? p.get("total_commissions").getAsDouble() : 0.0);
        String assetType     = p.has("asset_type") && !p.get("asset_type").isJsonNull()
                               ? p.get("asset_type").getAsString() : "equity";
        String maturityDate  = p.has("maturity_date") && !p.get("maturity_date").isJsonNull()
                               ? p.get("maturity_date").getAsString() : null;
        double couponRate    = p.has("coupon_rate") && !p.get("coupon_rate").isJsonNull()
                               ? p.get("coupon_rate").getAsDouble() : 0.0;
        String couponFreq    = p.has("coupon_frequency") && !p.get("coupon_frequency").isJsonNull()
                               ? p.get("coupon_frequency").getAsString() : null;
        double couponTax     = p.has("coupon_tax") && !p.get("coupon_tax").isJsonNull()
                               ? p.get("coupon_tax").getAsDouble() : DEFAULT_COUPON_TAX;
        String notes         = p.has("notes") && !p.get("notes").isJsonNull()
                               ? p.get("notes").getAsString() : null;
        String country       = p.has("country") && !p.get("country").isJsonNull()
                               ? p.get("country").getAsString() : null;
        execute("""
            UPDATE portfolio SET
                name=?, account_id=?, quantity=?, avg_price=?, current_price=?,
                total_commissions=?, asset_type=?, maturity_date=?,
                coupon_rate=?, coupon_frequency=?, coupon_tax=?, notes=?, country=?
            WHERE id=?
        """, name, accountId, quantity, avgPrice, curPrice,
             totalComm, assetType, maturityDate, couponRate, couponFreq, couponTax, notes, country, id);
        logger.log("PORTAFOGLIO MODIFICATO", "id:" + id, "nome:" + name,
                   "quantita:" + quantity, "prezzo_medio:" + Giornale.amt(avgPrice));
        return queryOne("SELECT * FROM portfolio WHERE id=?", id);
    }

    /**
     * Registra l'imposta sul capital gain addebitata dalla banca, come uscita collegata al titolo.
     *
     * Sta fuori dalla vendita di proposito: l'addebito arriva settimane dopo, spesso cumulato su
     * più operazioni, e con una data sua. Metterlo nella vendita significherebbe scrivere un'uscita
     * in un giorno in cui non è successo niente.
     *
     * ⚠️ Funziona anche su posizioni con quantità 0: è anzi il caso normale, perché l'imposta
     * arriva quando il titolo è già stato venduto per intero. Per questo qui non c'è nessun
     * controllo sulla quantità.
     */
    public Map<String, Object> registerPortfolioTax(JsonObject p) throws SQLException {
        int portfolioId = p.get("portfolio_id").getAsInt();
        int accountId   = p.get("account_id").getAsInt();
        double amount   = r2(p.get("amount").getAsDouble());
        String date     = p.get("date").getAsString();
        String notes    = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;

        if (!(amount > 0))
            throw new SQLException("Importo non valido (" + amount + "): deve essere maggiore di zero.");
        var pos = queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        if (pos == null) throw new SQLException("Posizione non trovata");
        String ticker = (String)pos.get("ticker");

        return inTx(() -> {
            int catId = investCategoryId(SK_IMPOSTE, CAT_IMPOSTE, "expense", "🧾", "#6a57ff");
            String desc = notes != null ? notes : "Imposta capital gain " + ticker;
            long txId = execute("""
                INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                VALUES(?,?,?,?,?,?,0)
            """, date, amount, "expense", catId, accountId, desc);

            // parent_pt_id resta NULL: è un movimento autonomo, non figlio di una vendita, e si
            // annulla per conto suo (la vendita a cui si riferisce può essere di mesi prima).
            execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                VALUES(?,?,?,?,?,?,?)
            """, portfolioId, "tax", 0, amount, date, txId, notes != null ? notes : "Imposta capital gain");

            tagInvestment(txId);

            logger.log("IMPOSTA CAPITAL GAIN REGISTRATA", "ticker:" + ticker,
                       "importo:" + Giornale.amt(amount), "data:" + date, "note:" + Giornale.s(notes));
            return Map.of("ok", true, "transaction_id", txId);
        });
    }

    /** Registra il pagamento di una cedola come transazione income. */
    public Map<String, Object> registerCoupon(JsonObject p) throws SQLException {
        int portfolioId = p.get("portfolio_id").getAsInt();
        int accountId   = p.get("account_id").getAsInt();
        double amount   = r2(p.get("amount").getAsDouble());
        String date     = p.get("date").getAsString();
        String notes    = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;

        // Stessa validazione di buyStock e registerPortfolioTax: un importo 0 o negativo qui
        // scriverebbe un'entrata che toglie soldi dal conto, e nello storico del titolo una
        // cedola incassata al contrario. Lato JS il controllo c'era già, ma non è l'unica via
        // d'ingresso: il Bridge risponde anche alle chiamate HTTP dalla LAN.
        if (!(amount > 0))
            throw new SQLException("Importo non valido (" + amount + "): deve essere maggiore di zero.");
        var pos = queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        if (pos == null) throw new SQLException("Posizione non trovata");
        String ticker = (String)pos.get("ticker");

        return inTx(() -> {
            Integer catId = couponCategoryId();

            String desc = notes != null ? notes : "Cedola " + ticker;
            long txId = execute("""
                INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                VALUES(?,?,?,?,?,?,0)
            """, date, amount, "income", catId, accountId, desc);

            execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                VALUES(?,?,?,?,?,?,?)
            """, portfolioId, "coupon", 0, amount, date, txId, notes);

            tagInvestment(txId);

            logger.log("CEDOLA REGISTRATA", "ticker:" + ticker,
                       "importo:" + Giornale.amt(amount), "data:" + date,
                       "note:" + Giornale.s(notes));
            return Map.of("ok", true, "transaction_id", txId);
        });
    }

    /** Registra un dividendo come transazione income (importo netto) + movimento "dividend". */
    public Map<String, Object> registerDividend(JsonObject p) throws SQLException {
        int portfolioId = p.get("portfolio_id").getAsInt();
        int accountId   = p.get("account_id").getAsInt();
        double amount   = r2(p.get("amount").getAsDouble());  // netto accreditato
        String date     = p.get("date").getAsString();
        String notes    = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;

        if (!(amount > 0))
            throw new SQLException("Importo non valido (" + amount + "): deve essere maggiore di zero.");
        var pos = queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        if (pos == null) throw new SQLException("Posizione non trovata");
        String ticker = (String)pos.get("ticker");

        return inTx(() -> {
            Integer catId = couponCategoryId();

            String desc = notes != null ? notes : "Dividendo " + ticker;
            long txId = execute("""
                INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                VALUES(?,?,?,?,?,?,0)
            """, date, amount, "income", catId, accountId, desc);

            execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                VALUES(?,?,?,?,?,?,?)
            """, portfolioId, "dividend", 0, amount, date, txId, notes);

            tagInvestment(txId);

            logger.log("DIVIDENDO REGISTRATO", "ticker:" + ticker,
                       "importo:" + Giornale.amt(amount), "data:" + date,
                       "note:" + Giornale.s(notes));
            return Map.of("ok", true, "transaction_id", txId);
        });
    }

    /**
     * Registra una spesa generica legata a un titolo (es. bollo, Tobin tax, ritenuta) come
     * transazione expense.
     *
     * ⚠️ La categoria è quella che sceglie l'utente, e basta. Il modale offre esplicitamente
     * "— Nessuna —": se sceglie quella, la transazione resta senza categoria. Prima invece si
     * cercava una categoria di spesa col nome che assomigliasse a "investimenti", e in mancanza
     * si prendeva la PRIMA categoria di spesa per id — cioè scegliendo "nessuna" la spesa
     * finiva in una categoria a caso, che da quel momento mostrava nei report un importo mai
     * registrato lì. Un'euristica per nome nel percorso quotidiano per giunta, la cosa che la
     * v25 ha tolto proprio perché cambia risposta nel tempo (vedi "Titoli" in CLAUDE.md).
     * Una transazione senza categoria si vede e si corregge; una nella categoria sbagliata no.
     */
    public Map<String, Object> registerPortfolioExpense(JsonObject p) throws SQLException {
        int portfolioId = p.get("portfolio_id").getAsInt();
        int accountId   = p.get("account_id").getAsInt();
        double amount   = r2(p.get("amount").getAsDouble());
        String date     = p.get("date").getAsString();
        String label    = p.has("label") && !p.get("label").isJsonNull() ? p.get("label").getAsString() : "Spesa";
        String notes    = p.has("notes") && !p.get("notes").isJsonNull() ? p.get("notes").getAsString() : null;

        if (!(amount > 0))
            throw new SQLException("Importo non valido (" + amount + "): deve essere maggiore di zero.");
        var pos = queryOne("SELECT * FROM portfolio WHERE id=?", portfolioId);
        if (pos == null) throw new SQLException("Posizione non trovata");
        String ticker = (String)pos.get("ticker");

        Integer catId = p.has("category_id") && !p.get("category_id").isJsonNull()
                ? p.get("category_id").getAsInt() : null;

        return inTx(() -> {
            String desc = notes != null ? notes : label + " " + ticker;
            long txId = execute("""
                INSERT INTO transactions(date,amount,type,category_id,account_id,description,reconciled)
                VALUES(?,?,?,?,?,?,0)
            """, date, amount, "expense", catId, accountId, desc);

            execute("""
                INSERT INTO portfolio_transactions(portfolio_id,type,quantity,price,date,transaction_id,notes)
                VALUES(?,?,?,?,?,?,?)
            """, portfolioId, "expense", 0, amount, date, txId, notes != null ? notes : label);

            tagInvestment(txId);

            // La categoria finisce nel log: adesso può legittimamente non esserci, e senza
            // scriverlo qui una spesa senza categoria sembrerebbe una dimenticanza dell'app.
            var cat = catId != null ? queryOne("SELECT name FROM categories WHERE id=?", catId) : null;
            logger.log("SPESA PORTFOLIO REGISTRATA", "ticker:" + ticker,
                       "label:" + Giornale.s(label), "importo:" + Giornale.amt(amount), "data:" + date,
                       "categoria:" + (cat != null ? Giornale.s(cat.get("name")) : "nessuna (scelta dall'utente)"));
            return Map.of("ok", true, "transaction_id", txId);
        });
    }

    /**
     * Elimina un titolo e TUTTO ciò che ha prodotto: operazioni di portafoglio e transazioni.
     *
     * ⚠️ Fino alla 1.25.15 cancellava la sola scheda: le `portfolio_transactions` cadevano in
     * cascata via FK e le transazioni restavano, per la ragione — giusta — che sono movimenti di
     * denaro veri. Il difetto stava altrove: sparendo le righe di storico spariva anche l'UNICO
     * legame fra transazione e titolo, quindi quei bonifici restavano nei conti senza che niente
     * dicesse più a cosa si riferivano, e senza nemmeno le protezioni di deleteTransaction (che
     * riconoscono le righe di portafoglio proprio interrogando portfolio_transactions).
     *
     * Ora l'eliminazione è un annullamento in blocco: si ripercorrono le operazioni MADRI dalla
     * più recente alla più vecchia richiamando {@link #undoPortfolioTransaction}, cioè la stessa
     * identica logica dell'annullamento singolo — quantità, prezzo medio, commissioni, righe
     * figlie e transazioni collegate. Alla fine non resta niente di orfano e i saldi tornano
     * dov'erano prima del primo acquisto.
     *
     * L'ordine (data DESC, id DESC) non è cosmetico: annullare un acquisto con vendite
     * successive è vietato, e togliendo prima le vendite quel rifiuto non scatta mai.
     *
     * Tutto sotto un'unica inTx: o sparisce l'intero titolo o non cambia nulla. È il motivo per
     * cui il ciclo chiama il nucleo e non il metodo pubblico (che aprirebbe una inTx annidata).
     */
    public Map<String, Object> deletePortfolioItem(int id) throws SQLException {
        return inTx(() -> {
            Map<String, Object> old = queryOne("SELECT ticker, name FROM portfolio WHERE id=?", id);
            if (old == null) throw new SQLException("Posizione non trovata (id:" + id + ")");

            // Fotografia PRIMA: dopo la cancellazione non è più ricostruibile, e serve al log.
            var linked = queryList("""
                SELECT t.type AS tx_type, COUNT(*) AS n, COALESCE(SUM(t.amount),0) AS tot
                  FROM portfolio_transactions pt
                  JOIN transactions t ON t.id = pt.transaction_id
                 WHERE pt.portfolio_id = ?
                 GROUP BY t.type
            """, id);
            long txCount = 0;
            StringBuilder detail = new StringBuilder();
            for (var row : linked) {
                long n = ((Number) row.get("n")).longValue();
                txCount += n;
                if (detail.length() > 0) detail.append(", ");
                detail.append(row.get("tx_type")).append(":").append(n)
                      .append(" (").append(Giornale.amt(row.get("tot"))).append(")");
            }

            var mothers = queryList("""
                SELECT id FROM portfolio_transactions
                 WHERE portfolio_id=? AND parent_pt_id IS NULL
                 ORDER BY date DESC, id DESC
            """, id);
            for (var m : mothers) undoPortfolioTransaction(((Number) m.get("id")).intValue());

            // Difesa in profondità: dopo il ciclo non dovrebbe restare NIENTE con una transazione
            // attaccata. Se restasse (una riga senza madre nata da una versione futura), la
            // cascata della DELETE qui sotto porterebbe via la riga ma non la transazione, cioè
            // esattamente l'orfana che questo metodo esiste per non lasciare.
            var leftovers = queryList(
                "SELECT transaction_id FROM portfolio_transactions WHERE portfolio_id=? AND transaction_id IS NOT NULL", id);
            for (var l : leftovers)
                execute("DELETE FROM transactions WHERE id=?", ((Number) l.get("transaction_id")).longValue());

            execute("DELETE FROM portfolio WHERE id=?", id);
            touchSyncMeta();
            logger.log("TITOLO ELIMINATO", "id:" + id,
                       "ticker:" + Giornale.s(old.get("ticker")),
                       "nome:" + Giornale.s(old.get("name")),
                       "operazioni-annullate:" + mothers.size(),
                       "transazioni-eliminate:" + txCount,
                       "residui-ripuliti:" + leftovers.size(),
                       "dettaglio:" + (detail.length() > 0 ? detail.toString() : "-"));
            return Map.of("id", id, "deleted", true,
                          "operations_undone", mothers.size(),
                          "transactions_deleted", txCount,
                          "leftovers_cleaned", leftovers.size(),
                          "detail", detail.toString());
        });
    }

    /**
     * Anteprima di cosa porterà via {@link #deletePortfolioItem}. SOLA LETTURA.
     *
     * Esiste perché l'eliminazione è irreversibile e muove i saldi: prima di confermare si deve
     * poter leggere l'elenco esatto delle transazioni che spariranno e di quanto si sposterà
     * ogni conto — non una frase generica su "le transazioni collegate".
     */
    public Map<String, Object> getPortfolioDeletionPreview(int id) throws SQLException {
        var pos = queryOne("SELECT ticker, name, quantity FROM portfolio WHERE id=?", id);
        if (pos == null) throw new SQLException("Posizione non trovata (id:" + id + ")");

        var ops = queryOne(
            "SELECT COUNT(*) AS n FROM portfolio_transactions WHERE portfolio_id=? AND parent_pt_id IS NULL", id);

        var txs = queryList("""
            SELECT t.id, t.date, t.type, t.amount, t.description,
                   a_from.name AS from_account, a_to.name AS to_account
              FROM portfolio_transactions pt
              JOIN transactions t       ON t.id      = pt.transaction_id
              LEFT JOIN accounts a_from ON a_from.id = t.account_id
              LEFT JOIN accounts a_to   ON a_to.id   = t.to_account_id
             WHERE pt.portfolio_id = ?
             ORDER BY t.date, t.id
        """, id);

        // Effetto sui saldi, col segno del RIPRISTINO: eliminare un'uscita fa risalire il conto,
        // eliminare un'entrata lo fa scendere. Un giroconto tocca due conti in versi opposti,
        // da cui la UNION ALL sul conto di destinazione.
        // ⚠️ Il conto investimenti fa eccezione e il tipo viene esposto apposta: il suo saldo non
        // deriva dalle transazioni ma dal valore di mercato delle posizioni (vedi getAccounts),
        // quindi lì il numero non è un delta ma sparisce insieme al titolo.
        var effects = queryList("""
            SELECT nome, tipo, ROUND(SUM(delta), 2) AS delta FROM (
                SELECT a.name AS nome, a.type AS tipo,
                       CASE t.type WHEN 'income' THEN -t.amount ELSE t.amount END AS delta
                  FROM portfolio_transactions pt
                  JOIN transactions t ON t.id = pt.transaction_id
                  JOIN accounts a     ON a.id = t.account_id
                 WHERE pt.portfolio_id = ?
                UNION ALL
                SELECT a.name AS nome, a.type AS tipo, -t.amount AS delta
                  FROM portfolio_transactions pt
                  JOIN transactions t ON t.id = pt.transaction_id
                  JOIN accounts a     ON a.id = t.to_account_id
                 WHERE pt.portfolio_id = ? AND t.type = 'transfer'
            ) GROUP BY nome, tipo ORDER BY nome
        """, id, id);

        Map<String, Object> out = new java.util.HashMap<>();
        out.put("ticker",       pos.get("ticker"));
        out.put("name",         pos.get("name"));
        out.put("quantity",     pos.get("quantity"));
        out.put("operations",   ops != null ? ops.get("n") : 0);
        out.put("transactions", txs);
        out.put("effects",      effects);
        return out;
    }

    // ─── Log ──────────────────────────────────────────────────────────────────

    /** Espone il giornale per uso esterno (es. Bridge). */
    public Giornale getLogger() { return logger; }

    // ⚠️ Il file di testo `<db>.log` non lo tocca più nessuno: non si scrive (dalla 1.26.0),
    // non si pota (getLogInfo/purgeLog/purgeSystemLog sono spariti con lei) e non si legge
    // più (l'Archivio in Cronologia è stato tolto). Resta sul disco dei database vecchi, e
    // lo cancella l'utente se vuole: l'app non cancella file suoi.
    // La potatura del giornale vero è un'altra cosa e arriva col momento di manutenzione.

    // ─── Allegati ─────────────────────────────────────────────────────────────

    /** Salva il nome file (relativo alla cartella allegati) su una transazione. */
    public void setAttachment(int txId, String relativePath) throws SQLException {
        execute("UPDATE transactions SET attachment_path=? WHERE id=?", relativePath, txId);
        touchSyncMeta();
    }

    /** Rimuove il riferimento all'allegato da una transazione (non cancella il file). */
    public void removeAttachment(int txId) throws SQLException {
        execute("UPDATE transactions SET attachment_path=NULL WHERE id=?", txId);
        touchSyncMeta();
    }

    // ─── Statistiche ──────────────────────────────────────────────────────────

    /** Statistiche dashboard per un anno: entrate/uscite/netto, conteggio transazioni e patrimonio totale. */
    public Map<String, Object> getDashboardStats(int year) throws SQLException {
        // Il filtro excluded_from_budget deve guardare gli SPLIT quando ci sono: in una
        // transazione suddivisa `category_id` è NULL, quindi il vecchio predicato su
        // t.category_id era sempre vero e l'INTERO importo entrava nei totali anche se tutte
        // le sue voci stavano su categorie escluse. Stesso schema già usato da
        // getCategoryChartData/getBudgetYear: righe non suddivise + righe split, così la
        // dashboard e il grafico a torta non possono più divergere.
        // transaction_count conta le TRANSAZIONI (non le righe split), quindi si calcola a parte.
        Map<String,Object> yearly = queryOne("""
            WITH cat_amounts AS (
                SELECT t.type, t.amount FROM transactions t
                WHERE NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date < ?
                UNION ALL
                SELECT t.type, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date < ?
            )
            SELECT COALESCE(SUM(CASE WHEN type='income'  THEN amount ELSE 0 END),0) AS income,
                   COALESCE(SUM(CASE WHEN type='expense' THEN amount ELSE 0 END),0) AS expenses,
                   (SELECT COUNT(*) FROM transactions t2
                     WHERE t2.date >= ? AND t2.date < ?
                       AND (EXISTS (SELECT 1 FROM transaction_splits ts2 WHERE ts2.transaction_id = t2.id)
                            OR """ + countsInBudget("t2.category_id") + """
                           )
                   ) AS transaction_count
            FROM cat_amounts
        """, yearStart(year), yearEnd(year), yearStart(year), yearEnd(year),
             yearStart(year), yearEnd(year));
        Map<String,Object> balance = queryOne("""
            SELECT COALESCE(SUM(CASE
                WHEN a.type = 'investment' THEN
                    COALESCE((SELECT SUM(""" + SQL_POSITION_MARKET_VALUE + """
                              ) FROM portfolio p WHERE p.account_id = a.id), 0)
                ELSE
                    a.initial_balance + COALESCE((
                        SELECT SUM(CASE WHEN t.type='income'                             THEN  t.amount
                                        WHEN t.type='expense'                            THEN -t.amount
                                        WHEN t.type='transfer' AND t.account_id    = a.id THEN -t.amount
                                        WHEN t.type='transfer' AND t.to_account_id = a.id THEN  t.amount
                                        ELSE 0 END)
                        FROM transactions t WHERE t.account_id = a.id OR t.to_account_id = a.id
                    ), 0)
                END), 0) AS total,
                COALESCE(SUM(CASE WHEN a.type='investment' THEN
                    COALESCE((SELECT SUM(CASE WHEN p.asset_type='bond' THEN p.quantity ELSE 0 END)
                              FROM portfolio p WHERE p.account_id = a.id), 0)
                    ELSE 0 END), 0) AS bond_nominal_total,
                COALESCE(SUM(CASE WHEN a.type='investment' THEN
                    COALESCE((SELECT SUM(CASE WHEN p.asset_type='bond'
                              THEN p.quantity * COALESCE(NULLIF(p.current_price,0), p.avg_price) / 100.0
                              ELSE 0 END)
                              FROM portfolio p WHERE p.account_id = a.id), 0)
                    ELSE 0 END), 0) AS bond_market_total,
                COALESCE(SUM(CASE WHEN a.type='investment' THEN
                    COALESCE((SELECT SUM(""" + SQL_POSITION_MARKET_VALUE + """
                              ) FROM portfolio p WHERE p.account_id = a.id), 0)
                    ELSE 0 END), 0) AS invest_market_total
            FROM accounts a
        """);
        double inc  = yearly != null ? ((Number)yearly.get("income")).doubleValue()   : 0;
        double exp  = yearly != null ? ((Number)yearly.get("expenses")).doubleValue() : 0;
        double bal  = balance != null ? ((Number)balance.get("total")).doubleValue()  : 0;
        double bondNom = balance != null && balance.get("bond_nominal_total") != null
                ? ((Number)balance.get("bond_nominal_total")).doubleValue() : 0;
        double bondMkt = balance != null && balance.get("bond_market_total") != null
                ? ((Number)balance.get("bond_market_total")).doubleValue() : 0;
        double investMkt = balance != null && balance.get("invest_market_total") != null
                ? ((Number)balance.get("invest_market_total")).doubleValue() : 0;
        int    cnt  = yearly != null ? ((Number)yearly.get("transaction_count")).intValue() : 0;
        return Map.of("income",inc,"expenses",exp,"balance",bal,
                      "bond_nominal_total",bondNom,"bond_market_total",bondMkt,
                      "invest_market_total",investMkt,
                      "net",inc-exp,"transaction_count",cnt);
    }

    /** Somma income/expenses in un range di date inclusivo. Per confronti day-exact YTD. */
    public Map<String, Object> getStatsByDateRange(String dateFrom, String dateTo) throws SQLException {
        // Split gestiti come in getDashboardStats: senza, una transazione suddivisa
        // (category_id NULL) entrava per intero anche con tutte le voci su categorie escluse.
        Map<String,Object> r = queryOne("""
            WITH cat_amounts AS (
                SELECT t.type, t.amount FROM transactions t
                WHERE NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date <= ?
                UNION ALL
                SELECT t.type, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date <= ?
            )
            SELECT COALESCE(SUM(CASE WHEN type='income'  THEN amount ELSE 0 END),0) AS income,
                   COALESCE(SUM(CASE WHEN type='expense' THEN amount ELSE 0 END),0) AS expenses
            FROM cat_amounts
        """, dateFrom, dateTo, dateFrom, dateTo);
        double inc = r != null ? ((Number)r.get("income")).doubleValue()   : 0;
        double exp = r != null ? ((Number)r.get("expenses")).doubleValue() : 0;
        return Map.of("income", inc, "expenses", exp, "net", inc - exp);
    }

    /** Entrate/uscite per mese di un anno (grafico a barre dashboard). */
    public List<Map<String, Object>> getMonthlyChartData(int year) throws SQLException {
        // Split gestiti come in getDashboardStats: la data resta quella della TRANSAZIONE
        // (le righe split non ne hanno una propria), quindi il raggruppamento per mese non cambia.
        return queryList("""
            WITH cat_amounts AS (
                SELECT t.date, t.type, t.amount FROM transactions t
                WHERE NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('income','expense')
                UNION ALL
                SELECT t.date, t.type, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type IN ('income','expense')
            )
            SELECT CAST(strftime('%m',date) AS INTEGER) AS month,
                SUM(CASE WHEN type='income'  THEN amount ELSE 0 END) AS income,
                SUM(CASE WHEN type='expense' THEN amount ELSE 0 END) AS expenses
            FROM cat_amounts
            GROUP BY strftime('%m',date) ORDER BY month
        """, yearStart(year), yearEnd(year), yearStart(year), yearEnd(year));
    }

    /** Totale per categoria (income o expense) in un anno, split inclusi (grafico a torta). */
    public List<Map<String, Object>> getCategoryChartData(int year, String type) throws SQLException {
        return queryList("""
            WITH cat_amounts AS (
                SELECT t.category_id, t.amount FROM transactions t
                WHERE t.category_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND """ + countsInBudget("t.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type=?
                UNION ALL
                SELECT ts.category_id, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE """ + countsInBudget("ts.category_id") + """
                  AND t.date >= ? AND t.date < ? AND t.type=?
            )
            SELECT c.name, p.name AS parent_name, c.color, c.icon, SUM(ca.amount) AS total
            FROM cat_amounts ca JOIN categories c ON ca.category_id = c.id
            LEFT JOIN categories p ON c.parent_id = p.id
            GROUP BY ca.category_id ORDER BY total DESC
        """, yearStart(year), yearEnd(year), type, yearStart(year), yearEnd(year), type);
    }

    // ─── Manutenzione DB ────────────────────────────────────────────────────────

    /** Esegue un'operazione che richiede accesso esclusivo al file DB (es. VACUUM).
     *  Chiude la connessione principale, esegue l'operazione, poi la riapre. */
    @FunctionalInterface
    private interface DbOp { void run(Connection c) throws SQLException; }

    private void withExclusiveAccess(DbOp op) throws SQLException {
        lockScrittura.lock();   // come backup(): il lock prima del monitor, mai il contrario
        try {
            withExclusiveAccessInterno(op);
        } finally {
            lockScrittura.unlock();
        }
    }

    private synchronized void withExclusiveAccessInterno(DbOp op) throws SQLException {
        // Sospendi l'auto-release: il file va tenuto sotto il nostro controllo per tutta
        // l'operazione esclusiva, senza che il timer chiuda/riapra conn a metà.
        suspendAutoRelease();
        try {
            close();
            try (Connection plain = DriverManager.getConnection("jdbc:sqlite:" + currentDbPath)) {
                op.run(plain);
            } finally {
                conn = openConnection(currentDbPath);
            }
        } finally {
            resumeAutoRelease();
        }
    }

    /**
     * Pota il giornale e compatta il file se serve: il secondo e il terzo passo del momento di
     * manutenzione (le regole e l'ordine stanno in {@link Manutenzione}, qui c'è il come).
     *
     * <p>I due passi stanno insieme perché vogliono la stessa cosa: il file <b>fuori da ogni
     * transazione</b>. Girano quindi sulla connessione esclusiva di
     * {@link #withExclusiveAccess}, non attraverso {@code execute()} — che aprirebbe
     * l'operazione della richiesta in corso e lascerebbe una transazione aperta sotto il
     * {@code VACUUM}, che non può girarci dentro.</p>
     *
     * <p>⚠️ <b>La potatura non passa dal giornale, ed è corretto così.</b> {@code op_log} e
     * {@code change_log} non sono tabelle journalate: cancellarne righe non produce altre
     * righe, quindi la manutenzione non lascia traccia in cronologia — che è quello che
     * vogliamo (vedi {@link Manutenzione}).</p>
     *
     * ⚠️ <b>Qui {@code 0} significa «taglia tutto fino a adesso», non «nessun limite».</b> È il
     * contrario di cosa vuol dire {@code journal.retention_days} nelle impostazioni, dove
     * {@code 0} = non potare mai. La traduzione fra i due sta in {@link Manutenzione}, che passa
     * <b>{@code -1}</b> quando non si deve potare: un numero di giorni è una finestra, e non
     * esiste una finestra che significhi «infinito». Confondere i due valori qui dentro
     * cancellerebbe tutta la cronologia proprio a chi ha chiesto di non perderne mai.
     *
     * @param giorni        giorni da conservare; <b>{@code -1} = non potare</b>, {@code 0} = tutto
     * @param sogliaVacuum  quota di pagine libere oltre la quale compattare
     */
    Map<String, Object> potaECompatta(int giorni, double sogliaVacuum) throws SQLException {
        long[] potate = {0};
        boolean[] compattato = {false};
        long prima = dimensioneFile();

        withExclusiveAccess(c -> {
            try (Statement st = c.createStatement()) {
                // ⚠️ La connessione esclusiva è una `DriverManager.getConnection` nuda: le
                // foreign key NON sono attive di default (le accende openConnection, che qui
                // non passa). Senza, la DELETE su op_log lascerebbe tutte le righe di
                // change_log orfane — il giornale peserebbe uguale e i dati per annullare
                // sarebbero appesi a operazioni che non esistono più.
                st.execute("PRAGMA foreign_keys=ON");

                if (giorni >= 0) {
                    // `ts` è scritto con l'ora locale, quindi anche il taglio va in locale:
                    // con 'now' puro si poterebbe un'ora o due di troppo (o di meno).
                    String taglio = "datetime('now','localtime','-" + giorni + " days')";
                    try (ResultSet rs = st.executeQuery(
                            "SELECT COUNT(*) FROM op_log WHERE ts < " + taglio)) {
                        potate[0] = rs.next() ? rs.getLong(1) : 0;
                    }
                    // ⚠️ Una DELETE che non tocca niente è comunque una transazione, cioè un
                    // upload OneDrive del file intero a ogni chiusura dell'app. Si esegue solo
                    // se c'è davvero qualcosa da togliere: stessa economia di ensureSystemTags.
                    if (potate[0] > 0) st.executeUpdate("DELETE FROM op_log WHERE ts < " + taglio);
                }

                long pagine = 0, libere = 0;
                try (ResultSet rs = st.executeQuery("PRAGMA page_count")) {
                    if (rs.next()) pagine = rs.getLong(1);
                }
                try (ResultSet rs = st.executeQuery("PRAGMA freelist_count")) {
                    if (rs.next()) libere = rs.getLong(1);
                }
                if (pagine > 0 && (double) libere / pagine > sogliaVacuum) {
                    st.execute("VACUUM");
                    compattato[0] = true;
                }
            }
        });

        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("operazioni_potate", potate[0]);
        out.put("compattato",        compattato[0]);
        out.put("byte_prima",        prima);
        out.put("byte_dopo",         dimensioneFile());
        return out;
    }

    private long dimensioneFile() {
        try { return Files.exists(Path.of(currentDbPath)) ? Files.size(Path.of(currentDbPath)) : 0; }
        catch (IOException e) { return 0; }
    }

    /** Il momento unico di backup e manutenzione. La regola sta in {@link Manutenzione}. */
    public Map<String, Object> manutenzione(boolean manuale) {
        return new Manutenzione(this).esegui(manuale);
    }

    /** Potatura a mano: conserva gli ultimi {@code giorni} giorni di cronologia, backup compreso.
     *  Vedi {@link Manutenzione#pota(int)}. */
    public Map<String, Object> potaCronologia(int giorni) {
        return new Manutenzione(this).pota(giorni);
    }

    /** Svecchiamento con il backup obbligatorio che lo precede: vedi {@link Manutenzione#svecchia}. */
    public Map<String, Object> svecchiaTransazioni(List<Integer> ids) throws SQLException {
        return new Manutenzione(this).svecchia(ids);
    }

    /** Info diagnostiche sul DB: dimensione file, pagine, spazio libero, conteggi, versione schema. */
    public Map<String, Object> dbGetInfo() throws SQLException, IOException {
        long fileSize = Files.exists(Path.of(currentDbPath)) ? Files.size(Path.of(currentDbPath)) : 0;
        var pageCount = queryOne("PRAGMA page_count");
        var pageSize  = queryOne("PRAGMA page_size");
        var freePages = queryOne("PRAGMA freelist_count");
        // Null-guard sui PRAGMA (coerente con i conteggi sotto): dbGetInfo è la diagnostica che
        // si apre proprio quando il DB è malato — un PRAGMA che non torna righe non deve
        // trasformarsi in un NPE che nasconde lo stato reale del database.
        long pc = pageCount != null ? ((Number) pageCount.get("page_count")).longValue() : 0;
        long ps = pageSize  != null ? ((Number) pageSize.get("page_size")).longValue()   : 0;
        long fp = freePages != null ? ((Number) freePages.get("freelist_count")).longValue() : 0;
        var txCount   = queryOne("SELECT COUNT(*) AS n FROM transactions");
        var accCount  = queryOne("SELECT COUNT(*) AS n FROM accounts");
        var svRow     = queryOne("SELECT version FROM schema_version");
        int txN  = txCount != null ? ((Number) txCount.get("n")).intValue()  : 0;
        int accN = accCount != null ? ((Number) accCount.get("n")).intValue() : 0;
        int sv   = svRow   != null ? ((Number) svRow.get("version")).intValue() : 0;
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("file_size",      fileSize);

        result.put("page_count",     pc);
        result.put("page_size",      ps);
        result.put("free_pages",     fp);
        result.put("free_bytes",     fp * ps);
        result.put("tx_count",       txN);
        result.put("acc_count",      accN);
        result.put("schema_version", sv);
        result.put("schema_latest",  SCHEMA_VERSION);
        return result;
    }

    /** Compatta il file DB (VACUUM) e riporta i byte liberati. */
    public Map<String, Object> dbVacuum() throws SQLException, IOException {
        long sizeBefore = Files.exists(Path.of(currentDbPath)) ? Files.size(Path.of(currentDbPath)) : 0;
        withExclusiveAccess(c -> {
            try (Statement st = c.createStatement()) { st.execute("VACUUM"); }
        });
        long sizeAfter = Files.exists(Path.of(currentDbPath)) ? Files.size(Path.of(currentDbPath)) : 0;
        logger.log("MANUTENZIONE", String.format("VACUUM: %d → %d bytes (liberati: %d)", sizeBefore, sizeAfter, sizeBefore - sizeAfter));
        return Map.of("ok", true, "size_before", sizeBefore, "size_after", sizeAfter, "saved", sizeBefore - sizeAfter);
    }

    /** Verifica l'integrità del DB (PRAGMA integrity_check). */
    public Map<String, Object> dbIntegrityCheck() throws SQLException {
        var rows = queryList("PRAGMA integrity_check");
        boolean ok = rows.size() == 1 && "ok".equals(String.valueOf(rows.get(0).get("integrity_check")));
        List<String> messages = rows.stream().map(r -> String.valueOf(r.get("integrity_check"))).toList();
        logger.log("MANUTENZIONE", "integrity_check: " + (ok ? "OK" : String.join("; ", messages)));
        return Map.of("ok", ok, "messages", messages);
    }

    /** Ricostruisce gli indici (REINDEX) e ottimizza (PRAGMA optimize). */
    public Map<String, Object> dbReindex() throws SQLException {
        withExclusiveAccess(c -> {
            try (Statement st = c.createStatement()) { st.execute("REINDEX"); }
            try (Statement st = c.createStatement()) { st.execute("PRAGMA optimize"); }
        });
        logger.log("MANUTENZIONE", "REINDEX + PRAGMA optimize");
        return Map.of("ok", true);
    }

    /** Aggiorna le statistiche del query planner (ANALYZE) e le restituisce. */
    public Map<String, Object> dbAnalyze() throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
            try (Statement st = c.createStatement()) { st.execute("ANALYZE"); }
            List<Map<String, Object>> stats = queryList(
                "SELECT tbl AS name, stat FROM sqlite_stat1 ORDER BY tbl");
            logger.log("MANUTENZIONE", "ANALYZE: " + stats.size() + " indici analizzati");
            return Map.of("ok", true, "stats", stats);
        } finally {
            endQuery();
        }
    }


    // ─── Analytics ────────────────────────────────────────────────────────────

    /** Entrate/uscite mensili degli ultimi N mesi (per i grafici Analytics). */
    public List<Map<String, Object>> getMonthlyBalance(int months) throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
            java.time.LocalDate start = java.time.LocalDate.now()
                    .withDayOfMonth(1).minusMonths(months - 1);
            // Split gestiti come in getMonthlyChartData (di cui questa è la controparte in
            // Analytics): senza, una transazione suddivisa entrava per intero anche con tutte
            // le voci su categorie escluse.
            String sql = """
                WITH cat_amounts AS (
                    SELECT t.date, t.type, t.amount FROM transactions t
                    WHERE NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                      AND """ + countsInBudget("t.category_id") + """
                      AND t.date >= ? AND t.type IN ('income','expense')
                    UNION ALL
                    SELECT t.date, t.type, ts.amount FROM transactions t
                    JOIN transaction_splits ts ON ts.transaction_id = t.id
                    WHERE """ + countsInBudget("ts.category_id") + """
                      AND t.date >= ? AND t.type IN ('income','expense')
                )
                -- amount SENZA ABS, allineato a getMonthlyChartData e al calcolo dei SALDI dei
                -- conti (che è la fonte di verità: là un'uscita di -250 AUMENTA il saldo, perché
                -- è uno storno). Con ABS la stessa transazione risultava una spesa di 250 qui e
                -- un accredito di 250 nel saldo: due numeri opposti per lo stesso movimento.
                -- Oggi non si nota perché nel DB non ci sono importi negativi, ma basta il primo.
                SELECT strftime('%Y-%m', date) AS ym,
                       SUM(CASE WHEN type='income'  THEN amount ELSE 0 END) AS income,
                       SUM(CASE WHEN type='expense' THEN amount ELSE 0 END) AS expense
                FROM cat_amounts
                GROUP BY ym
                ORDER BY ym
                """;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, start.toString());
                ps.setString(2, start.toString());
                return toList(ps.executeQuery());
            }
        } finally {
            endQuery();
        }
    }

    /**
     * Andamento del saldo per conto, mese per mese, negli ultimi N mesi: ricostruisce
     * il saldo cumulato di ogni conto a fine di ciascun mese (serie per il grafico patrimonio).
     *
     * Ogni riga porta due saldi: `balance` con le obbligazioni a prezzo di mercato (come il
     * `balance` di getAccounts) e `balance_100` con le obbligazioni al valore di rimborso, cioè
     * la convenzione con cui l'app mostra il patrimonio (accountBalance100 in utils.js). Sui
     * conti che non sono investment i due coincidono.
     *
     * I titoli si valutano al prezzo di oggi solo nel mese corrente; nei mesi passati all'ultimo
     * prezzo di compravendita fino a quel mese (il perché è nel ciclo delle posizioni).
     */
    public Map<String, Object> getAccountBalanceHistory(int months) throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
        LocalDate today = LocalDate.now();
        LocalDate startDate = today.withDayOfMonth(1).minusMonths(months - 1);
        String startStr = startDate.toString();

        // Lista completa mesi: startDate → mese corrente
        List<String> allMonths = new ArrayList<>();
        for (LocalDate d = startDate; !d.isAfter(today); d = d.plusMonths(1))
            allMonths.add(d.toString().substring(0, 7));

        // Saldi correnti e metadati conti
        List<Map<String, Object>> allAccounts = getAccounts();
        Map<Integer, Double> currentBalances = new HashMap<>();
        for (var a : allAccounts)
            currentBalances.put(((Number) a.get("id")).intValue(), ((Number) a.get("balance")).doubleValue());

        // Delta mensili per conti non-investment.
        // amount senza ABS: questi delta servono a RICOSTRUIRE a ritroso i saldi storici
        // partendo da quelli correnti, quindi devono usare esattamente la stessa formula del
        // calcolo dei saldi (getAccounts/getDashboardStats: +amount su income, -amount su
        // expense e sul lato uscente dei transfer). Con ABS, un importo negativo avrebbe
        // spostato il saldo ricostruito nel verso opposto a quello vero.
        String deltaSql = """
            SELECT sub.account_id, sub.ym, SUM(sub.net) AS net_delta
            FROM (
                SELECT t.account_id,
                       strftime('%Y-%m', t.date) AS ym,
                       CASE WHEN t.type='income'   THEN  t.amount
                            WHEN t.type='expense'  THEN -t.amount
                            WHEN t.type='transfer' THEN -t.amount
                            ELSE 0 END AS net
                FROM transactions t
                JOIN accounts a ON a.id = t.account_id AND a.type != 'investment'
                WHERE t.date >= ?
                UNION ALL
                SELECT t.to_account_id AS account_id,
                       strftime('%Y-%m', t.date) AS ym,
                       t.amount AS net
                FROM transactions t
                JOIN accounts a ON a.id = t.to_account_id AND a.type != 'investment'
                WHERE t.type = 'transfer' AND t.date >= ?
            ) sub
            GROUP BY sub.account_id, sub.ym
            ORDER BY sub.account_id, sub.ym
            """;
        Map<Integer, Map<String, Double>> deltasByAccount = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(deltaSql)) {
            ps.setString(1, startStr); ps.setString(2, startStr);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int aid = rs.getInt("account_id");
                    deltasByAccount.computeIfAbsent(aid, k -> new HashMap<>())
                        .put(rs.getString("ym"), rs.getDouble("net_delta"));
                }
            }
        }

        // Delta qty mensili per posizioni portfolio (conti investment)
        String ptSql = """
            SELECT pt.portfolio_id,
                   strftime('%Y-%m', pt.date) AS ym,
                   SUM(CASE WHEN pt.type='buy'  THEN  pt.quantity
                            WHEN pt.type='sell' THEN -pt.quantity
                            ELSE 0 END) AS qty_delta
            FROM portfolio_transactions pt
            WHERE pt.type IN ('buy','sell') AND pt.date >= ?
            GROUP BY pt.portfolio_id, strftime('%Y-%m', pt.date)
            ORDER BY pt.portfolio_id, strftime('%Y-%m', pt.date)
            """;
        Map<Integer, Map<String, Double>> ptDeltasByPos = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(ptSql)) {
            ps.setString(1, startStr);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int pid = rs.getInt("portfolio_id");
                    ptDeltasByPos.computeIfAbsent(pid, k -> new HashMap<>())
                        .put(rs.getString("ym"), rs.getDouble("qty_delta"));
                }
            }
        }

        // Ultimo prezzo di compravendita di ogni posizione, mese per mese: è il valore dei mesi
        // passati (vedi sotto). Nessun filtro sulla data: un titolo comprato prima della finestra
        // e mai più toccato si valuta al prezzo di quell'acquisto. L'ordine per data e id fa sì
        // che, con più operazioni nello stesso mese, resti l'ultima.
        String tradeSql = """
            SELECT portfolio_id, strftime('%Y-%m', date) AS ym, price
            FROM portfolio_transactions
            WHERE type IN ('buy','sell') AND price > 0
            ORDER BY portfolio_id, date, id
            """;
        Map<Integer, TreeMap<String, Double>> tradePriceByPos = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(tradeSql); ResultSet rs = ps.executeQuery()) {
            while (rs.next())
                tradePriceByPos.computeIfAbsent(rs.getInt("portfolio_id"), k -> new TreeMap<>())
                    .put(rs.getString("ym"), rs.getDouble("price"));
        }

        // Posizioni portfolio per account
        List<Map<String, Object>> positions = queryList(
            "SELECT id, account_id, asset_type, current_price, avg_price, face_value, quantity AS current_qty FROM portfolio");
        Map<Integer, List<Map<String, Object>>> possByAccount = new HashMap<>();
        for (var pos : positions)
            possByAccount.computeIfAbsent(((Number) pos.get("account_id")).intValue(), k -> new ArrayList<>()).add(pos);

        int n = allMonths.size();
        List<Map<String, Object>> monthly = new ArrayList<>();

        for (var acc : allAccounts) {
            int aid = ((Number) acc.get("id")).intValue();
            boolean isInv = "investment".equals(acc.get("type"));
            double[] vals = new double[n];
            double[] vals100 = new double[n];   // obbligazioni a 100 (vedi javadoc)

            if (isInv) {
                // Ricostruzione valore portfolio a ritroso per ogni posizione
                for (var pos : possByAccount.getOrDefault(aid, Collections.emptyList())) {
                    int pid = ((Number) pos.get("id")).intValue();
                    double curQty = ((Number) pos.get("current_qty")).doubleValue();
                    String at = (String) pos.get("asset_type");
                    double cp = pos.get("current_price") != null ? ((Number) pos.get("current_price")).doubleValue() : 0;
                    double ap = pos.get("avg_price")     != null ? ((Number) pos.get("avg_price")).doubleValue()     : 0;
                    // obbligazioni: prezzo in % (es. 97.5), valore mercato per unità = price/100
                    // azioni: prezzo in € per unità
                    boolean isBond = "bond".equals(at);
                    double unit = isBond ? 0.01 : 1.0;
                    // Il prezzo di oggi vale SOLO per il mese corrente (stessa formula di getAccounts,
                    // così l'ultimo punto coincide col saldo mostrato). Per i mesi passati lo storico
                    // dei prezzi non esiste, e il prezzo di oggi è la stima peggiore: un titolo
                    // venduto e salito dopo risultava valere, prima della vendita, molto più di quanto
                    // ha reso — la vendita appariva come una perdita (Tesmec 2026: incassati 5.042 €,
                    // valutati 12.750 € nei mesi prima). Si usa quindi l'ultimo prezzo a cui il titolo
                    // è stato davvero comprato o venduto fino a quel mese; il guadagno o la perdita non
                    // realizzati compaiono nel mese corrente, l'unico in cui il prezzo è noto.
                    double curPrice = (cp > 0 ? cp : ap) * unit;
                    // Posizione senza compravendite registrate prima di quel mese: il carico.
                    double fallback = (ap > 0 ? ap : cp) * unit;
                    TreeMap<String, Double> trades = tradePriceByPos.getOrDefault(pid, new TreeMap<>());
                    var ptMap = ptDeltasByPos.getOrDefault(pid, Collections.emptyMap());

                    double[] qtys = new double[n];
                    qtys[n - 1] = curQty;
                    for (int i = n - 2; i >= 0; i--)
                        qtys[i] = qtys[i + 1] - ptMap.getOrDefault(allMonths.get(i + 1), 0.0);
                    for (int i = 0; i < n; i++) {
                        double q = Math.max(0, qtys[i]);
                        if (q == 0) continue;
                        double price;
                        if (i == n - 1) price = curPrice;
                        else {
                            var last = trades.floorEntry(allMonths.get(i));
                            price = last != null ? last.getValue() * unit : fallback;
                        }
                        vals[i]    += q * price;
                        // A 100 un'obbligazione vale il nominale: quantity è già in euro di nominale
                        // (stessa base di bond_nominal in getAccounts), quindi 1 per unità.
                        vals100[i] += q * (isBond ? 1.0 : price);
                    }
                }
            } else {
                // Ricostruzione saldo a ritroso dai delta mensili
                var deltaMap = deltasByAccount.getOrDefault(aid, Collections.emptyMap());
                vals[n - 1] = currentBalances.get(aid);
                for (int i = n - 2; i >= 0; i--)
                    vals[i] = vals[i + 1] - deltaMap.getOrDefault(allMonths.get(i + 1), 0.0);
                vals100 = vals;   // niente obbligazioni: le due serie coincidono
            }

            for (int i = 0; i < n; i++) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("account_id", aid);
                row.put("ym", allMonths.get(i));
                row.put("balance", vals[i]);
                row.put("balance_100", vals100[i]);
                monthly.add(row);
            }
        }

        List<Map<String, Object>> accountMeta = allAccounts.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.get("id")); m.put("name", a.get("name"));
            m.put("color", a.get("color")); m.put("icon", a.get("icon"));
            m.put("type", a.get("type")); m.put("is_closed", a.get("is_closed"));
            m.put("is_hidden", a.get("is_hidden"));
            return m;
        }).collect(Collectors.toList());

        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("accounts", accountMeta);
        ret.put("monthly", monthly);
        return ret;
        } finally {
            endQuery();
        }
    }

    /** Mese (YYYY-MM) della transazione più vecchia, per limitare i range dei grafici. */
    public String getOldestTransactionMonth() throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
            String sql = "SELECT strftime('%Y-%m', MIN(date)) AS ym FROM transactions WHERE type IN ('income','expense')";
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                return rs.next() ? rs.getString("ym") : null;
            }
        } finally {
            endQuery();
        }
    }

    // ─── Previsioni ──────────────────────────────────────────────────────────

    /** Somma le transazioni pianificate per categoria nel periodo fromDate..toDate */
    public List<Map<String, Object>> getProjectionByCategory(String fromDate, String toDate) throws SQLException {
        LocalDate from     = LocalDate.parse(fromDate);
        LocalDate to       = LocalDate.parse(toDate);
        LocalDate schedFrom = from.plusDays(1); // coerente con getProjection: esclude oggi (già nel saldo reale)
        var scheds = getScheduled().stream()
                .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
                .toList();
        Map<Integer, double[]> catAmounts = new LinkedHashMap<>();
        Map<Integer, String[]> catMeta    = new HashMap<>();
        for (var s : scheds) {
            String type = (String) s.get("type");
            if ("transfer".equals(type)) continue;
            Object catIdObj = s.get("category_id");
            int    catKey   = catIdObj != null ? ((Number) catIdObj).intValue() : -1;
            String catName  = s.get("category_name") != null ? (String) s.get("category_name") : "Senza categoria";
            String freq     = (String) s.get("frequency");
            LocalDate start = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            LocalDate end   = s.get("end_date") != null ? tryParseDate(s.get("end_date"), s.get("id")) : to;
            if (end == null) end = to;
            if (end.isAfter(to)) end = to;
            LocalDate cur   = firstOccurrenceFrom(start, freq, schedFrom);
            if (cur == null) continue;
            double amount = ((Number) s.get("amount")).doubleValue();
            while (!cur.isAfter(end)) {
                catAmounts.computeIfAbsent(catKey, k -> new double[]{0})[0] += amount;
                catMeta.put(catKey, new String[]{catName, type});
                if ("once".equals(freq)) break;
                cur = nextOccurrence(start, freq, cur);
                if (cur == null) break;
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (var e : catAmounts.entrySet()) {
            Map<String, Object> row = new HashMap<>();
            row.put("category_id",      e.getKey() < 0 ? null : e.getKey());
            row.put("category_name",    catMeta.get(e.getKey())[0]);
            row.put("type",             catMeta.get(e.getKey())[1]);
            row.put("projected_amount", e.getValue()[0]);
            result.add(row);
        }
        result.sort((a, b) -> ((String) a.get("category_name")).compareToIgnoreCase((String) b.get("category_name")));
        return result;
    }

    /** Salva una previsione (saldo proiettato a una data) con le sue categorie previste.
     *  In transazione: la previsione senza le sue categorie è uno snapshot vuoto, che è proprio
     *  il contenuto per cui la si salva. In più `last_insert_rowid()` va letto nella stessa
     *  transazione dell'INSERT che lo produce. */
    public int saveForecast(String forecastDate, double projectedBalance, JsonArray categories) throws SQLException {
        return inTx(() -> {
            execute("INSERT INTO forecasts (forecast_date, projected_balance) VALUES (?,?)",
                    forecastDate, r2(projectedBalance));
            var r  = queryOne("SELECT last_insert_rowid() AS id");
            int id = ((Number) r.get("id")).intValue();
            for (var el : categories) {
                var cat = el.getAsJsonObject();
                execute("INSERT INTO forecast_categories (forecast_id, category_id, category_name, category_type, projected_amount) VALUES (?,?,?,?,?)",
                        id,
                        cat.has("category_id") && !cat.get("category_id").isJsonNull() ? cat.get("category_id").getAsInt() : null,
                        cat.get("category_name").getAsString(),
                        cat.get("type").getAsString(),
                        r2(cat.get("projected_amount").getAsDouble()));
            }
            logger.log("PREVISIONE SALVATA", "data:" + forecastDate, "saldo:" + Giornale.amt(projectedBalance));
            return id;
        });
    }

    /** Elenco previsioni salvate, con flag is_ready (data raggiunta) e numero categorie. */
    public List<Map<String, Object>> getForecasts() throws SQLException {
        String today = LocalDate.now().toString();
        var list = queryList(
                "SELECT f.*, (SELECT COUNT(*) FROM forecast_categories WHERE forecast_id=f.id) AS cat_count " +
                "FROM forecasts f ORDER BY f.forecast_date DESC");
        for (var f : list)
            f.put("is_ready", ((String) f.get("forecast_date")).compareTo(today) <= 0 ? 1 : 0);
        return list;
    }

    /** Elimina una previsione (categorie in cascata via FK). */
    public void deleteForecast(int id) throws SQLException {
        execute("DELETE FROM forecasts WHERE id=?", id);
        logger.log("PREVISIONE ELIMINATA", "id:" + id);
    }

    /** Archivia una previsione (la nasconde dall'elenco attivo). */
    public void archiveForecast(int id) throws SQLException {
        execute("UPDATE forecasts SET archived=1 WHERE id=?", id);
        logger.log("PREVISIONE ARCHIVIATA", "id:" + id);
    }

    /**
     * Dettaglio di una previsione: per ogni categoria confronta il previsto con lo speso/incassato
     * reale nel periodo (created_at..forecast_date), calcola la differenza e il saldo reale a fine periodo.
     */
    public Map<String, Object> getForecastDetail(int id) throws SQLException {
        var forecast = queryOne("SELECT * FROM forecasts WHERE id=?", id);
        if (forecast == null) throw new SQLException("Previsione non trovata");
        String createdAt    = ((String) forecast.get("created_at")).substring(0, 10);
        String forecastDate = (String) forecast.get("forecast_date");
        var cats = new java.util.ArrayList<>(queryList("SELECT * FROM forecast_categories WHERE forecast_id=? ORDER BY category_name", id));
        for (var cat : cats) {
            Object catId  = cat.get("category_id");
            String txType = (String) cat.get("category_type");
            double actual = 0;
            if (catId != null) {
                var row = queryOne("""
                        SELECT COALESCE(SUM(amt),0) AS tot FROM (
                            SELECT amount AS amt FROM transactions t
                            WHERE t.category_id=? AND t.date>=? AND t.date<=? AND t.type=?
                              AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                            UNION ALL
                            SELECT ts.amount AS amt FROM transactions t
                            JOIN transaction_splits ts ON ts.transaction_id = t.id
                            WHERE ts.category_id=? AND t.date>=? AND t.date<=? AND t.type=?
                        )""",
                        ((Number) catId).intValue(), createdAt, forecastDate, txType,
                        ((Number) catId).intValue(), createdAt, forecastDate, txType);
                if (row != null) actual = ((Number) row.get("tot")).doubleValue();
            }
            cat.put("actual_amount", actual);
            double proj = ((Number) cat.get("projected_amount")).doubleValue();
            // diff > 0 = sei stato bravo: spese < previsto (uscite) o incassi > previsto (entrate)
            cat.put("diff", "income".equals(txType) ? actual - proj : proj - actual);
        }
        // Saldo reale alla forecast_date
        var balRow = queryOne(
                "SELECT SUM(a.initial_balance + " +
                "COALESCE((SELECT SUM(CASE WHEN t.type='income' THEN t.amount " +
                "  WHEN t.type='expense' THEN -t.amount " +
                "  WHEN t.type='transfer' AND t.account_id=a.id THEN -t.amount ELSE 0 END) " +
                "  FROM transactions t WHERE t.account_id=a.id AND t.date<=?),0) " +
                "+ COALESCE((SELECT SUM(t.amount) FROM transactions t " +
                "  WHERE t.to_account_id=a.id AND t.type='transfer' AND t.date<=?),0)) AS total " +
                "FROM accounts a WHERE a.type!='investment'",
                forecastDate, forecastDate);
        double actualBalance = (balRow != null && balRow.get("total") != null)
                ? ((Number) balRow.get("total")).doubleValue() : 0.0;
        cats.sort(java.util.Comparator.comparingDouble(c -> ((Number) c.get("diff")).doubleValue()));
        forecast.put("categories",     cats);
        forecast.put("actual_balance", actualBalance);
        return forecast;
    }

    // ── Categorie escluse da budget e report (categories.excluded_from_budget) ──
    /**
     * Predicato SQL vero quando la categoria di un movimento CONTA nelle statistiche: budget,
     * dashboard, report, Analytics e previsioni. `categoryCol` è la colonna che porta l'id della
     * categoria nella query chiamante: `t.category_id` per le righe non suddivise, `ts.category_id`
     * per le righe split. Un movimento senza categoria (NULL) conta.
     * <p>
     * Era ripetuto letterale in 25 punti, quasi sempre in coppia fra righe normali e righe split:
     * cambiare la regola (per esempio far valere l'esclusione del parent anche sulle figlie)
     * richiedeva di trovarli tutti, e uno dimenticato avrebbe fatto dare a due schermate due totali
     * diversi per lo stesso periodo, senza alcun segnale.
     * <p>
     * Gli spazi in testa e in coda servono: un text block toglie gli spazi a fine riga, anche quello
     * prima del `"""` di chiusura, quindi senza lo spazio in testa `AND` si attaccherebbe a
     * `COALESCE`; e il pezzo che segue può ripartire senza rientro.
     * <p>
     * ⚠️ La stessa regola resta scritta a mano, in un'altra forma, dove la categoria è già in JOIN:
     * `COALESCE(c.excluded_from_budget,0)=0` in getExpenseNatureReport e forecastOneoffCandidates,
     * e nell'elenco categorie di getBudgetYear, che la applica anche al parent. E in
     * getCategoryMonthTable, che non filtra ma la restituisce come colonna `excluded`.
     * Cambiando la regola vanno riviste anche quelle.
     */
    private static String countsInBudget(String categoryCol) {
        return " COALESCE((SELECT excluded_from_budget FROM categories WHERE id=" + categoryCol + "),0)=0 ";
    }

    // ── Movimenti straordinari (tag di sistema "oneoff") ─────────────────────
    /**
     * Predicato SQL da concatenare a una WHERE per ESCLUDERE i movimenti marcati come
     * straordinari. `alias` è l'alias della tabella transactions nella query chiamante.
     * <p>
     * ⚠️ Va aggiunto SOLO dove si <em>estrapola</em> (mediana della parte variabile, dispersione
     * della banda, mese tipico, struttura spese). Mai dove si mostra la realtà: saldi dei conti,
     * budget, report e la linea storica del grafico devono continuare a contarli — i soldi si
     * sono mossi davvero, quello che non va proiettato in avanti è la loro ripetizione.
     */
    private static String notOneoff(String alias) {
        return " AND NOT " + isOneoff(alias) + " ";
    }

    /**
     * Predicato SQL vero quando il movimento `alias` è marcato straordinario — speculare a
     * {@link #notOneoff(String)}, che ci si appoggia: la definizione di "straordinario" sta
     * qui e in un posto solo. Serve dove gli straordinari si vogliono <em>contare</em> invece
     * che escludere (es. la colonna oneoff_a/oneoff_b del Confronto Periodi).
     */
    private static String isOneoff(String alias) {
        return "EXISTS (SELECT 1 FROM transaction_tags _tt JOIN tags _tg ON _tg.id=_tt.tag_id"
             + " WHERE _tt.transaction_id=" + alias + ".id AND _tg.system_key='oneoff')";
    }

    // Soglie del rilevatore di movimenti straordinari. Calibrate sui dati reali: gli episodi veri
    // (estinzione mutuo z=8507, successione z=1439, rimborso auto z=63, acconti arredamento z≈40-50)
    // stanno ordini di grandezza sopra le normali oscillazioni di una voce ricorrente
    // (stipendio con premio produzione z=9, mensilità più alta z=6). Una soglia a 20 separa le due
    // popolazioni con margine; il minimo in euro evita di segnalare inezie in categorie quasi vuote.
    private static final double ONEOFF_Z_MIN   = 20.0;
    private static final double ONEOFF_AMT_MIN = 500.0;

    /**
     * Candidati "movimento straordinario": movimenti anomali <em>rispetto alla loro stessa
     * categoria</em>, non in assoluto — 4.550 € sono enormi per un mobile e normali per uno
     * stipendio. Distanza robusta (mediana e MAD della categoria) così un episodio non alza da sé
     * la soglia che dovrebbe segnalarlo.
     * <p>
     * Il rilevatore <b>propone soltanto</b>: nessuna esclusione automatica. Solo l'utente sa se un
     * movimento si ripeterà, e una previsione che cambia da sola in silenzio è peggio di una che
     * sbaglia in modo visibile. I movimenti già marcati sono sempre inclusi nella risposta, per
     * poterli smarcare.
     */
    private List<Map<String, Object>> forecastOneoffCandidates(String from, String toExcl) throws SQLException {
        List<Map<String, Object>> rows = queryList("""
                SELECT t.id AS id, t.date AS date, t.description AS description,
                       t.amount AS amount, t.type AS type,
                       CASE WHEN p.name IS NOT NULL THEN p.name || ':' || c.name
                            WHEN c.name IS NOT NULL THEN c.name
                            ELSE 'Senza categoria' END AS category,
                       EXISTS(SELECT 1 FROM transaction_tags tt JOIN tags g ON g.id=tt.tag_id
                              WHERE tt.transaction_id=t.id AND g.system_key='oneoff') AS oneoff
                FROM transactions t
                LEFT JOIN categories c ON c.id = t.category_id
                LEFT JOIN categories p ON p.id = c.parent_id
                WHERE t.type IN ('income','expense') AND t.date >= ? AND t.date < ?
                  AND COALESCE(c.excluded_from_budget,0)=0
                """, from, toExcl);

        // Raggruppa per tipo+categoria e calcola mediana/MAD degli importi
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (var r : rows)
            groups.computeIfAbsent(r.get("type") + "|" + r.get("category"), k -> new ArrayList<>()).add(r);

        List<Map<String, Object>> out = new ArrayList<>();
        for (var g : groups.values()) {
            List<Double> amts = new ArrayList<>();
            for (var r : g) amts.add(num(r.get("amount")));
            double med = fcMedian(amts);
            List<Double> dev = new ArrayList<>();
            for (double a : amts) dev.add(Math.abs(a - med));
            double scale = 1.4826 * fcMedian(dev);
            for (var r : g) {
                double a = num(r.get("amount"));
                boolean marked = num(r.get("oneoff")) != 0;
                // scale=0 → categoria con importi tutti uguali: qualunque valore molto sopra la
                // mediana è anomalo, ma senza dispersione lo z non è definito.
                double z = scale > 0 ? (a - med) / scale : (med > 0 && a > med * 3 ? 99 : 0);
                if (!marked && (z < ONEOFF_Z_MIN || a < ONEOFF_AMT_MIN)) continue;
                Map<String, Object> m = new LinkedHashMap<>(r);
                m.put("oneoff",  marked);
                m.put("typical", r2(med));
                m.put("z",       r2(Math.min(z, 9999)));
                out.add(m);
            }
        }
        // I più grossi per primi: sono quelli che spostano davvero le stime
        out.sort((a, b) -> Double.compare(num(b.get("amount")), num(a.get("amount"))));
        if (out.size() > 20) out = new ArrayList<>(out.subList(0, 20));
        return out;
    }

    /** Marca (o smarca) una transazione come movimento straordinario. Ritorna lo stato finale. */
    public Map<String, Object> setTransactionOneoff(int txId, boolean oneoff) throws SQLException {
        if (getSystemTagIdByKey("oneoff") == null) ensureSystemTags();
        if (getSystemTagIdByKey("oneoff") == null) throw new SQLException("Tag di sistema 'oneoff' non disponibile");
        applyOneoffTag(txId, oneoff);
        touchSyncMeta();
        logger.log(oneoff ? "STRAORDINARIO ON" : "STRAORDINARIO OFF", "tx:" + txId);
        return Map.of("ok", true, "id", txId, "oneoff", oneoff);
    }

    // ── Previsione Saldo — struttura spese per categoria ─────────────────────
    // Restituisce solo i mesi COMPLETATI (esclude il mese corrente, parziale).
    //   categories: nome, frequency (0-1), typical_monthly (mediana), avg_monthly (media)
    //   monthly:    ym, fixed_exp, sporadic_exp
    /**
     * Struttura delle spese per la Previsione Saldo: per ogni categoria, quanto si spende in un
     * mese TIPICO e quanto spesso la categoria compare. Solo mesi completati (il corrente è parziale).
     * <p>
     * Il valore di punta è la <b>mediana</b> dei totali mensili, non la media: con la media un
     * singolo movimento eccezionale diventava una "spesa fissa di ogni mese" (l'estinzione del
     * mutuo, 135.596 € in un mese, faceva leggere 13.054 €/mese di spesa fissa su Varie:Varie).
     * La media resta esposta come {@code avg_monthly} perché per le voci annuali è lei quella
     * sensata: {@code irregular} segnala le categorie dove le due divergono molto.
     * <p>
     * Gestisce i {@code transaction_splits} come getMonthlyBalance: senza, una transazione
     * suddivisa finiva tutta sulla categoria di testata (spesso vuota → "Senza categoria").
     * Esclude i movimenti marcati straordinari: vedi {@link #notOneoff(String)}.
     */
    public Map<String, Object> getForecastExpenseSplit(int histMonths) throws SQLException {
        java.time.LocalDate today     = java.time.LocalDate.now();
        // Stessa finestra di getForecastEngine: prima partiva da histMonths-1 e con lo stesso
        // parametro le due API coprivano periodi diversi (12 mesi contro 11).
        java.time.LocalDate startDate = today.withDayOfMonth(1).minusMonths(histMonths);
        java.time.LocalDate endExcl   = today.withDayOfMonth(1); // primo del mese corrente (escluso)
        String dateFrom = startDate.toString();
        String dateTo   = endExcl.toString();

        // Elenco dei mesi completati nella finestra: serve a contare gli ZERI: una categoria che
        // compare in 3 mesi su 12 ha 9 mesi a zero, e la mediana deve saperlo.
        List<String> yms = new ArrayList<>();
        for (java.time.LocalDate d = startDate; d.isBefore(endExcl); d = d.plusMonths(1))
            yms.add(String.format("%04d-%02d", d.getYear(), d.getMonthValue()));
        int completedMonths = Math.max(1, yms.size());

        List<Map<String, Object>> rows = queryList("""
                WITH cat_amounts AS (
                    SELECT strftime('%Y-%m', t.date) AS ym, t.category_id AS cid, t.amount AS amt
                    FROM transactions t
                    WHERE NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                      AND t.type='expense' AND t.date >= ? AND t.date < ?
                      AND """ + countsInBudget("t.category_id") + notOneoff("t") + """
                    UNION ALL
                    SELECT strftime('%Y-%m', t.date) AS ym, ts.category_id AS cid, ts.amount AS amt
                    FROM transactions t
                    JOIN transaction_splits ts ON ts.transaction_id = t.id
                    WHERE t.type='expense' AND t.date >= ? AND t.date < ?
                      AND """ + countsInBudget("ts.category_id") + notOneoff("t") + """
                )
                SELECT a.ym AS ym,
                       CASE WHEN p.name IS NOT NULL THEN p.name || ':' || c.name
                            WHEN c.name IS NOT NULL THEN c.name
                            ELSE 'Senza categoria' END AS name,
                       ROUND(SUM(a.amt), 2) AS amt
                FROM cat_amounts a
                LEFT JOIN categories c ON c.id = a.cid
                LEFT JOIN categories p ON p.id = c.parent_id
                -- GROUP BY sul cid, non sull'alias "name": sia c sia p hanno una colonna name
                -- e SQLite lo risolve come ambiguo (SQLITE_ERROR a runtime). Il nome dipende
                -- comunque dal cid; eventuali omonimie le fonde il merge lato Java.
                GROUP BY a.ym, a.cid
                """, dateFrom, dateTo, dateFrom, dateTo);

        // name -> (ym -> totale del mese)
        Map<String, Map<String, Double>> byCat = new LinkedHashMap<>();
        for (var r : rows)
            byCat.computeIfAbsent((String) r.get("name"), k -> new HashMap<>())
                 .merge((String) r.get("ym"), num(r.get("amt")), Double::sum);

        List<Map<String, Object>> categories = new ArrayList<>();
        Set<String> fixedCats = new HashSet<>();   // per lo split mensile fisse/saltuarie
        for (var e : byCat.entrySet()) {
            Map<String, Double> perYm = e.getValue();
            List<Double> series = new ArrayList<>(completedMonths);
            double total = 0, max = 0;
            int present = 0;
            for (String ym : yms) {
                double v = perYm.getOrDefault(ym, 0.0);
                series.add(v);
                total += v;
                if (v > 0) present++;
                if (v > max) max = v;
            }
            double median    = fcMedian(series);
            double avg       = total / completedMonths;
            double frequency = present * 1.0 / completedMonths;
            // irregular: la media dice molto più della mediana → gli importi sono a scatti, non
            // una spesa ripetibile. È il caso che prima veniva presentato come "spesa fissa".
            // ⚠️ Ha senso SOLO per le categorie presenti quasi ogni mese: lì "costo medio
            // mensile" è un'affermazione forte e può essere falsa. Per una voce che compare 4
            // mesi su 12 la mediana è zero per costruzione e il flag scatterebbe sempre,
            // segnalando come anomalo il comportamento normale di una spesa saltuaria.
            boolean irregular = frequency >= 0.75 && (median <= 0 ? avg > 0 : avg > median * 2);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.getKey());
            m.put("frequency",       Math.round(frequency * 1000) / 1000.0);
            m.put("typical_monthly", r2(median));
            m.put("avg_monthly",     r2(avg));
            m.put("max_month",       r2(max));
            m.put("total",           r2(total));
            m.put("irregular",       irregular);
            categories.add(m);
            if (frequency >= 0.75) fixedCats.add(e.getKey());
        }
        // Ordinamento per peso reale sul mese tipico (prima era per totale: bastava un movimento
        // eccezionale per mettere la sua categoria in cima alla lista).
        categories.sort((a, b) -> Double.compare(num(b.get("avg_monthly")), num(a.get("avg_monthly"))));
        if (categories.size() > 50) categories = new ArrayList<>(categories.subList(0, 50));

        // Split mensile fisse/saltuarie, coerente con la classificazione appena calcolata
        List<Map<String, Object>> monthly = new ArrayList<>();
        for (String ym : yms) {
            double fixed = 0, sporadic = 0;
            for (var e : byCat.entrySet()) {
                double v = e.getValue().getOrDefault(ym, 0.0);
                if (fixedCats.contains(e.getKey())) fixed += v; else sporadic += v;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ym", ym);
            m.put("fixed_exp",    r2(fixed));
            m.put("sporadic_exp", r2(sporadic));
            monthly.add(m);
        }

        return Map.of("categories", categories, "monthly", monthly, "months", completedMonths);
    }

    // ── Previsione Saldo (decomposizione) — motore completo ──────────────────
    /** Estrae un double da un valore SQL (null → 0). */
    private static double num(Object o) { return o == null ? 0.0 : ((Number) o).doubleValue(); }

    /** Mediana robusta di una lista di valori (lista non modificata). */
    private static double fcMedian(List<Double> values) {
        if (values == null || values.isEmpty()) return 0.0;
        List<Double> s = new ArrayList<>(values);
        java.util.Collections.sort(s);
        int n = s.size(), m = n / 2;
        return (n % 2 == 1) ? s.get(m) : (s.get(m - 1) + s.get(m)) / 2.0;
    }

    /**
     * Motore della Previsione Saldo (modello a decomposizione, scelta utente "pianificate avanti"):
     *   Saldo futuro = Base oggi + pianificate proiettate ai valori ATTUALI (mese per mese)
     *                  + spesa variabile tipica (storico, SOLO categorie non pianificate) ± banda
     * Le pianificate (stipendio, affitto, abbonamenti, eventi annuali/una-tantum) sono espanse in
     * avanti da oggi all'orizzonte → visibili e aggiornate ai valori correnti (catturano aumenti).
     * La parte "variabile" è la mediana del netto mensile storico calcolato SOLO sulle categorie NON
     * usate da pianificate attive, così non si conta due volte ciò che è già pianificato.
     * Ritorna: history (netti reali per il grafico), current_partial_net, dispersion (MAD×1.4826),
     * variable_net/income/expense (mediane), scheduled_future [{ym, recurring_net, lumpy_net}],
     * recurring [{category,description,type,monthly_amount}] e lumpy_events [{ym,date,category,description,amount}]
     * per il pannello "Come ci arrivo", e (se richiesto) portfolio (valore odierno + eventi bond).
     */
    public Map<String, Object> getForecastEngine(int histMonths, int horizonMonths, boolean includePortfolio) throws SQLException {
        LocalDate today     = LocalDate.now();
        LocalDate monStart  = today.withDayOfMonth(1);
        LocalDate histStart = monStart.minusMonths(histMonths);     // primo giorno del primo mese storico
        LocalDate horizon   = monStart.plusMonths(horizonMonths).minusDays(1);
        String histFrom   = histStart.toString();
        String histToExcl = monStart.toString();                    // mese corrente escluso (incompleto)

        Set<String> recurringFreqs = Set.of("daily", "weekly", "biweekly", "monthly", "monthly_last");

        var scheds = getScheduled().stream()
                .filter(s -> Integer.valueOf(1).equals(s.get("is_active")))
                .filter(s -> !"transfer".equals(s.get("type")))
                .toList();

        // Categorie coperte da pianificate → escluse dalla parte "variabile" (anti doppio conteggio).
        // Usa TUTTE le pianificate (anche quelle legate al portfolio) così le categorie cedola non
        // rientrano nella stima variabile dallo storico.
        Set<Integer> schedCatIds = new HashSet<>();
        for (var s : scheds)
            if (s.get("category_id") != null) schedCatIds.add(((Number) s.get("category_id")).intValue());

        // Pianificate da proiettare in avanti: in modalità patrimonio si ESCLUDONO quelle legate a un
        // bond (portfolio_id), perché cedole e rimborso sono già calcolati da getForecastPortfolioEvents
        // → altrimenti le cedole verrebbero contate due volte (eventi pianificati + voce "Cedole/bond").
        var schedForward = includePortfolio
            ? scheds.stream().filter(s -> s.get("portfolio_id") == null).toList()
            : scheds;

        // Liquidità: somma dei saldi dei conti NON-investment. getAccounts valuta già i conti
        // investment al valore di mercato del portfolio: per la base usiamo solo la liquidità e
        // aggiungiamo il portfolio a parte (in modalità patrimonio), evitando il doppio conteggio.
        double liquid = 0.0;
        for (var a : getAccounts())
            if (!"investment".equals(a.get("type"))) liquid += num(a.get("balance"));

        // ── Storico mensile reale (per grafico + dispersione) ──
        // amount senza ABS: vedi la nota in getMonthlyBalance. La previsione parte dal saldo
        // liquido reale (calcolato senza ABS), quindi lo storico che la alimenta deve usare la
        // stessa convenzione, altrimenti uno storno sposterebbe la proiezione nel verso sbagliato.
        List<Map<String, Object>> history = queryList("""
            SELECT strftime('%Y-%m', date) AS ym,
                   SUM(CASE WHEN type='income'  THEN amount ELSE 0 END) AS income,
                   SUM(CASE WHEN type='expense' THEN amount ELSE 0 END) AS expense
            FROM transactions t
            WHERE date >= ? AND date < ? AND type IN ('income','expense')
              AND """ + countsInBudget("t.category_id") + """
            GROUP BY ym ORDER BY ym
        """, histFrom, histToExcl);

        // ── Netto parziale del mese corrente (per ancorare la ricostruzione del grafico) ──
        Map<String, Object> partialRow = queryOne(
            "SELECT SUM(CASE WHEN type='income' THEN amount ELSE 0 END) " +
            "     - SUM(CASE WHEN type='expense' THEN amount ELSE 0 END) AS net " +
            "FROM transactions t WHERE date >= ? AND type IN ('income','expense') " +
            "  AND" + countsInBudget("t.category_id"), histToExcl);
        double currentPartialNet = partialRow != null && partialRow.get("net") != null
                ? ((Number) partialRow.get("net")).doubleValue() : 0.0;

        // ── Variabile: netto mensile storico nelle categorie NON pianificate ──
        // Esclude i movimenti straordinari: la mediana serve a dire "quanto succede di solito",
        // e un episodio irripetibile (rate di un acquisto una tantum, un rimborso non ricorrente)
        // non fa parte del "di solito".
        String notInCat = schedCatIds.isEmpty() ? ""
            : " AND (t.category_id IS NULL OR t.category_id NOT IN ("
              + schedCatIds.stream().map(String::valueOf).collect(Collectors.joining(",")) + "))";
        List<Map<String, Object>> varRows = queryList(
            "SELECT strftime('%Y-%m', t.date) AS ym, " +
            "SUM(CASE WHEN t.type='income'  THEN t.amount ELSE 0 END) AS inc, " +   // niente ABS: vedi sopra
            "SUM(CASE WHEN t.type='expense' THEN t.amount ELSE 0 END) AS exp " +
            "FROM transactions t WHERE t.date >= ? AND t.date < ? AND t.type IN ('income','expense')" + notInCat +
            " AND" + countsInBudget("t.category_id") +
            notOneoff("t") +
            " GROUP BY ym ORDER BY ym", histFrom, histToExcl);

        List<Double> varNets = new ArrayList<>(), varIncs = new ArrayList<>(), varExps = new ArrayList<>();
        for (var r : varRows) {
            double inc = num(r.get("inc")), exp = num(r.get("exp"));
            varIncs.add(inc); varExps.add(exp); varNets.add(inc - exp);
        }
        double variableNet = fcMedian(varNets), variableInc = fcMedian(varIncs), variableExp = fcMedian(varExps);

        // ── Dispersione robusta (1.4826 × MAD) — sullo storico SENZA gli straordinari ──
        // La banda misura quanto può sbagliare la proiezione: un evento che per definizione non
        // si ripete non è incertezza futura. Sui dati reali l'estinzione del mutuo e i rimborsi
        // una tantum gonfiavano σ da ~1.850 a ~2.470 €/mese, cioè la forbice a 12 mesi da
        // ±10.500 a ±14.100. Il grafico continua invece a disegnare `history`, che resta reale.
        List<Map<String, Object>> historyClean = queryList(
            "SELECT strftime('%Y-%m', t.date) AS ym, " +
            "SUM(CASE WHEN t.type='income'  THEN t.amount ELSE 0 END) AS income, " +
            "SUM(CASE WHEN t.type='expense' THEN t.amount ELSE 0 END) AS expense " +
            "FROM transactions t WHERE t.date >= ? AND t.date < ? AND t.type IN ('income','expense') " +
            "  AND" + countsInBudget("t.category_id") +
            notOneoff("t") +
            " GROUP BY ym ORDER BY ym", histFrom, histToExcl);
        List<Double> histNets = new ArrayList<>();
        for (var r : historyClean) histNets.add(num(r.get("income")) - num(r.get("expense")));
        double medHist = fcMedian(histNets);
        List<Double> absDev = new ArrayList<>();
        for (double v : histNets) absDev.add(Math.abs(v - medHist));
        double dispersion = 1.4826 * fcMedian(absDev);

        // ── Pianificate proiettate in avanti (da oggi all'orizzonte, ai valori attuali) ──
        Map<String, double[]> schedByYm = new TreeMap<>();          // ym -> [recurringNet, lumpyNet]
        List<Map<String, Object>> recurringList = new ArrayList<>();
        List<Map<String, Object>> lumpyEvents   = new ArrayList<>();
        for (var s : schedForward) {
            String freq        = (String) s.get("frequency");
            boolean recurring  = recurringFreqs.contains(freq);
            LocalDate start    = tryParseDate(s.get("start_date"), s.get("id"));
            if (start == null) continue;  // riga con data malformata: saltata (già loggata)
            String edStr       = (String) s.get("end_date");
            LocalDate endDate  = edStr != null ? tryParseDate(edStr, s.get("id")) : horizon;
            if (endDate == null) endDate = horizon;
            if (endDate.isAfter(horizon)) endDate = horizon;
            double amount = num(s.get("amount"));
            String type   = (String) s.get("type");
            double signed = "expense".equals(type) ? -amount : amount;
            String desc   = s.get("description") != null ? (String) s.get("description") : "";
            // Categoria gerarchica parent:child per le sottoliste del report ("Come ci arrivo")
            String catName    = s.get("category_name") != null ? (String) s.get("category_name") : "";
            String parentName = s.get("parent_category_name") != null ? (String) s.get("parent_category_name") : "";
            String category;
            if (!parentName.isEmpty() && !catName.isEmpty()) category = parentName + ":" + catName;
            else if (!catName.isEmpty())                    category = catName;
            else                                            category = "Senza categoria";

            LocalDate cur = firstOccurrenceFrom(start, freq, today);
            if (cur == null) continue;
            boolean any = false;
            while (!cur.isAfter(endDate)) {
                any = true;
                String ym = String.format("%04d-%02d", cur.getYear(), cur.getMonthValue());
                double[] row = schedByYm.computeIfAbsent(ym, k -> new double[2]);
                if (recurring) row[0] += signed;
                else {
                    row[1] += signed;
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("ym", ym); ev.put("date", cur.toString());
                    ev.put("category", category);
                    ev.put("description", desc); ev.put("amount", r2(signed));
                    lumpyEvents.add(ev);
                }
                if ("once".equals(freq)) break;
                LocalDate nxt = nextOccurrence(start, freq, cur);
                if (nxt == null) break;   // nextOccurrence garantisce già nxt > cur
                cur = nxt;
            }
            if (recurring && any) {
                double factor = switch (freq) {
                    case "daily" -> 30.4; case "weekly" -> 52.0 / 12; case "biweekly" -> 26.0 / 12;
                    default -> 1.0;       // monthly, monthly_last
                };
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("category", category);
                rec.put("description", desc); rec.put("type", type);
                rec.put("monthly_amount", r2(signed * factor));
                recurringList.add(rec);
            }
        }
        List<Map<String, Object>> schedFuture = new ArrayList<>();
        for (var e : schedByYm.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ym", e.getKey());
            m.put("recurring_net", r2(e.getValue()[0]));
            m.put("lumpy_net",     r2(e.getValue()[1]));
            schedFuture.add(m);
        }
        lumpyEvents.sort(Comparator.comparing(e -> (String) e.get("date")));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("accounts_liquid", r2(liquid));
        res.put("history", history);
        res.put("current_partial_net", r2(currentPartialNet));
        res.put("dispersion", r2(dispersion));
        res.put("variable_net", r2(variableNet));
        res.put("variable_income", r2(variableInc));
        res.put("variable_expense", r2(variableExp));
        res.put("scheduled_future", schedFuture);
        res.put("recurring", recurringList);
        res.put("lumpy_events", lumpyEvents);
        // Movimenti straordinari: già marcati + candidati proposti, per il pannello di conferma
        res.put("oneoff_candidates", forecastOneoffCandidates(histFrom, histToExcl));
        if (includePortfolio) res.put("portfolio", getForecastPortfolioEvents(horizonMonths));
        return res;
    }

    // ── Previsione Saldo (decomposizione) — eventi di portafoglio ────────────
    /**
     * Per la Previsione Saldo in modalità patrimonio netto: valore portfolio odierno + eventi
     * bond datati (cedole nette, rimborso del capitale a scadenza) da oggi all'orizzonte.
     * Convenzioni come in portfolio.js: bond valutato qty×prezzo/100, equity qty×prezzo;
     * cedola netta qty×(rate/100)×(1−tax/100)/freq nei mesi di pagamento derivati dalla scadenza.
     * Ogni evento espone sia "amount" (cassa che entra sul conto) sia "market_drop" (valore di
     * mercato che esce dal portfolio): la variazione di patrimonio netto è amount − market_drop.
     */
    private Map<String, Object> getForecastPortfolioEvents(int horizonMonths) throws SQLException {
        LocalDate today    = LocalDate.now();
        LocalDate monStart = today.withDayOfMonth(1);
        LocalDate horizon  = monStart.plusMonths(horizonMonths).minusDays(1);

        List<Map<String, Object>> positions = queryList(
            "SELECT ticker, name, quantity, avg_price, current_price, asset_type, "
            + "face_value, maturity_date, coupon_rate, coupon_frequency, coupon_tax "
            + "FROM portfolio WHERE quantity > 0");

        double portfolioToday = 0.0;
        List<Map<String, Object>> events = new ArrayList<>();

        for (var pos : positions) {
            double qty   = ((Number) pos.get("quantity")).doubleValue();
            double avg   = pos.get("avg_price") != null ? ((Number) pos.get("avg_price")).doubleValue() : 0.0;
            double curPr = pos.get("current_price") != null ? ((Number) pos.get("current_price")).doubleValue() : 0.0;
            double price = curPr > 0 ? curPr : avg;
            boolean isBond = "bond".equals(pos.get("asset_type"));
            double marketValue = isBond ? qty * price / 100.0 : qty * price;
            portfolioToday += marketValue;

            if (!isBond) continue; // equity: valore fermo, nessun evento

            String matStr = (String) pos.get("maturity_date");
            LocalDate maturity = matStr != null && !matStr.isBlank() ? tryParseDate(matStr, pos.get("ticker")) : null;
            double faceValue  = pos.get("face_value")  != null ? ((Number) pos.get("face_value")).doubleValue()  : 1.0;
            double couponRate = pos.get("coupon_rate") != null ? ((Number) pos.get("coupon_rate")).doubleValue() : 0.0;
            double couponTax  = pos.get("coupon_tax")  != null ? ((Number) pos.get("coupon_tax")).doubleValue()  : DEFAULT_COUPON_TAX;
            String couponFreq = (String) pos.get("coupon_frequency");
            String name = pos.get("name") != null ? (String) pos.get("name") : (String) pos.get("ticker");

            // ── Cedole nette nei mesi di pagamento (derivati a ritroso dalla scadenza) ──
            if (maturity != null && couponRate > 0) {
                int freq = switch (couponFreq != null ? couponFreq : "") {
                    case "annual" -> 1; case "semiannual" -> 2;
                    case "quarterly" -> 4; case "monthly" -> 12; default -> 2;
                };
                double netPerPay = qty * (couponRate / 100.0) * (1 - couponTax / 100.0) / freq;
                int interval = 12 / freq;
                Set<Integer> payMonths = new HashSet<>();
                int matMonth = maturity.getMonthValue();
                for (int i = 0; i < freq; i++) {
                    int m = ((matMonth - 1 - Math.round(i * interval)) % 12 + 12) % 12 + 1;
                    payMonths.add(m);
                }
                LocalDate couponEnd = maturity.isBefore(horizon) ? maturity : horizon;
                LocalDate c = today;
                while (!c.isAfter(couponEnd)) {
                    if (payMonths.contains(c.getMonthValue())) {
                        LocalDate payDay = c.withDayOfMonth(c.lengthOfMonth());
                        if (payDay.isAfter(maturity)) payDay = maturity;
                        if (!payDay.isBefore(today) && !payDay.isAfter(couponEnd)) {
                            Map<String, Object> ev = new LinkedHashMap<>();
                            ev.put("ym", String.format("%04d-%02d", payDay.getYear(), payDay.getMonthValue()));
                            ev.put("date", payDay.toString());
                            ev.put("description", "Cedola " + name);
                            ev.put("type", "coupon");
                            ev.put("amount", Math.round(netPerPay * 100.0) / 100.0);
                            ev.put("market_drop", 0.0);
                            events.add(ev);
                        }
                    }
                    c = c.withDayOfMonth(c.lengthOfMonth()).plusDays(1);
                }
            }

            // ── Rimborso a scadenza: capitale (qty×face_value) in cassa, valore mercato esce ──
            if (maturity != null && !maturity.isBefore(today) && !maturity.isAfter(horizon)) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("ym", String.format("%04d-%02d", maturity.getYear(), maturity.getMonthValue()));
                ev.put("date", maturity.toString());
                ev.put("description", "Rimborso " + name);
                ev.put("type", "maturity");
                ev.put("amount", Math.round(qty * faceValue * 100.0) / 100.0);   // cassa che entra
                ev.put("market_drop", Math.round(marketValue * 100.0) / 100.0);  // valore che esce dal portfolio
                events.add(ev);
            }
        }
        events.sort(Comparator.comparing(e -> (String) e.get("date")));
        return Map.of("portfolio_today", Math.round(portfolioToday * 100.0) / 100.0, "events", events);
    }

    /**
     * Totale per categoria e per mese negli ultimi N mesi (tabella pivot di Analytics, split inclusi).
     * Comprende anche le categorie escluse da budget e report, marcate dalla colonna `excluded`:
     * qui non si somma fra categorie, quindi non c'è un totale da proteggere. Categorie / Mese le
     * mette in blocchi propri, fuori dai totali di Uscite ed Entrate; Andamento Categoria ne
     * mostra una alla volta. È lì che si segue nel tempo un movimento escluso, come i prestiti.
     */
    public List<Map<String, Object>> getCategoryMonthTable(int months) throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
        java.time.LocalDate start = java.time.LocalDate.now()
                .withDayOfMonth(1).minusMonths(months - 1);
        String sql = """
            WITH cat_amounts AS (
                SELECT t.category_id, t.date, t.amount FROM transactions t
                WHERE t.category_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND t.date >= ? AND t.type IN ('expense','income')
                UNION ALL
                SELECT ts.category_id, t.date, ts.amount FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE t.date >= ? AND t.type IN ('expense','income')
            )
            SELECT c.id, c.name, c.type, c.color, c.icon,
                   c.parent_id, p.name AS parent_name,
                   COALESCE(c.excluded_from_budget,0) AS excluded,
                   strftime('%Y-%m', ca.date) AS ym,
                   SUM(ABS(ca.amount)) AS total
            FROM cat_amounts ca
            JOIN categories c ON ca.category_id = c.id
            LEFT JOIN categories p ON c.parent_id = p.id
            GROUP BY c.id, ym ORDER BY c.type, COALESCE(p.name, c.name), c.parent_id NULLS FIRST, c.name, ym
            """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, start.toString());
            ps.setString(2, start.toString());
            return toList(ps.executeQuery());
        }
        } finally {
            endQuery();
        }
    }

    /** Confronto categorie/macrocategorie tra due periodi (report "Confronto Periodi").
     *  Somma per categoria (uscite ed entrate, split inclusi) il totale in [fromA,toA] e in [fromB,toB].
     *  groupBy = "parent": aggrega alla macrocategoria radice (le figlie confluiscono nel parent,
     *  i parent senza figlie restano sé stessi); "category": una riga per ciascuna categoria.
     *  Restituisce righe con { id, name, type, color, icon, parent_name, parent_id, total_a, total_b,
     *  oneoff_a, oneoff_b }.
     *  parent_id serve al drill-down del report: con groupBy="category" permette di riagganciare
     *  ogni categoria alla riga macro corrispondente senza dover confrontare i nomi.
     *  <p>
     *  oneoff_a/oneoff_b sono la quota di total_a/total_b che arriva da movimenti marcati
     *  straordinari: NON sono sottratti dai totali (i soldi si sono mossi davvero — vedi
     *  {@link #notOneoff(String)}), servono all'UI per segnalare le voci in cui un salto grosso
     *  fra i due periodi è spiegato da un episodio isolato e non da un cambio di abitudine. */
    public List<Map<String, Object>> getCategoryComparison(
            String fromA, String toA, String fromB, String toB, String groupBy) throws SQLException {
        Connection c = beginQuery();  // guardia: l'auto-release non chiude finché non facciamo endQuery()
        try {
        // Chiave di raggruppamento: per "parent" usiamo la radice gerarchica (COALESCE(parent_id, id)),
        // così una categoria figlia viene sommata sotto la sua macrocategoria; per "category" la categoria stessa.
        boolean byParent = "parent".equals(groupBy);
        // Espressione periodo: 1 se la data cade in [from,to], 0 altrimenti. Somma condizionale su ABS(amount).
        // Il flag "straordinario" si valuta UNA volta per movimento dentro la CTE, non nei CASE
        // della SELECT: là girerebbe due volte per riga (una per periodo). Sui movimenti con split
        // il tag sta sulla transazione madre, quindi si legge da t.id in entrambi i rami dell'UNION.
        String sql = """
            WITH cat_amounts AS (
                SELECT t.category_id, t.date, t.amount, %s AS oneoff FROM transactions t
                WHERE t.category_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM transaction_splits ts WHERE ts.transaction_id = t.id)
                  AND %s
                  AND t.type IN ('expense','income')
                UNION ALL
                SELECT ts.category_id, t.date, ts.amount, %s AS oneoff FROM transactions t
                JOIN transaction_splits ts ON ts.transaction_id = t.id
                WHERE %s
                  AND t.type IN ('expense','income')
            )
            SELECT %s AS id, %s AS name, %s AS type, %s AS color, %s AS icon, %s AS parent_name, %s AS parent_id,
                   SUM(CASE WHEN ca.date >= ? AND ca.date <= ? THEN ABS(ca.amount) ELSE 0 END) AS total_a,
                   SUM(CASE WHEN ca.date >= ? AND ca.date <= ? THEN ABS(ca.amount) ELSE 0 END) AS total_b,
                   SUM(CASE WHEN ca.oneoff AND ca.date >= ? AND ca.date <= ? THEN ABS(ca.amount) ELSE 0 END) AS oneoff_a,
                   SUM(CASE WHEN ca.oneoff AND ca.date >= ? AND ca.date <= ? THEN ABS(ca.amount) ELSE 0 END) AS oneoff_b
            FROM cat_amounts ca
            JOIN categories c ON ca.category_id = c.id
            LEFT JOIN categories p ON c.parent_id = p.id
            LEFT JOIN categories root ON COALESCE(c.parent_id, c.id) = root.id
            WHERE ca.date >= ? AND ca.date <= ?
            GROUP BY %s
            HAVING total_a > 0 OR total_b > 0
            """.formatted(
                isOneoff("t"), countsInBudget("t.category_id"),
                isOneoff("t"), countsInBudget("ts.category_id"),
                byParent ? "COALESCE(c.parent_id, c.id)"        : "c.id",
                byParent ? "COALESCE(p.name, c.name)"           : "c.name",
                byParent ? "COALESCE(root.type, c.type)"        : "c.type",
                byParent ? "COALESCE(root.color, c.color)"      : "c.color",
                byParent ? "COALESCE(root.icon, c.icon)"        : "c.icon",
                byParent ? "NULL"                               : "p.name",
                byParent ? "NULL"                               : "c.parent_id",
                byParent ? "COALESCE(c.parent_id, c.id)"        : "c.id");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            // Pre-filtro sull'unione dei due intervalli [min(from), max(to)] per ridurre le righe
            // prima del GROUP BY (i due periodi possono anche non essere contigui: qualche riga
            // fuori dai due range può passare il pre-filtro, ma i CASE la contano comunque 0).
            String minFrom = fromA.compareTo(fromB) <= 0 ? fromA : fromB;
            String maxTo   = toA.compareTo(toB)     >= 0 ? toA   : toB;
            ps.setString(1, fromA); ps.setString(2, toA);   // total_a
            ps.setString(3, fromB); ps.setString(4, toB);   // total_b
            ps.setString(5, fromA); ps.setString(6, toA);   // oneoff_a
            ps.setString(7, fromB); ps.setString(8, toB);   // oneoff_b
            ps.setString(9, minFrom); ps.setString(10, maxTo);  // pre-filtro grossolano (indice su date)
            return toList(ps.executeQuery());
        }
        } finally {
            endQuery();
        }
    }
}
