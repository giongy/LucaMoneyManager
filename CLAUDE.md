# LucaMoneyManager — Contesto progetto

App di gestione finanze personali sviluppata da Luca per uso personale.
Due piattaforme: **desktop (primaria)** e **Android (secondaria)**, database SQLite condiviso via OneDrive.

### Dove sta la documentazione

| File | Cosa contiene |
|---|---|
| `CLAUDE.md` (questo) | Contesto, convenzioni e **invarianti da non violare**. Resta in root: è quello che viene caricato in automatico. |
| `README.md` | Presentazione pubblica su GitHub (in inglese). Resta in root per convenzione. |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Mappa del flusso: avvio, bridge, router, DB, tray, WebServer, build. Da leggere prima di toccare il codice. |
| [docs/AUDIT_JAVA_2026-07.md](docs/AUDIT_JAVA_2026-07.md) | Audit dei 52 finding Java + rilettura indipendente. **Storico, non aggiornare** |
| [docs/AUDIT_ROBUSTEZZA_JAVA.md](docs/AUDIT_ROBUSTEZZA_JAVA.md) · [docs/AUDIT-RESOURCES.md](docs/AUDIT-RESOURCES.md) | Altri audit datati. Stessa regola: sono fotografie, non documentazione viva. |

⚠️ I file `AUDIT*` sono **registri storici**: descrivono lo stato a una certa data e vanno letti come
tali. La documentazione da tenere aggiornata è solo questa terna: `CLAUDE.md`, `README.md`,
`docs/ARCHITECTURE.md`.

Un file `DISEGNO_*` può comparire mentre un lavoro grosso è in corso: è la **fonte unica** finché
resta aperto, e a lavoro chiuso le sue invarianti migrano qui, il flusso in `ARCHITECTURE.md`, e
il file **si elimina**. È quello che è successo a `DISEGNO_CRONOLOGIA.md` con la 1.26.0: quel
documento è vissuto cinque fasi ed è servito proprio perché aveva una scadenza — un progetto che
sopravvive al lavoro che descrive diventa un secondo posto dove cercare la verità.

---

## Piattaforme

### Desktop
- **Linguaggio:** Java 25, Maven 3.x
- **UI:** JCEF v152 (Chromium embedded) + Swing per dialogs/titlebar/splash
- **Frontend:** Vanilla JS puro (`src/main/resources/web/`, modulare in `js/pages/*.js`), no React/Vue
- **Versione:** 1.26.1 — output `target/moneymanager-1.26.1.jar` (fat JAR, web/ esclusa)
- **Web assets:** serviti da filesystem (cartella `web/` accanto al `.exe` in produzione, `target/classes/web/` in IDE)
- **DB path:** `%APPDATA%\LucaMoneyManager\data.db` (`%APPDATA%` = `...\Roaming`)
- **Due registri distinti, in due posti diversi** — vedi "I due registri e OneDrive"
- **Build:** `mvn package` oppure `tools\build\build.bat`

### Android
- **Linguaggio:** Kotlin (Java 21 compat), Gradle Kotlin DSL
- **UI:** AndroidX + Material Design 3, min SDK 26, target SDK 35
- **App ID:** `com.example.luca_wallet`, versione 2.1 (versionCode 3)
- **Path:** `mobile/android/`
- **OneDrive:** via **Microsoft Graph** (MSAL), non attraverso l'app OneDrive — vedi "Android" in fondo
- **CI/CD:** GitHub Actions — APK firmato automatico su push a master (release `latest`, asset `app-release.apk`). Niente SDK Android in locale: compila solo la CI

---

## Architettura desktop

```
JS Frontend (js/pages/*.js, 14 moduli)
    ↓  cefQuery (payload JSON in Base64)      ↑ stessa API anche via HTTP LAN (WebServer)
Bridge.java (~1130 LOC) — dispatch 145 operazioni (+4 dialog nativi fuori dispatch)
    ↓
Database.java (~7070 LOC) — tutte le query JDBC, schema, transazioni
    ↓            ↘ classi di dominio: Giornale (~1060), Manutenzione (~160)
SQLite  ← 57 trigger di cattura scrivono il giornale a ogni modifica
```

**Classi Java:** `App` (entry point), `MainWindow` (Swing + JCEF), `Bridge` (dispatch JS↔Java), `Database` (JDBC), `Settings` (preferenze utente), `IconFactory` (icona app + tray per stato DB), `SplashWindow` (splash Swing 70%×70%, fade 350ms), `TrayManager` (system tray), `SingleInstance` (lock istanza unica), `WebServer` (serve web/ da filesystem + bridge LAN), `Giornale` (cronologia delle operazioni: confine del gesto, trigger di cattura, annullamento), `Manutenzione` (il blocco backup → potatura → compattazione, e il backup obbligatorio prima dello svecchiamento), `ContextMenuHandler` (menu tasto destro nativo: modifica/zoom/devtools)

**Moduli JS pagine** (LOC indicativi): `analytics` (3915), `portfolio` (2100), `budget` (1985), `settings` (1590), `transactions` (1470), `dashboard` (1460), `scheduled` (1075), `accounts` (825), `cronologia` (535), `notes` (360), `categories` (320), `forecasts` (240), `ranges` (195), `tags` (105)

**Moduli JS di supporto** (non pagine, caricati prima): `bridge` (`callJava` + oggetto `api`), `utils` (formattazione, `evalAmount`, colori grafici per tema), `calculator` (calcolatrice nei campi importo), `ui-shell` (modali, drag titlebar, maniglie di resize), `router` (`navigate`/`renderPage`), `sidebar`, `init` (bootstrap).

### Dove va la logica — regola per tutto il codice nuovo

`Bridge` e `Database` sono i due posti dove finisce qualsiasi cosa, se nessuno lo impedisce. La
regola, da applicare **ogni volta** che si aggiunge qualcosa:

- **`Bridge` è un adattatore.** Un `case` legge i parametri, chiama **un** metodo, restituisce
  il risultato. Se serve un `if` che decide qualcosa sui dati (una guardia, una regola, passi
  che devono restare insieme), va **sotto** il Bridge: messa lì, una guardia protegge solo le
  chiamate che passano da lì, e una seconda via d'ingresso (uno strumento in `tools/`, un job)
  la salterebbe senza saperlo. L'esempio da non ripetere era il backup obbligatorio prima di
  `archiveTransactions`, che stava nel `case`: dalla 1.26.0 è in `Manutenzione.svecchia()`,
  dove non lo si può aggirare, e il `case` è tornato a leggere gli id e chiamare un metodo.
- **`Database` è persistenza**: SQL, transazioni, schema, migrazioni. Prima di aggiungere un
  metodo, la domanda: *è una query, o è una regola di dominio (un calcolo, una decisione, una
  sequenza di operazioni)?* Le regole vanno in una **classe di dominio** dello stesso package,
  che usa gli helper di `Database` (`queryList`, `queryOne`, `execute`, `executeRaw`,
  `executePlain`, `inTx` — visibili al package dalla 1.26.0, quando è arrivata la prima classe
  di dominio: `Giornale`) e **non tocca mai `conn`**: così le regole della connessione qui sotto
  restano in un posto solo. Le classi di dominio sono due: `Giornale` (cattura e annullamento)
  e `Manutenzione` (backup, potatura, compattazione). Il taglio fra le due e `Database` è
  sempre lo stesso: **la regola sta nella classe di dominio, il meccanismo in `Database`** —
  *quando* fare un backup e cosa succede se fallisce è regola, *come* si produce un `.bak` è
  meccanismo.
- **Il codice esistente si sposta un dominio alla volta, in un commit che non cambia nessun
  risultato**: `confronta-query.ps1` identico e, per il portafoglio, `test-titoli.ps1` verde,
  prima e dopo. Mai spostamento e modifica di comportamento nello stesso commit: una differenza
  di risultato non direbbe più se viene dallo spostamento o dalla modifica.

### Connessione DB — invariante da rispettare

`Database` usa **una sola `Connection`**, condivisa da più thread: thread UI di JCEF, virtual thread del `WebServer` e dei dialog async, EDT Swing (tray/iconify/backup), thread del timer di auto-release. Le **letture** non sono serializzate; le **scritture** sì, dalla 1.26.0. Le quattro regole che tengono in piedi il tutto:

1. `conn` si legge e si scrive **solo** sotto il lock di `Database` (`synchronized`);
2. la connessione si chiude **solo** da `close()` — unico punto, che aggiorna anche la baseline mtime/size per il rilevamento delle modifiche esterne;
3. `close()` **non chiude** se `activeQueries > 0`; ci penserà l'auto-release, riprogrammato da `endQuery()`;
4. le scritture passano tutte da `lockScrittura`, tenuto per l'**operazione intera** (dalla prima scrittura alla fine della richiesta), non per il singolo statement.

Le query girano deliberatamente **fuori** dal lock (per non serializzarle): è per questo che serve il contatore `activeQueries` oltre al `synchronized`. L'operazione lo tiene alzato per tutta la sua durata, non solo per i singoli statement.

⚠️ **Ordine di acquisizione, non negoziabile: `lockScrittura` PRIMA del monitor di `Database`, mai
il contrario.** Un metodo `synchronized` che poi prendesse il lock si bloccherebbe contro chi
tiene il lock e aspetta il monitor (`beginQuery`, `close`, …). È il motivo per cui `reconnect`,
`backup`, `restoreBackup` e `withExclusiveAccess` sono divisi in un **guscio pubblico che prende
il lock** e un corpo privato `synchronized`: prima l'esclusione fra backup e scritture la dava il
solo `synchronized` condiviso con `inTx`, che ora non è più `synchronized`.

⚠️ Aggiungendo un metodo che tocca `conn`, rispetta le regole: violarle produce corruzione dati silenziosa (transazione committata a metà) o una connessione orfana che tiene il lock su OneDrive per sempre.

### Transazioni: l'unità è il gesto, non lo statement (1.26.0)

La transazione SQLite **non la apre più `inTx`**: la apre l'**operazione**, alla prima scrittura
della richiesta, e la chiude il confine della richiesta in `Bridge.dispatch`. Conseguenze:

- una richiesta che fallisce a metà **annulla tutto il gesto** (prima poteva lasciare committate
  le scritture già fatte) — cambio di comportamento voluto;
- `inTx` è diventato un **`SAVEPOINT` annidato** dentro quella transazione. ⚠️ Renderlo un no-op
  sarebbe un bug: `importPending` cattura l'eccezione riga per riga e prosegue, quindi senza
  savepoint una riga fallita a metà lascerebbe le sue scritture parziali nella transazione
  esterna, col `catch` a nasconderle;
- una scrittura **fuori** da una richiesta dichiarata (avvio, uno strumento in `tools/`) apre
  un'operazione **implicita** per singolo statement. È il comportamento sicuro — nessuna riga
  resta orfana — ma è anche il motivo per cui un ciclo di scritture lanciato da uno strumento
  produce una riga di cronologia per statement. In produzione non capita: ogni via d'ingresso
  passa dal Bridge.

### I due registri e OneDrive (1.26.0)

Sono due, con due destini diversi. La differenza non è cosmetica: uno vive dentro il file
sincronizzato, l'altro no.

| registro | dove | chi scrive | cosa contiene |
|---|---|---|---|
| **il giornale** (`op_log` + `change_log`) | **dentro il `.db`**, quindi su OneDrive | i 57 trigger di cattura e `Giornale` | **cosa ha fatto l'utente**, con sotto le righe di dati per annullarlo |
| `app.log` | **`%APPDATA%\LucaMoneyManager\`**, fuori da OneDrive | `System.err`/`System.out` dirottati da `App.redirectLog()` | **cosa ha fatto il programma**: avvio, errori, query lente, avvisi `[Giornale]` |

Il terzo file, `<nomedb>.log` (es. `luca.log`), **non viene più scritto né letto**. Dalla 1.26.0
l'app smette di scriverlo; da questa versione non lo legge nemmeno più — il pulsante
**Cronologia → 📜 Archivio** e tutto ciò che gli stava dietro (`readLog`, `openLogFolder`,
`Giornale.getLogFile`) sono stati tolti, perché la storia che contiene è quella di un altro
programma e non serve più. Il file resta dov'è: l'app non cancella file suoi, lo elimina
l'utente se vuole. Effetto collaterale gradito: un file sincronizzato in meno,
che OneDrive ricaricava **per intero a ogni riga scritta**.

⚠️ **`app.log` non torna accanto al DB.** È diagnostica pura, non ha motivo di essere
sincronizzata, e il suo stream resta aperto quanto il processo: stando su OneDrive era l'unico
file della cartella non rinominabile né eliminabile mentre l'app girava (`FileOutputStream` non
concede `FILE_SHARE_DELETE` — leggibile sì, quindi l'upload passava, ma non sostituibile in
direzione download). Il path si ricava da `dataDir`, mai da `db.path`: nel `Bridge` sono
**quattro** i punti che lo usano (`getSettings`, `openAppLog`, `clearAppLog`, `appLogErrors`).

⚠️ **Nel giornale non si scrivono eventi di sfondo.** Vale oggi come valeva per il vecchio
`.log`, e per lo stesso motivo: il giornale sta **dentro il `.db`**, e ogni scrittura costa a
OneDrive il ricaricamento del file intero (nessun delta su file piccoli). Ci va solo ciò che
l'utente ha davvero fatto. Gli eventi automatici che si mordevano la coda erano tre —
`DB TOCCO ESTERNO` e `DB MODIFICATO ESTERNAMENTE` in `ensureOpen()` (OneDrive tocca il `.db` →
l'app scrive → OneDrive deve ricaricare) e `DB IDLE-RELEASE` in `scheduleIdleRelease()` (una riga
a ogni rilascio del lock, cioè proprio mentre OneDrive prova a sincronizzare). Non sono tornati e
non devono tornare.

> **Regola per chi aggiunge un evento di sistema: va su `app.log`, mai nel giornale.**
> `app.log` non è sincronizzato, quindi segnalare non costa niente a nessuno.

⚠️ **È sparita solo la scrittura, non la logica.** I due rami di `ensureOpen()` restano e devono
restare: consumano l'evento (`lastClosedMtime/Size = -1`) e fanno partire
`externalChangeCallback`, cioè il refresh del frontend dopo una sync vera.

⚠️ **Un evento di sistema non deve far scattare il backup all'uscita.** Prima ci si arrivava per
un'altra strada (i due eventi di `ensureOpen()` non erano in `SYSTEM_ACTIONS`, quindi un tocco
esterno contava come modifica di sessione). Oggi la difesa è nel tipo: `hasChanges()` è
`SELECT EXISTS(… WHERE id > soglia AND tipo='utente')`, e `tipo` vale `'utente'` solo se
l'operazione ha un'annotazione **e** arriva da `desktop`/`lan` **e** non è marcata
`logSistema`. Avvio, manutenzione e importazioni restano `'sistema'` perché girano con
`origine='avvio'`, e non fanno backup a vuoto.

⚠️ **Etichetta e tipo erano legati, e non sono la stessa domanda.** Senza annotazione la riga
di cronologia mostra il **nome del metodo del Bridge** (`updateStockPrice`, in inglese e senza
dettaglio); ma appena la si annota l'operazione diventa `'utente'` e fa scattare il backup.
«Cosa è successo» va scritto **sempre**, «vale un backup» no: è per questo che esiste
`Giornale.logSistema()`, che annota **e** tiene `tipo='sistema'`. Il caso che l'ha imposto sono
i prezzi di mercato — dati veri che cambiano, ma **ri-scaricabili con un clic**: contarli come
modifiche farebbe sì che una sessione in cui si aggiornano solo i prezzi si mangi uno slot
della rotazione a `backup.max` copie, buttandone fuori una più vecchia e davvero diversa.

### L'ora: un orologio solo (v28)

Nel DB c'erano **due orologi**, e lo si vedeva in cronologia: la stessa riga diceva che il gesto
era delle **18:46** e che il `created_at` della transazione appena creata era delle **16:46**.
Nessuno dei due era sbagliato — erano due fusi. `op_log.ts` lo scrive Java in ora locale; il
`DEFAULT` delle colonne era `CURRENT_TIMESTAMP`, che in SQLite è **sempre UTC e non è
configurabile**.

> **La regola: ogni timestamp del DB è in ora locale, nel formato `yyyy-MM-dd HH:mm:ss`.**
> Da Java si scrive con `Database.adesso()`, dallo schema con
> `DEFAULT (datetime('now','localtime'))`. Sono la stessa ora e lo stesso formato, quindi si
> possono confrontare fra loro.

⚠️ **L'unica eccezione è `sync_meta.last_modified`**, che resta `Instant` UTC: lì non si sta
datando un gesto da leggere, si confronta un istante fra due dispositivi che possono stare in
fusi diversi — e `Instant.toString()` finisce con la `Z`, quindi *dice* di essere UTC. Era
`CURRENT_TIMESTAMP` a essere ambiguo, non l'UTC in sé.

⚠️ **I valori già scritti restano in UTC, ed è voluto.** Sono ciò che erano; riscriverli
sposterebbe anche i `created_at` sintetici delle righe importate dal programma precedente (tutte
a mezzanotte del 1° gennaio), cioè falsificherebbe un dato che non significa niente. La colonna
è quindi mista al confine della migrazione: conta per `created_at`, che nessuna query confronta
con «adesso», e non per `op_log.ts`, che è sempre stato locale.

⚠️ **La v28 riscrive il testo dello schema, non le tabelle.** SQLite non sa cambiare un `DEFAULT`
con `ALTER TABLE`, e la via ufficiale (tabella nuova, copia, `DROP`, rinomina, indici e trigger
da rifare) costerebbe la riscrittura dell'**intero file** — su OneDrive un ricaricamento
completo — più la conservazione a mano di indici, `sqlite_sequence` e ordine delle colonne, che
su un DB migrato dalla v20 **non** è quello di `initSchema`. Il `DEFAULT` vive però solo nel
testo della `CREATE TABLE`: `migraTimestampLocali()` riscrive quello con
`PRAGMA writable_schema`, e dati, indici, trigger e contatori restano dove sono.

È l'attrezzo più affilato del progetto — un testo malformato lì dentro rende il DB illeggibile —
e le tre difese non sono ornamentali: **(1)** il testo nuovo si prova prima creando una tabella
usa-e-getta, così un rifiuto del parser arriva mentre `sqlite_master` è ancora intatto;
**(2)** tutto sta nella transazione dell'avvio, quindi un fallimento a metà annulla anche il
resto; **(3)** `integrity_check` prima che quella transazione si chiuda. E il
`PRAGMA schema_version` finale non è cosmetico: invalida lo schema che la connessione tiene in
memoria, senza il quale **proprio l'avvio che migra** continuerebbe a scrivere in UTC fino al
riavvio successivo.

⚠️ **Un fallimento qui deve propagare**, a differenza degli `ALTER` idempotenti delle migrazioni
precedenti (tutti in `try/catch` ignorato): timbrare la v28 su una migrazione non riuscita
significherebbe non riprovarla mai più, lasciando i due orologi per sempre.

Lo difende il gruppo **`UN OROLOGIO SOLO`** di `test-giornale.ps1`: un gesto vero, e l'ora del
gesto deve coincidere col `created_at` della riga che ha creato.

### Il giornale delle operazioni (1.26.0, schema v27)

> **`op_log` è il gesto** — una riga, in italiano, quella che l'utente legge.
> **`change_log` sono le conseguenze sui dati** — n righe, in JSON, la riga *com'era prima*.
> Una si **legge**, l'altra si **esegue** a ritroso per annullare.

Esempio vero: elimini la transazione 2146 → **una** riga in `op_log`
(«TRANSAZIONE ELIMINATA · id:2146 · 34,52 · Contanti») e **quattro** in `change_log` (la
transazione, due split e un tag: le tre figlie arrivano dalle `ON DELETE CASCADE`).

**La cattura non sta nei metodi di scrittura**, sta in **57 trigger generati** (19 tabelle × 3)
dall'elenco unico `Giornale.TABELLE`. Un metodo di scrittura nuovo è journalato senza che nessuno
se ne debba ricordare. Le ~85 chiamate `logger.log("ETICHETTA", "campo:val", …)` sparse in
`Database` **non** catturano i dati: annotano soltanto l'etichetta e il dettaglio che l'utente
leggerà.

⚠️ **I trigger catturano anche le righe eliminate dalle `ON DELETE CASCADE`** — verificato su
SQLite 3.53.2 e riverificato su 3.54.1 (gruppo «un gesto con le sue figlie» di
`test-giornale.ps1`, da rilanciare a ogni aggiornamento di `sqlite-jdbc`), senza `recursive_triggers`. È il punto su cui si regge tutto: senza, annullare la
cancellazione di una transazione ne restituirebbe il **guscio senza split né tag**, con saldi
plausibili e totali per categoria sbagliati.

#### Le invarianti da non violare

1. **Ogni tabella di dati è journalata**, e lo garantisce la **guardia di allineamento**
   all'avvio, non la memoria di chi aggiunge una tabella: `allineaTrigger()` genera il testo
   atteso dei trigger e lo confronta con `sqlite_master`. Identici → **non scrive niente** (avvio
   a scrittura zero); diversi → `DROP` + `CREATE` dei soli divergenti. Una tabella nuova fuori
   dall'elenco diventa una riga in `app.log`, non un silenzio.
2. **Un'operazione senza righe di `change_log` non lascia traccia**, nemmeno se ha
   un'annotazione. Il giornale non deve mai trasformare un non-evento in una scrittura: vale per
   `ensureSystemTags` su un DB a posto, per `syncCardSettlements` con l'importo già giusto, per
   un `UPDATE` che non trova righe.
3. **Un solo scrittore per volta.** `op_id` si assegna alla fine con
   `UPDATE change_log SET op_id=? WHERE op_id IS NULL`: due operazioni concorrenti (thread UI di
   JCEF + virtual thread del `WebServer`) si ruberebbero le righe a vicenda. Lo impedisce
   `lockScrittura`, tenuto per l'operazione intera.
4. **`inTx` annidato usa `SAVEPOINT`**, mai un no-op — vedi "Transazioni: l'unità è il gesto".
5. **`op_log.annulla_op` e `annullata_da` sono `ON DELETE SET NULL`**, mai `CASCADE`: con
   `CASCADE`, potare un'operazione vecchia porterebbe via **anche l'operazione recente che l'ha
   annullata**, cioè la potatura mangerebbe in avanti invece che all'indietro.
   **`change_log.op_id` è invece `ON DELETE CASCADE`**: è ciò che rende la potatura una `DELETE`
   sola su `op_log`, con le due retention allineate per costruzione e non per disciplina.
6. **Niente `AUTOINCREMENT`** su `op_log` e `change_log`. È la lezione di `ensureSystemTags`: su
   una tabella `AUTOINCREMENT` il contatore in `sqlite_sequence` avanza anche per una riga poi
   scartata, e quella è una pagina scritta — cioè un ricaricamento OneDrive del file intero.
7. **L'annullamento è atomico e usa `PRAGMA defer_foreign_keys=ON`.** Reinserire una figlia prima
   della madre violerebbe la chiave esterna; con le verifiche rimandate al commit l'ordine smette
   di contare, e un annullamento davvero incoerente fallisce **in blocco**, senza lasciare niente
   a metà. L'alternativa (ordinare le tabelle per grafo delle FK) sarebbe una seconda fonte di
   verità da tenere allineata.
8. **L'annullamento è a sua volta un'operazione**: scrive la propria riga in `op_log` e le proprie
   righe in `change_log`. Da cui il **redo gratis** (rifare un gesto è la stessa identica
   meccanica, a ritroso di un anello più in là) e il fatto che **la storia non si riscrive mai**:
   nessuna riga sparisce, se ne aggiungono.
   ⚠️ **Ma un annullamento non si annulla**: `Giornale` rifiuta `annulla` e `annullaACatena` su
   una riga con `annulla_op` non nullo, e la pagina non le dà pulsanti. Vedi «L'interruttore
   sul gesto» sotto: la meccanica resta, l'unica porta è la riga del gesto vero.
9. **L'elenco delle chiavi `app_settings` escluse è di esclusione, non di inclusione**
   (`CHIAVI_VOLATILI`: `tx.range`, `cf.range`, `proj.`, `fc.`, `portfolio.active_only`, cioè
   stato di navigazione riscritto a ogni clic). Una preferenza nuova viene journalata per
   default: fa rumore, che è visibile e innocuo. Con un elenco di inclusione verrebbe dimenticata
   e perderebbe l'annullamento **in silenzio**.

#### I tre controlli prima di annullare

⚠️ **Sono tre domande indipendenti: nessuna copre le altre.** Il primo disegno ne aveva una sola,
e quattro scenari provati sui dati veri hanno mostrato che non basta.

| | domanda | come |
|---|---|---|
| **1. conflitti in avanti** | qualcuno ha toccato queste righe **dopo** di me? | le `(tabella, chiave)` cercate fra le righe di operazioni successive ancora `attiva` |
| **2. dipendenze** | le righe che rimetto puntano a righe **che esistono ancora**? | il grafo delle chiavi esterne (`pragma_foreign_key_list`) su ogni riga da reinserire |
| **3. coerenza** | la realtà corrisponde a ciò che il giornale si aspetta? | per `D` la riga non deve esistere, per `U`/`I` deve esistere |

Il caso che ha imposto il controllo 2: *cancello una transazione con un tag, poi cancello il tag,
poi annullo*. Il controllo 1 non se ne accorge — la riga `transaction_tags` era già sparita,
quindi la cancellazione del tag non l'ha mai toccata — e l'annullamento fallirebbe al commit con
un opaco `FOREIGN KEY constraint failed`. Il giornale sa invece **di chi è la colpa**: la riga `D`
che ha eliminato il tag è lì, con la sua operazione.

⚠️ **Nel controllo 2 le righe che l'annullamento sta rimettendo nello stesso lotto contano come
presenti.** Senza questa eccezione *ogni* annullamento di una cancellazione verrebbe rifiutato: le
figlie puntano sempre a una madre che in quel momento non c'è ancora.

⚠️ **Il controllo 3 va simulato in sequenza, non valutato riga per riga.** Dentro una sola
operazione la stessa riga può essere toccata più volte (`updateTransaction` riscrive i tag
cancellandoli e reinserendoli, quindi la stessa chiave compare come `I` e come `D`). Valutandole
isolatamente, la `D` direbbe «esiste già» e **ogni modifica con tag o split risulterebbe non
annullabile**.

#### Le due strade larghe, quando il rifiuto è legittimo

Se i tre controlli dicono di no, restano due modi di allargare il gesto — e **non sono lo stesso
in due misure**: rispondono a due domande diverse, e la differenza sta in *quali* operazioni
finiscono nell'insieme.

| | `annullaACatena` | `riportaA` |
|---|---|---|
| insieme | **l'insieme minimo** di chi blocca, calcolato all'indietro (`bloccantiTransitivi`) | **tutto** ciò che sta da lì in poi (`id >= ?`) |
| in cronologia | «annullate N operazioni», una riga sola | idem |

⚠️ **L'insieme di `riportaA` comprende anche le operazioni già annullate, e non è un dettaglio:
è la differenza fra funzionare e no.** Filtrare per `stato='attiva'` sembra ovvio — disfare
qualcosa che è già stato disfatto non ha senso — ma salta **anelli in mezzo alla catena** e
rompe il replay a ritroso. Caso vero, arrivato dall'uso: una nota eliminata (#6), rimessa
annullando (#7), rieliminata a mano (#8), rimessa di nuovo annullando (#9). Le attive sono solo
#7 e #9 — i due annullamenti — e **tutte e due la inseriscono**: disfarle in fila significa
cancellare la riga due volte, e la seconda volta non c'è più. (Oggi il secondo colpo a vuoto
viene assorbito come un'**eco**, vedi sotto, quindi il sintomo non è più un rifiuto ma una nota
che resta cancellata.) Con tutte e quattro gli inversi si alternano
(cancella, inserisci, cancella, inserisci) e si arriva esattamente a prima di #6. È il motivo
per cui `annullaInsieme` prende `intervalloCompleto`: solo su un intervallo chiuso è lecito
includere le annullate, mentre l'annullamento singolo continua a rifiutarle. Lo difende lo
scenario `RIPORTA INDIETRO CON ANNULLAMENTI IN MEZZO` di `test-annulla.ps1`.

⚠️ **L'insieme di `riportaA` è chiuso per costruzione, quindi non può avere conflitti:** chi
annulla è sempre più recente di ciò che annulla, quindi se un'operazione è nell'intervallo ci
sono dentro anche tutti i suoi annullamenti, e fuori non resta niente che abbia toccato quelle
righe dopo.

⚠️ **Il rifiuto non propone la strada che si sta già percorrendo.** Suggerire «riporta il
database a prima di qui» a chi ha appena chiesto proprio quello fa sembrare l'app rotta: è
successo davvero, e `cronMostraRifiuto` riceve quindi il `metodo` per cambiare titolo e via
d'uscita. Quando la strada larga è già stata tentata non ce n'è una più larga da offrire — il
giornale non riesce a descrivere quel punto, e ciò che resta è un **punto di ripristino**, che
sta lì accanto sulla stessa linea del tempo.

#### Due errori nel combinare più operazioni, trovati testando a mano le combinazioni strane

Il primo disegno di `annullaInsieme` bastava per un'operazione sola o per una catena di modifiche
che cambiano *valore* nel tempo (due modifiche consecutive, per esempio). Due sessioni di prove
esplorative — non gli scenari scritti a mano, proprio provando a rompere l'app — hanno trovato
due modi in cui **combinare più operazioni** rompe il meccanismo, entrambi con un rifiuto opaco
al posto del risultato giusto.

1. ⚠️ **Un'eco fra due operazioni dell'insieme non è un conflitto.** Capita nel ping-pong
   annulla → ripeti → annulla: annullo un'operazione, annullo quell'annullamento (ripeti), e
   provo a riannullare l'originale insieme al suo blocco (`annullaACatena`). Le due operazioni
   nell'insieme — quella originale e il ripeti — hanno lo **stesso identico effetto in avanti**
   (stessi split, stessi tag): combinarle chiede di rifare la stessa mossa due volte sulle
   stesse righe, e il controllo 3 la scambiava per un'incoerenza vera («una riga che
   l'annullamento dovrebbe eliminare non esiste più» o «dovrebbe ricreare esiste già»). Si
   riconosce dallo **stesso verso ripetuto sulla stessa chiave**: dentro una singola operazione i
   due tocchi hanno sempre verso opposto (sopra, il caso di `updateTransaction` con I e D), quindi
   questo non scatta mai per errore su quel caso. Una `I` ripetuta si assorbe sempre (non c'è
   niente da confrontare: eliminare una riga già sparita è innocuo); una `D` ripetuta si assorbe
   **solo se la riga rimessa è la stessa** — se cambia, è un conflitto vero e resta rifiutato.
   Difeso da `ANNULLA A CATENA DOPO UN REDO` in `test-annulla.ps1`.
2. ⚠️ **Le dipendenze di una riga non contano se la riga stessa non sopravvive al lotto.** Una
   categoria creata e sposta-ed-eliminata **tutta dentro la finestra** di `riportaA`, usata da
   una transazione anch'essa nata e poi spostata dentro la stessa finestra: il controllo 2
   rifiutava («categories NNN che non esiste più») guardando la riga `U` che rimetterebbe la
   transazione sulla vecchia categoria — quella categoria, nata e morta nella finestra, nel
   simulato finale è correttamente assente. Ma quella `U` non conta: la transazione stessa nasce
   nella finestra, quindi sparisce del tutto per l'annullamento del proprio `INSERT` — la sua
   colonna non sopravvive a nessuno. Il controllo 2 ora salta le dipendenze di una riga il cui
   stato finale, nello stesso `simulato` già calcolato dal controllo 3, è comunque «sparita».
   Difeso da `RIPORTA INDIETRO CON UNA CATEGORIA NATA E MORTA NELLA FINESTRA`.

In entrambi i casi la correzione riusa `simulato` — la mappa che il controllo 3 già calcola per
sapere se una riga esiste — invece di aggiungere una seconda fonte di verità sullo stato finale
di una riga.

#### Due errori già pagati, da riconoscere se ricompaiono

1. ⚠️ **`INSERT OR REPLACE` per rimettere una riga modificata distrugge le figlie.** È il modo
   ovvio di scrivere l'inverso di una `U` e sembra equivalente a un `UPDATE`. Non lo è: `REPLACE`
   **cancella** la riga in conflitto prima di reinserirla, e quella cancellazione fa scattare le
   `ON DELETE CASCADE`. Misurato: la madre torna perfetta, le due figlie spariscono — cioè
   annullare la modifica di una transazione la restituiva **senza split e senza tag**. Si usa
   `UPDATE` per la `U` e `INSERT` per la `D`, mai `REPLACE`; ed è il **controllo 3** a dire quale
   dei due serve, il che lo rende parte del meccanismo e non solo una guardia.
2. ⚠️ **Gli id originali si conservano.** La transazione torna `2146`, non `2400`: allegati,
   riferimenti e schede aperte continuano a funzionare. Conseguenza accettata: `sqlite_sequence`
   non viene riavvolta, quindi il prossimo inserimento prende comunque un id più alto. È il
   normale comportamento di SQLite.

#### L'annullamento del portafoglio resta, e non è un doppione

`undoPortfolioTransaction` (annulla un acquisto/vendita dalla pagina Investimenti, e smonta un
titolo in `deletePortfolioItem`) **non è stato sostituito** dall'annullamento dal giornale, che
pure è più esatto dove si applica — rimette `avg_price` com'era invece di ricalcolarlo.

⚠️ Il motivo è la **retention**: il giornale copre una finestra (30 giorni di default), le
operazioni di portafoglio no. Sul DB reale, al 2026-09, **46 operazioni madri su 49 sono più
vecchie di 30 giorni**: con il solo giornale, «elimina titolo» fallirebbe su quasi tutte le
posizioni esistenti. Le due strade rispondono a domande diverse e convivono:

| | domanda | copertura |
|---|---|---|
| annullamento dal giornale | «disfa **questo gesto**» | dentro la finestra di retention, qualsiasi dominio, ripristino esatto |
| `undoPortfolioTransaction` | «smonta **questa operazione** di portafoglio» | qualsiasi età, solo portafoglio, ricalcolo di dominio |

Nessun conflitto fra le due: anche l'annullamento di dominio passa dal Bridge, quindi è
journalato, e a sua volta annullabile dalla Cronologia.

### La pagina Cronologia (1.26.0)

La voce **Log** in sidebar è diventata **Cronologia** ([cronologia.js](src/main/resources/web/js/pages/cronologia.js)).
Non è un visualizzatore di file: legge `op_log`, e da lì si annulla.

⚠️ **Operazioni e punti di ripristino stanno sulla stessa linea del tempo**, in ordine
cronologico. È il punto dell'integrazione, non un vezzo: la scelta fra il bisturi (annullo quel
gesto) e il ripristino totale si fa guardando **una** schermata invece di incrociarne due. Era il
buco del vecchio assetto — fra due backup non esisteva niente.

Tre cose che sembrano dettagli e non lo sono:

1. **I nomi congelati non si sostituiscono.** Il giornale ha registrato `categoria:Carburante`;
   se oggi quella categoria si chiama «Benzina», la pagina scrive `Carburante (oggi: Benzina)`.
   Riscrivere il nome storico falsificherebbe la storia, ometterlo lascerebbe una riga
   incomprensibile. I nomi attuali arrivano da `Giornale.cronologia()`, che li risolve dagli id
   conservati in `change_log` — e **solo quando il candidato è uno**: su una transazione
   suddivisa le categorie sono più d'una e non si saprebbe a quale si riferisce.
2. **Un gesto composto mostra in riga solo l'ultima annotazione**, quella che chiude
   l'operazione, col resto dietro a un `+N` che si apre espandendo. Registrare una pianificata
   produce `TRANSAZIONE AGGIUNTA: … | PIANIFICATA AVANZATA: …`: corretto e illeggibile.
3. **Il rifiuto non è un errore.** Quando i tre controlli dicono di no, la pagina mostra il
   motivo **e l'operazione che blocca**, con il pulsante per annullare anche quella (insieme
   minimo, non "torna indietro a quel giorno"). Un rifiuto con un messaggio opaco vale un bug.

#### L'interruttore sul gesto, e le righe di servizio

⚠️ **Su una riga di annullamento non si agisce, in nessun verso.** «OPERAZIONE ANNULLATA» è una
riga di **servizio**: dice cos'è successo e non ha pulsanti — né `↶ Annulla`, né `↷ Ripeti`, né
il menu `⋯`. Ogni azione sta sulla riga del **gesto vero**, che fa da interruttore: finché è in
vigore mostra `↶ Annulla`, quando è barrato mostra `↷ Ripeti`, e i due non compaiono mai insieme.

Prima la stessa cosa si poteva chiedere da due righe diverse — `↷ Ripeti` sul gesto barrato e
`↶ Annulla` sulla riga di annullamento — con lo **stesso identico effetto**: due porte per la
stessa stanza, e una scritta al contrario. Dopo due giri la pagina era una pila di «OPERAZIONE
ANNULLATA» in cui non si capiva più quale fosse il gesto di partenza.

⚠️ **`ripeti` prende l'id del gesto, non dell'annullamento**, ed è ciò che rende possibile il
rifiuto categorico: se prendesse l'annullamento, «ripeti» sarebbe solo un altro nome per
«annulla un annullamento». La guardia (`Giornale.rifiutoSeAnnullamento`) vale per `annulla`,
`annullaACatena` **e** `ripeti`, e sta nel dominio e non nella pagina perché **la UI non è
l'unica via d'ingresso**: il Bridge risponde anche in HTTP dalla LAN.

⚠️ **Nemmeno un'operazione `tipo='sistema'` si annulla.** Non è un gesto contabile: l'app quei
dati li rigenera da sé (i prezzi si riscaricano, il saldo carte si ricalcola), quindi non c'è
niente da disfare — e `tipo` è già il flag con cui il giornale dice «non vale un backup». Le due
conseguenze vengono dalla stessa domanda, quindi seguono lo stesso flag. Di norma queste righe
**non si vedono nemmeno**: `cronRender` le filtra via, salvo spuntare «di sistema». La regola sta
in `cronAnnullabile()` e non nel disegno della riga, perché **alimenta anche il filtro «solo
annullabili»**: scritta altrove, il filtro prometterebbe righe che poi non offrono nulla.

⚠️ **Niente `⋯`, su nessuna delle due.** Era rimasto sulle righe di sistema con la scusa che
«riporta il database a prima di qui» è una domanda sul **tempo** e non sul gesto. Non regge: la
riga dichiara «niente da disfare» e accanto offriva **l'azione più distruttiva della pagina**,
ancorata per giunta a un istante arbitrario — i prezzi sono decine di righe quasi identiche, e
quale si scelga non vuol dire nulla. L'altra voce del menu è un doppione: «mostra cosa ha
cambiato» si ottiene **cliccando la riga**, che continua a espandersi anche qui. Chi vuole
tornare indietro nel tempo parte da un gesto vero o da un punto di ripristino, che sono le righe
sempre visibili.

> **La regola in una riga: porta un'azione solo la riga di un gesto tuo.** Tutto il resto si
> legge e si espande, e non offre niente.

⚠️ **`riportaA` è l'eccezione, e deve restarlo**: è un punto nel tempo, non un gesto, e
**attraversa** gli annullamenti — includerli è l'invariante difesa da `RIPORTA INDIETRO CON
ANNULLAMENTI IN MEZZO`.

⚠️ **L'interruttore disfa l'ultimo anello della catena, non `opId`.** Sembra che basti disfare il
gesto quando è in vigore, e invece **dopo un `↷ Ripeti` è falso**: lì il gesto è in vigore non
perché nessuno l'abbia toccato, ma perché un annullamento l'ha rimesso in piedi. Disfare `opId`
in quel punto lo fa rifiutare dal **controllo 1** («altre operazioni più recenti hanno modificato
le stesse righe» — sono proprio i due anelli della sua catena), e siccome quelle righe non hanno
pulsanti il rifiuto **non lascia nessuna strada**: vicolo cieco, misurato su *annulla → ripeti →
annulla*. `Giornale.ultimoAnello()` risale per `annullata_da` — che non si azzera mai, ed è
quindi la catena scritta — e il giro torna sempre al punto di prima, quante volte si voglia.

⚠️ **`stato` e `annullata_da` di `op_log` sono derivati, non cronaca.** Un'operazione è annullata
se e solo se esiste un annullamento **ancora in vigore** che l'ha disfatta — e quello a sua volta
può essere stato annullato. `Giornale.ricalcolaStati()` li ricalcola con una passata dalla più
recente alla più vecchia (chi annulla è sempre più recente di ciò che annulla), e gira **solo**
quando l'operazione appena chiusa è un annullamento. Marcare soltanto «annullata» chi viene
disfatto, senza guardare la catena, produce una pagina che mente: dopo *annulla → ripeti →
annulla → ripeti* il dato è al suo posto ma la riga resta barrata. La storia vera — le righe di
`change_log` — non si tocca mai: si aggiunge.

**In Impostazioni resta solo ciò che è preferenza** (cartella backup, copie da conservare, backup
all'uscita, giorni di cronologia). Le sezioni che contenevano *azioni* — «Ripristina backup»,
«Log operazioni», il backup manuale — sono diventate **un solo** rimando alla Cronologia, in fondo
alla sezione «Backup e cronologia» della scheda Dati. La regola che ne esce, valida anche per il
futuro:

> **Impostazioni = come voglio che si comporti · Cronologia = la cosa in sé.**

⚠️ **Quel rimando è uno, e deve restare uno.** Ce n'erano tre, in due schede, uno per ogni
funzione spostata di là: tre porte per la stessa stanza non fanno trovare la stanza, fanno
pensare che siano tre stanze. Spostando un'altra funzione in Cronologia si **descrive** lì, non
si apre un quarto rimando.

### Backup e manutenzione: un blocco solo (1.26.0)

Alla chiusura dell'app, e dal pulsante **«Backup e manutenzione ora»** in Cronologia, gira sempre
la stessa sequenza ([Manutenzione.java](src/main/java/com/moneymanager/Manutenzione.java)):

```
1. backup     -> .bak, se c'è qualcosa da salvare
2. potatura   -> DELETE FROM op_log WHERE ts < taglio   (change_log segue per CASCADE)
3. vacuum     -> solo se le pagine libere superano il 25%
```

⚠️ **L'ordine backup → potatura, mai l'inverso.** Il `.bak` conserva così la cronologia
**intera** fino a quell'istante: la storia più vecchia della retention non si perde, si sposta
nei backup. È ciò che rende accettabile una finestra corta (30 giorni di default,
`journal.retention_days`, `0` = non potare mai da sé) sul DB vivo.

⚠️ **A schermo si chiama «pulizia», nel codice `pota*`.** L'utente legge «Pulizia della
cronologia», «pulizia automatica 30 gg», «Pulisci»; il codice tiene `Manutenzione.pota`,
`potaECompatta`, le chiavi `potatura_*` del resoconto. La traduzione avviene **solo** nei punti
che scrivono a schermo (`cronologia.js`, `settings.js`), mai a metà del motore. Se un giorno si
rinominano gli identificatori, si rinominano tutti insieme: due vocabolari a metà sono peggio di
due vocabolari netti.

**Lo stesso blocco gira anche per la pulizia a mano** (`🗑️ Pulizia della cronologia` nella banda
in cima a Cronologia, `Manutenzione.pota(giorni)`), con la finestra scelta sul momento invece di
quella salvata. Esiste perché `0` nelle impostazioni vuol dire «non potare **da solo**», non «non potare
mai»: senza quel pulsante, chi spegne la potatura automatica per ripulire dovrebbe cambiare
l'impostazione, far girare la manutenzione e rimetterla com'era. ⚠️ **Passa dal backup come
l'altra**, e non pota se il backup è richiesto e fallisce: è il punto in cui si butta via la
storia senza accorgersene, quindi è l'ultimo posto dove ammettere una scorciatoia.

⚠️ **`0` ha due significati opposti, e vanno tenuti separati.** Nelle impostazioni
(`journal.retention_days`) `0` = *non potare mai*; per `Database.potaECompatta` `0` = *taglia
tutto fino a adesso*, e **`-1`** = non potare. La traduzione avviene in **un solo punto**,
`Manutenzione.esegui`. Propagare lo zero alla cieca cancellerebbe l'intera cronologia proprio a
chi ha chiesto di non perderne mai.

⚠️ **Il taglio ha la risoluzione di un secondo e il confronto è stretto** (`ts < adesso`): le
operazioni nate nello stesso secondo della potatura sopravvivono. Innocuo per l'utente, ma un
controllo che pretende `COUNT(*) = 0` dopo una potatura a 0 giorni fallisce a caso — infatti nel
banco si verifica sulle righe finte, che hanno una data vera.

⚠️ **La potatura gira anche a backup disattivato**, altrimenti spegnendo il backup il giornale
crescerebbe all'infinito in silenzio. **Ma non gira se un backup richiesto è fallito**: backup
*spento* è una scelta dell'utente, backup *rotto* è un'altra cosa — potare lì butterebbe la
storia senza averne messa da parte una copia, e non si torna indietro.

⚠️ **Un `.bak` identico al precedente non è innocuo.** Il pulsante manuale fa il backup solo se
`hasChanges()` dice di sì: con la rotazione a numero fisso di copie, un backup a vuoto ne
butterebbe fuori uno vecchio e davvero diverso — si perderebbe storia premendo un pulsante che
sembra prudente.

⚠️ **Il `VACUUM` non va fatto a ogni chiusura**: riscrive il file intero, cioè un ricaricamento
OneDrive completo ogni volta. Cancellare righe non rimpicciolisce il file ma libera pagine che
SQLite riusa, quindi in regime il file **si stabilizza da sé**. Si compatta solo oltre il 25% di
pagine libere (due `PRAGMA`, costo nullo).

⚠️ **Una `DELETE` che non tocca niente è comunque una transazione**, cioè un upload OneDrive del
file intero a ogni chiusura: la potatura conta prima e scrive solo se c'è davvero qualcosa da
togliere. Stessa economia di `ensureSystemTags`.

⚠️ **La manutenzione non lascia una riga di cronologia**, ed è voluto: non è un gesto
dell'utente. Il suo resoconto va su `app.log` (`[Manutenzione] …`), che non è sincronizzato.
Tecnicamente non potrebbe nemmeno lasciarla — `op_log` e `change_log` non sono tabelle
journalate, quindi cancellarne righe non ne produce altre.

#### Il backup è a caldo

`Files.copy` + `close()` + retry sul `-journal` è stato sostituito dall'**Online Backup API**,
che il driver espone come comando esteso `backup to <file>`: copia il database pagina per pagina
**a connessione aperta**. Misurato sul DB vero: **24 ms**.

⚠️ Il vecchio retry **non poteva funzionare**, ed è la ragione per cui è sparito senza rimpianti:
il metodo era `synchronized` e `Thread.sleep` non rilascia il monitor, mentre `endQuery()` —
l'unico che abbassa `activeQueries` — è a sua volta `synchronized`. Si dormiva un secondo e si
falliva.

⚠️ **`backup to` va eseguito fuori da ogni transazione.** Dentro risponde `SQLITE_BUSY` e
**lascia un file di 0 byte** (misurato): senza la cancellazione nel `catch` resterebbe in
cartella un `.bak` troncato dall'aria innocente, cioè esattamente il file su cui conteresti il
giorno del ripristino. `backup()` rifiuta quindi in partenza se c'è un'operazione aperta, con un
messaggio leggibile invece di un `SQLITE_BUSY` opaco.

⚠️ Il nome del file finisce **dentro l'SQL**, non come parametro: gli apici vanno raddoppiati
(`sqlLiteral`), o una cartella con un apostrofo nel nome spezzerebbe l'istruzione.

#### Il sidecar `.json` è sparito

Un `.bak` **è** un database SQLite e contiene il proprio `op_log`: «cosa c'era dentro questo
backup?» si risponde aprendolo in sola lettura (`operazioniDelBackup`, mostrato espandendo il
punto di ripristino in Cronologia). Una fonte sola invece di due che possono divergere — il
sidecar poteva mancare, corrompersi o descrivere un backup diverso da quello accanto a cui stava.
⚠️ Un `.bak` **anteriore alla v27** non ha `op_log`: l'elenco torna vuoto e **non è un errore**.

#### La potatura gira in accesso esclusivo, e serve

Potatura e `VACUUM` passano entrambe da `withExclusiveAccess`, non da `execute()`: quest'ultimo
aprirebbe l'operazione della richiesta in corso e lascerebbe una transazione aperta sotto il
`VACUUM`, che non può girarci dentro.

⚠️ **Quella connessione è nuda: le foreign key NON sono attive.** Le accende `openConnection`,
che lì non passa. Senza `PRAGMA foreign_keys=ON` la `DELETE` su `op_log` lascerebbe **tutte** le
righe di `change_log` orfane: il giornale peserebbe uguale e i dati per annullare sarebbero
appesi a operazioni che non esistono più. È un controllo di `test-giornale.ps1`.

⚠️ **Potare non può spezzare la catena degli annullamenti.** Chi annulla è sempre più recente di
ciò che annulla, e si pota dal più vecchio: un annullamento non può quindi sparire lasciando in
piedi l'operazione che aveva disfatto. Vale per costruzione, non per disciplina.

### Una scrittura a vuoto costa un upload intero (`ensureSystemTags`)

Stessa economia della sezione qui sopra, un piano più in basso: lì era una riga di log, qui è
una transazione SQLite che non cambia un solo dato. Per OneDrive non c'è differenza — il `.db`
ha l'header riscritto, quindi va ricaricato **per intero** (nessun delta sui file piccoli).

`ensureSystemTags()` girava così a ogni avvio:

```sql
INSERT OR IGNORE INTO tags(name,color,is_system,system_key) VALUES(...);   -- 6 volte
```

⚠️ **`OR IGNORE` protegge i dati, non il file.** La riga viene scartata **dopo** che il rowid è
stato allocato da `sqlite_sequence` (`tags.id` è `AUTOINCREMENT`): il contatore avanza lo
stesso, e quel contatore sta in una pagina del database. Sei tag = sei transazioni di scrittura
a ogni apertura dell'app, con zero tag creati — misurabile su `sqlite_sequence(tags)`, che
avanzava di 6 per avvio, e sul change counter nell'header (byte 24-27, +6). Ora una `SELECT`
sola raccoglie le `system_key` presenti e il ciclo salta le chiavi già a posto: avvio a
scrittura zero sul caso normale.

Da cui la regola generale: **`INSERT OR IGNORE` su una tabella `AUTOINCREMENT` è una
scrittura**, anche quando non inserisce nulla. Innocua su un percorso che sta già scrivendo
(sono le altre quattro del progetto: `transaction_tags`, `note_tags`,
`scheduled_transaction_tags`, `imported_pending` — link table e PK testuali, per giunta senza
`AUTOINCREMENT`), da evitare su avvio, risveglio o lettura.

⚠️ **Saltare l'`INSERT` senza saltare anche l'`UPDATE` che lo segue sarebbe un bug.** Quello
adotta un tag pre-v3 riconoscendolo dal nome; se la chiave è già su un tag e ne esiste un
**altro** col nome di default e `system_key` vuota, tenterebbe di duplicare la chiave →
violazione dell'indice UNIQUE su `system_key`, cioè un'eccezione in fase di avvio. Con la
chiave già presente non c'è comunque nulla da adottare.

I tre casi che il metodo deve continuare a coprire, e che vanno riprovati toccandolo: DB nuovo
(nascono tutti e sei i tag), DB pre-v3 (il tag col nome di default viene adottato, prende
`system_key` e `is_system=1`), DB già a posto (nessuna scrittura).

---

## Schema DB (v30, 24 tabelle)

- **Core:** `accounts` (3 stati: `is_closed`, `is_hidden` — nascosto ⇒ sempre chiuso; per le carte anche `payment_day`, `payment_account_id`, `auto_settle` — vedi "Saldo automatico carte"), `categories` (gerarchiche, `expense_nature`, `mobile_favorite` — vedi "Categorie per Android" — `system_key` — vedi "Titoli"), `transactions` (`reconciled`, `attachment_path`, `color`), `transaction_splits`, `transaction_tags`, `tags` (`is_system`, `system_key`)
- **Budget:** `budgets`, `budget_config` (master_amount mensile/annuale)
- **Pianificate:** `scheduled_transactions` (`portfolio_id`, `original_start_date`), `scheduled_transaction_tags`
- **Portfolio:** `portfolio` (equity/bond: `asset_type`, `face_value`, `maturity_date`, `coupon_*`, `country`), `portfolio_transactions` (`parent_pt_id` — righe generate insieme dalla stessa operazione, vedi "Titoli")
- **Previsioni:** `forecasts` (archived), `forecast_categories` — snapshot "Salva previsione" in Pianificate
- **Note:** `notes` (`pinned`, `color`, editor Quill), `note_tags`
- **Sistema:** `reports`, `range_presets`, `app_settings`, `schema_version`
- **Giornale (v27):** `op_log` (il gesto: una riga per operazione, quella che l'utente legge) e
  `change_log` (le conseguenze sui dati: la riga com'era prima, in JSON, da rieseguire a ritroso
  per annullare). Popolate da **57 trigger generati** da `Giornale.TABELLE`, non dai metodi di
  scrittura. Vedi "Il giornale delle operazioni" qui sopra.
- **Sync Android:** `sync_meta` (marcatori `last_modified`/`last_modified_by`), `imported_pending` (id delle righe di `pending.jsonl` già importate → idempotenza dell'import). ⚠️ Queste 2 tabelle **non** sono in `initSchema`: nascono a runtime in `touchSyncMeta()` e `importPending()`. Le altre 22 sì.

**Indici (oltre alle PK):** su `transactions(date, account_id, category_id, to_account_id)` + composito `(account_id, date)`; su `transaction_splits(transaction_id)` e `portfolio_transactions(transaction_id)` (FK non indicizzate da SQLite); su `categories(parent_id)`, `budgets(year)`, `scheduled_transactions(is_active)`, `transaction_tags(tag_id)`, `note_tags(tag_id)`, `portfolio(account_id)`

**SQLite config:** journal=DELETE, synchronous=FULL, cache=16MB, temp_store=MEMORY, FK abilitati

---

## Saldo automatico carte di credito

`Database.syncCardSettlements()` — chiamata da **`getScheduled()`**, cioè a ogni lettura delle
pianificate: l'importo si riallinea da sé appena si registra una spesa sulla carta, senza
aspettare un riavvio. Resta esposta anche come operazione del Bridge, invocata da `init.js`
all'avvio. Niente scheduler. Per ogni conto `type='credit'` con `auto_settle=1` crea/aggiorna una
pianificata di saldo: trasferimento `payment_account_id → carta`, il giorno `payment_day` del mese
successivo a quello saldato.

⚠️ Girando a ogni lettura **deve restare a costo quasi zero**: esce subito se nessuna carta ha
l'automatismo attivo, e se l'importo è già corretto non scrive nulla — niente `UPDATE`, niente
`touchSyncMeta()`. Quest'ultimo punto non è cosmetico: una scrittura inutile marcherebbe il DB
come modificato a ogni apertura di Pianificate, facendo risincronizzare OneDrive a vuoto.

Regole che tengono in piedi il meccanismo:

1. **L'importo è dell'ultimo mese chiuso**, mai del mese in corso — un totale parziale mostrerebbe
   una cifra che non verrà addebitata.
2. **Identità = tag `cardsettle` + `to_account_id` + `start_date`.** Include la carta *e* il mese:
   fra il 1° e il giorno di addebito convivono due saldi (quello del mese scorso non ancora
   registrato e quello appena maturato), e più carte restano indipendenti anche con lo stesso
   giorno di saldo. ⚠️ Cercare solo per carta farebbe riscrivere il saldo pendente → un mese non
   verrebbe mai pagato.
3. **`start_date` non si aggiorna mai** nell'UPDATE: è la chiave d'identità.
4. **I saldi già registrati si saltano** (`is_active=0`, impostato da `advanceScheduled` sulle
   `once`): riscriverli farebbe ricomparire un pagamento già fatto.
5. Totale del mese a 0 → la pianificata di *quel* mese viene rimossa (non le altre).

Il calcolo esclude i trasferimenti: il pagamento della carta è esso stesso un trasferimento, e
per lo stesso motivo non entra in `getForecast` (che somma solo `income`/`expense`) — quindi
riscrivere l'importo a ogni avvio non altera nessuna previsione.

Il modale manuale "Chiudi mese" (`accounts.js`) resta disponibile in parallelo, per scelta:
è l'utente a decidere se saldare a mano.

---

## Titoli: acquisto, vendita, plusvalenze e imposte (v24)

Budget e Pianificate prevedono la stessa cosa in due modi; il portafoglio invece **crea denaro**,
e un giroconto per definizione non lo fa. Prima la vendita girava l'intero ricavo dal conto
titoli — che dentro aveva solo il carico — quindi ogni vendita in utile lasciava quel conto
sotto di quell'utile, e il guadagno non compariva in nessuna entrata.

**Come si compone oggi un'operazione** (esempio: 1000 azioni comprate a 10 con 20 di
commissione, vendute a 12 con 25 di commissione):

| | scrittura | importo |
|---|---|---|
| acquisto | giroconto liquidità → titoli | 10.020 (puro **+ commissione**) |
| vendita | entrata `Plusvalenze` sul conto **titoli** | 1.955 |
| vendita | giroconto titoli → liquidità | 11.975 (ricavo − commissione) |
| dopo, quando arriva | uscita `Imposte su rendite` sul conto scelto | 508,30 |

Il conto titoli torna così a zero sulla posizione chiusa: `carico + plusvalenza − accredito = 0`.

⚠️ **Regole da non violare:**

1. **La commissione sta nel carico, non è una spesa a sé.** È dentro `avg_price` *e* dentro il
   giroconto d'acquisto. Registrarla anche come transazione di spesa la conterebbe due volte:
   una nel carico (che abbassa la plusvalenza) e una come uscita.
2. **La plusvalenza nasce sul conto titoli**, non su quello di liquidità. Se nascesse sulla
   liquidità, vendere senza prelevare non la registrerebbe mai.
3. **L'imposta non sta nella vendita.** La banca la addebita settimane dopo, cumulata su più
   operazioni: si registra con `registerPortfolioTax`, che funziona **anche a quantità 0** —
   è anzi il caso normale, l'addebito arriva a titolo ormai venduto.
4. **Il rimborso a scadenza di un'obbligazione è una vendita a 100**, non un giroconto: la
   differenza col carico è una plusvalenza a tutti gli effetti.
5. `parent_pt_id` lega le righe nate dalla stessa operazione. Annullando la madre vanno tolte
   **anche le transazioni delle figlie**: il vincolo `ON DELETE CASCADE` porta via le righe di
   storico ma non le transazioni, che resterebbero a muovere i saldi.
6. Note `'Commissione'`, `'Commissione acquisto'` e `'Rateo acquisto'` sono **marcatori
   semantici**: i punti fra `Database.java` e `portfolio.js` che le escludono dai totali (sono
   già contate altrove) le riconoscono da quel testo esatto. Cambiarlo le fa contare due volte.
7. **Un'operazione non si smonta un pezzo per volta dalla pagina Transazioni.**
   `portfolio_transactions.transaction_id` è `ON DELETE CASCADE`: eliminando da lì la
   transazione di plusvalenza sparirebbe anche la sua riga di storico, **ma la vendita
   resterebbe** — e il conto titoli rimarrebbe scoperto di quell'importo, senza un segnale.
   `deleteTransaction` e `updateTransaction` rifiutano quindi non solo `buy`/`sell` ma
   **qualsiasi riga con `parent_pt_id`**, per tipo di riga e non per elenco di tipi: vale
   anche per le figlie che si aggiungessero in futuro. Restano liberi data, descrizione,
   categoria, colore e tag — non spostano saldi. I movimenti **autonomi** (cedola, dividendo,
   imposta, spesa) restano invece eliminabili: la riga di storico se ne va con loro.
   ⚠️ L'`UPDATE` che riallinea `portfolio_transactions.price` all'importo della transazione
   copre `coupon`/`dividend`/`tax`/`expense`. Togliendone uno, la scheda del titolo mostra una
   cifra e il conto un'altra.
8. **Il rateo di un acquisto obbligazionario (v26, `accrued_interest`) non tocca né il
   bonifico né `avg_price`.** È l'interesse già maturato che si paga al venditore fra una
   cedola e l'altra: torna con la prima cedola incassata, non è un vero carico. Prima non
   esisteva un campo separato: l'unico modo per far quadrare quanto usciva dal conto con
   quanto pagato davvero era sommarlo dentro `price`, gonfiando con lui anche il PMC **per
   sempre** — ogni plusvalenza futura su quel titolo risultava sottostimata.
   ⚠️ **In `accrued_interest` ci va il rateo NETTO, non quello lordo** (1.25.14). Alla cedola
   successiva la banca trattiene l'imposta sull'intero importo, compresa la parte che
   restituisce il rateo: per compensare, all'acquisto accredita lo **storno tassazione rateo**
   (`rateo lordo × aliquota cedola`), e dal conto esce `lordo − storno`. Con il lordo i conti
   non tornerebbero: all'acquisto uscirebbe `R`, alla cedola rientrerebbe `R × (1 − t)` (la
   cedola si registra sempre netta), lasciando una perdita secca di `R × t` che non è mai
   avvenuta. Col netto il giro chiude esattamente a zero. `computeRateo()` in `portfolio.js`
   calcola i tre numeri dal periodo cedola (giorni effettivi/effettivi, camminando all'indietro
   dalla scadenza con `couponPeriodBounds()`) e li mostra nel modale d'acquisto; il campo resta
   modificabile, perché chi ha l'eseguito davanti ricopia il numero della banca.
   ⚠️ Non basta escluderlo da `avg_price`: **non deve nemmeno passare dal bonifico verso il
   conto titoli.** Il primo tentativo lo sommava lì (come la commissione) — ma la cedola che lo
   "restituisce" arriva su un conto scelto dall'utente, non su quello titoli: il rateo ci
   sarebbe rimasto per sempre, e la posizione chiusa non sarebbe più tornata a zero (punto 4
   della sezione precedente). `buyStock` lo registra invece con una **vera transazione a sé**,
   dal conto pagante, nella categoria di sistema `Rateo obbligazioni` (`SK_RATEO`, stesso
   meccanismo delle quattro categorie qui sotto) — esclusa da budget, altrimenti il mese
   dell'acquisto avrebbe una spesa fantasma che sparisce da sola alla cedola successiva.
   `getPortfolio` esclude comunque quella riga da `total_other_expenses` (marcatore
   `'Rateo acquisto'`, punto 6): il Total Return del portafoglio non deve contarla, esattamente
   come la commissione. Solo lato acquisto: la vendita (dirty price incassato dal compratore)
   ha la stessa distorsione in teoria ma non è ancora gestita.

9. **Eliminare un titolo porta via tutto ciò che ha prodotto (1.25.16).** `deletePortfolioItem`
   non cancella più la sola scheda: ripercorre le operazioni **madri** dalla più recente alla più
   vecchia annullandole con `undoPortfolioTransaction`, cioè la stessa identica logica
   dell'annullamento singolo. I saldi tornano dov'erano prima del primo acquisto e non resta
   nessuna transazione orfana. Prima restavano — con la motivazione giusta che sono movimenti di
   denaro veri — ma insieme alla scheda spariva `portfolio_transactions`, **l'unico legame** con
   il titolo: nessuno poteva più dire a cosa si riferissero, e cadevano anche le protezioni di
   `deleteTransaction`, che riconoscono le righe di portafoglio interrogando proprio quella
   tabella. Tre cose da non toccare:
   - **L'ordine `date DESC, id DESC` è funzionale, non estetico.** Annullare un acquisto che ha
     vendite in data pari o successiva è **vietato** (il PMC verrebbe ricalcolato senza di loro
     mentre le plusvalenze già scritte resterebbero quelle vecchie): togliendo prima le vendite,
     quel rifiuto non scatta mai durante la cascata.
   - **`undoPortfolioTransaction` non apre una `inTx` e va chiamato solo dentro una.** Il metodo
     pubblico `deletePortfolioTransaction` è il guscio che apre la transazione.
     Storico: fino alla 1.26.0 il motivo era che `inTx` faceva commit esplicito e **non era
     rientrante**, quindi annidarla committava a metà la cancellazione lasciando il resto in
     autocommit — un titolo smontato per metà, senza errore visibile. Ora `inTx` è un
     `SAVEPOINT` e annidarla è lecito; la separazione resta perché è la forma giusta (il guscio
     decide il confine, il corpo no), non più perché annidare rompeva.
   - **Ogni transazione del portafoglio nasce col tag di sistema `investment`** (`tagInvestment`):
     il legame vero è `portfolio_transactions`, che una cancellazione porta via, e il tag è la
     sola traccia che sopravvive. Fino alla 1.25.15 lo mettevano solo cedole, dividendi, imposte
     e spese — non i bonifici, il rateo e le plusvalenze, cioè gli importi grossi.
     ⚠️ **Le strade che creano una riga di `portfolio_transactions` sono due**, e la seconda si
     dimentica: oltre ai metodi del portafoglio c'è `applyAdvance`, che collega al titolo la
     cedola registrata **da una pianificata**. Fino alla v29 non metteva il tag, ed era la
     strada da cui passavano quasi tutte le cedole. La **v29** ha rimesso il tag su tutto il
     pregresso (criterio: il legame in `portfolio_transactions`, non il nome né la categoria).
     Nel modale di una transazione il chip «Investimenti» è l'unico tag di sistema che si può
     anche **mettere a mano**: è una pura etichetta — nessun calcolo la legge — e serve sui
     movimenti che il portafoglio non conosce. Se un giorno una query cominciasse a filtrare
     per quel tag, questa libertà va rivista.

10. **Le compravendite di prima della v24 sono state portate al modello attuale dalla v30**
   (`allineaTitoliPreV24`). Erano registrate col modello vecchio — giroconto del solo prezzo,
   commissione come spesa a parte dal conto di liquidità, nessuna plusvalenza — e il conto
   titoli non tornava a zero sulle posizioni chiuse, mentre le commissioni risultavano contate
   due volte (punto 1). La migrazione le riconosce dalla forma: sposta la commissione dentro il
   giroconto, elimina la spesa **dopo** averne staccato la riga di storico (`transaction_id` è
   `ON DELETE CASCADE`) e registra la plus/minusvalenza come farebbe `sellStock`. Il conto di
   liquidità resta identico giorno per giorno, le righe di storico non cambiano (quindi nemmeno
   PMC e Rendimento). Verificato sulla copia di prod: residuo zero su ogni titolo, salvo i
   centesimi dell'arrotondamento del PMC a 4 decimali.
   ⚠️ Il controllo che vale da lì in poi è **saldo dei movimenti del conto titoli − carico delle
   posizioni aperte = 0**. Non lo mostra nessuna pagina: per i conti investimento l'app espone
   il valore di mercato, e il saldo contabile non entra in nessun totale.

La stessa spiegazione, in italiano e con i **nomi veri** delle categorie letti dalla chiave, sta
dentro l'app: pulsante **❓ Come funziona** nella pagina Investimenti (`showPortfolioHelp` in
[portfolio.js](src/main/resources/web/js/pages/portfolio.js)), più il riepilogo "Cosa registra
l'app" che si aggiorna mentre si compila il modale di vendita. Cambiando le regole qui sopra va
aggiornato anche quel testo: è l'unico posto in cui l'utente le legge.

### Le categorie degli investimenti (`categories.system_key`, v25 · +1 in v26)

`Plusvalenze`, `Minusvalenze`, `Imposte su rendite` e (dalla v26) `Rateo obbligazioni` sono
**escluse da budget e report** — muovono i saldi ma non entrano in medie, previsioni e Salute
Finanziaria, perché sono eventi di capitale grumosi e non pianificabili (il rateo in più: torna
da solo con la cedola successiva, contarlo come spesa lo farebbe uscire due volte dal
patrimonio). `Cedole e dividendi` invece **no**: quelle sono ricorrenti, si pianificano, e
devono restare dentro budget e previsioni.

**Non sono categorie speciali.** Non c'è nessun divieto: si rinominano, si spostano, si
eliminano come qualsiasi altra. `system_key` (`plusvalenze`, `minusvalenze`, `imposte_rendite`,
`cedole_dividendi`, `rateo_obbligazioni`) non è un lucchetto — è **l'indirizzo a cui il codice
scrive**, come `tags.system_key` per i tag. Il modello in una riga:

> **la chiave segue i dati.**

Da cui discende tutto il comportamento:

| gesto dell'utente | conseguenza |
|---|---|
| rinomina, cambia icona/colore/parent | niente: la chiave sta sulla riga, non nel nome |
| elimina una categoria **vuota** | sparisce; la prossima operazione su titoli la ricrea |
| **"sposta ed elimina" su «X»** | `reassignCategory` porta **la chiave su «X»**: da lì in poi l'app registra là, accanto ai movimenti spostati |
| elimina il parent che la contiene | idem: la UI obbliga già a riassegnare (`getCategoryUsage` conta anche figlie e loro transazioni) |

⚠️ **Il pezzo da non rimuovere è `carrySystemKeys()`**, chiamato da `reassignCategory` *prima*
della DELETE. Senza, spostare le plusvalenze su «X» le lascerebbe lì ma farebbe rinascere una
"Plusvalenze" vuota al movimento dopo: storia spezzata in due, senza un errore visibile.
Se «X» ha già una chiave sua la nuova **non** la sovrascrive (la colonna ne tiene una): quella
si perde e la categoria verrà ricreata — esito imperfetto ma innocuo, e scritto nel log.

**Invarianti a difesa del meccanismo:**

1. **Indice UNIQUE parziale** `idx_cat_system_key`: al massimo una categoria per chiave. Non è
   una convenzione da ricordare, è il DB che rifiuta. Serve perché `systemCategoryIdByKey()`
   legge una riga sola: due righe con la stessa chiave farebbero scrivere ora nell'una ora
   nell'altra a seconda del piano di esecuzione.
   ⚠️ La `CREATE INDEX` in `initSchema()` sta in `try/catch`: `initSchema` gira **prima** di
   `migrate()` e non altera le tabelle esistenti, quindi su un DB pre-v25 la colonna lì non
   esiste ancora. Senza il catch l'app non si apre più. L'indice lo ricrea la migrazione.
2. **Le euristiche stanno solo nella migrazione.** Il riconoscimento per nome — incluso il
   `LIKE '%edole%'`, che serve perché quella categoria è la `Investimenti` del seed rinominata
   (`is_default=1`) — gira **una volta sola** in `backfillCategorySystemKeys()`. A runtime la
   ricerca è per chiave, con al più un ripiego su nomi **esatti**: un'euristica nel percorso
   quotidiano cambierebbe risposta nel tempo, basta che l'utente crei una categoria simile.
   Dalla 1.25.10 la regola non ha più eccezioni: le ultime due euristiche per nome rimaste
   (il ripiego di `registerPortfolioExpense` e `commissionCategoryId()`, che dalla v24 non
   chiamava più nessuno) sono state tolte. Se una spesa su titoli non ha categoria, resta
   senza: metterla in una a caso la farebbe comparire in un report dove non è mai stata scritta.
3. **Si vede sempre quali categorie usa il portafoglio, e si dice quando serve cosa comporta.**
   Due cose distinte, che fino alla 1.25.7 erano confuse in una sola («nessun badge permanente
   in pagina»):
   - **Il fatto** sta in pagina, sempre: badge 📈 sulla riga, col tooltip che dice cosa l'app
     registra lì. Senza, quell'informazione non è ricavabile in nessun modo dalla lista —
     `system_key` non è esposta e dalla v25 il nome non conta più nulla, quindi l'unico modo per
     scoprirlo sarebbe provare a eliminare la categoria e leggere l'avviso. Nasconderlo per non
     "sporcare" la pagina lasciava l'utente all'oscuro di ciò che stava per toccare.
     ⚠️ Il badge **non** è un lucchetto: restano categorie normali: si rinominano, si spostano,
     si eliminano come tutte le altre. Dice solo che lì dentro scrive qualcuno.
   - **Le conseguenze** restano contestuali, dove servono: il modale di **eliminazione** dice
     cosa comporta e segnala se la destinazione scelta **non** è esclusa da budget — l'unica
     conseguenza davvero difficile da notare a posteriori; il modale di **modifica** dice cosa
     l'app registra lì e che rinominare non rompe niente.
   In più: i testi del portafoglio leggono il **nome vero** dalla chiave invece di scriverlo a
   mano — dopo un rinomina un'etichetta fissa mentirebbe.
4. **`reassignCategory` valida prima di scrivere**, perché la UI non è l'unica via d'ingresso
   (il Bridge risponde anche via HTTP dalla LAN) e qui gli esiti sarebbero silenziosi:
   destinazione uguale all'origine o **figlia** dell'origine → la CASCADE la eliminerebbe
   subito dopo averci spostato tutto, lasciando le transazioni senza categoria; tipo diverso →
   porterebbe la chiave delle plusvalenze (entrate) su una categoria di uscita, e da lì in poi
   l'app scriverebbe entrate in una categoria di spesa.

Fino alla v24 il legame era il **nome**: rinominare "Plusvalenze" faceva nascere una seconda
categoria al movimento successivo, in silenzio. Era la trappola che la v25 chiude.

### Avviso «cedola non pianificata» (v26)

Comprare un'obbligazione e collegarci le cedole future sono due gesti separati: il secondo
("Aggiungi cedola a pianificate", menu tasto destro → crea una `scheduled_transactions` con
`portfolio_id` valorizzato) è facile da dimenticare, e fino alla v26 dimenticarlo era silenzioso
— l'unico segnale sarebbe stata la cedola che non arriva mai, mesi dopo.

`Database.getPortfolio()` espone `active_scheduled_count` (subquery correlata su
`scheduled_transactions.portfolio_id = p.id AND is_active = 1`, una per posizione — non
nell'aggregato raggruppato sopra, che è tutta un'altra tabella). `bondMissingCouponSchedule()`
in [portfolio.js](src/main/resources/web/js/pages/portfolio.js) lo traduce in un booleano: bond
attivo (`quantity > 0`), cedola non-zero, scadenza non ancora passata, zero pianificate attive.
Da qui **due avvisi**, stesso schema fatto/conseguenze delle categorie qui sopra:

- **Il fatto** sta in pagina, sempre: badge ⏰ "Cedola non pianificata" sulla riga in Portafoglio,
  cliccabile — apre direttamente "Aggiungi cedola a pianificate" per quel titolo.
- **Il promemoria** è una notice all'avvio (stesso meccanismo di scadute/da telefono/da
  verificare, vedi `_noticeData`/`showBondNoCouponNotice` in [init.js](src/main/resources/web/js/init.js)), così l'avviso non dipende dal ricordarsi di
  guardare la pagina Portafoglio.

⚠️ Il punto di risoluzione è uno solo: il successo di `showAddCouponToScheduled` — da lì
`renderPortfolio()` toglie il badge e `_resolveBondNoCoupon(portfolioId)` toglie la voce da
`_noticeData` (stesso schema di `_resolveOverdue` in scheduled.js). Non è nell'elenco che
`refreshNotices()` ricalcola al risveglio (quello è per notice che si risolvono altrove, es. da
telefono): come scadute/pianificate-oggi/previsioni, si risolve solo nel suo punto dedicato.

---

## Categorie per Android (`categories.mobile_favorite`, v23)

Da telefono si inseriscono solo poche voci ricorrenti (spesa, benzina, bar): scorrere tutto
l'elenco costa tempo. Le sottocategorie marcate `mobile_favorite=1` sono le uniche proposte
dall'app Android in inserimento.

- **Si marca sul desktop**, pagina Categorie: interruttore 📱 sulla riga della sottocategoria
  (`setCategoryMobile`, toggle immediato) o casella nel modale di modifica.
- **Solo sulle sottocategorie**: `DbHelper.getSubCategories` fa `JOIN` sul parent, quindi una
  categoria principale non compare comunque su Android.
- ⚠️ **Fallback obbligatorio**: nessuna marcata → l'app mostra **tutte** le sottocategorie.
  Senza questo, aggiornare l'app prima di marcare qualcosa lascerebbe il picker vuoto e
  impedirebbe di inserire. Stesso fallback se la colonna manca (DB pre-v23): la query filtrata
  è in `try`, l'errore ricade sull'elenco completo.

---

## Budget: blocchi entrate e uscite nella griglia (1.25.17)

Nella griglia del Budget (tab 📊) il tipo di una categoria non era rappresentato in nessun modo,
e il parent `Entrate` — alfabetico come tutti gli altri — finiva in mezzo alle uscite: andava
cercato a ogni apertura della pagina. `getBudgetYear` ordina ora il blocco delle entrate per
primo; **dentro** ciascun blocco l'ordine resta quello di prima, alfabetico per nome del parent.
La griglia apre una banda di sezione ENTRATE/USCITE al cambio di blocco e segna ogni riga con un
accento colorato sulla colonna categoria.

⚠️ **Il tipo si ricava dal parent in due punti, che devono restare la stessa espressione**:
`COALESCE(p.type, c.type)` nell'`ORDER BY` di `getBudgetYear` e `typeOf()` in
[budget.js](src/main/resources/web/js/pages/budget.js). L'ordine delle righe lo decide il SQL, ma
le bande si aprono dove il **JS** vede cambiare il tipo: se le due divergessero, una banda
cadrebbe *dentro* un gruppo invece che al suo confine — senza errori, solo una pagina che si
legge male.

Due dettagli che sembrano arbitrari e non lo sono:

- **L'accento è un `box-shadow` inset, non un `border-left`.** La colonna categoria è
  `position:sticky` e warm_gray_dark/glassy ne riscrivono lo sfondo con `!important`: un bordo
  entrerebbe in conflitto con quelle regole.
- **Le bande non hanno né `data-row-over` né `.budget-cell`**, i due selettori su cui agiscono
  "solo rossi" e "solo mese corrente". È ciò che le lascia piene mentre il resto sbiadisce, così
  restano leggibili come intestazioni anche a griglia filtrata. Aggiungendo un filtro nuovo,
  verificare che non le colpisca.

---

## Budget "Da inizio anno": il metro è il piano, non il calendario

Il banner in cima alla scheda confronta lo speso col budget di **tutto l'anno**. La domanda è
quale riga di riferimento usare per dire se si è avanti o indietro, e la risposta **non è il
tempo trascorso**: il budget non esce in rate giornaliere uguali, è collocato mese per mese —
e circa metà, sui dati reali, in mesi scelti a mano.

Una spesa grossa ma **prevista** in un mese preciso (arredamento ad aprile, dentista a giugno)
col righello dei giorni manda il banner in rosso da lì fino a dicembre, pur essendo in linea:
è già uscita, e il piano lo sapeva. Col budget reale del 2026 il vecchio confronto diceva
"speso 81%, anno trascorso 72% → in ritardo" e proiettava **74.099 €** su un budget di 65.444;
il piano a settembre ne prevede l'**84%**, quindi l'81% è *sotto*, e la proiezione è 63.355 €.

| | formula |
|---|---|
| marker della barra | `expBudgetYtd / expBudgetFull` — quota di piano collocata entro il mese di taglio |
| proiezione | `expR / planFrac`, cioè *speso × annuo ÷ previsto* |
| soglia di affidabilità | `planFrac >= 1/6` (non più i 60 giorni) |

⚠️ **`expBudgetYtd` va sommato su `allRows`, non su `shown`**, esattamente come
`expBudgetFull`: filtrare i due su insiemi diversi darebbe alle due percentuali denominatori
diversi, e il marker cadrebbe nel punto sbagliato senza nessun errore visibile.

⚠️ **La soglia della proiezione è legata al piano, non ai giorni.** I 60 giorni di prima erano
la traduzione di "un sesto del periodo" (la regola del banner di Mese, che aspetta 5 giorni su
~30); ora che il divisore è la quota di piano, un sesto si scrive `planFrac >= 1/6`. È anche
più utile: un anno che concentra a gennaio ha una proiezione sensata già a fine gennaio.

**Il limite che resta, e perché c'è il "Restano".** Se una categoria ha solo il totale annuo e
nessun mese fissato, il piano la spalma in dodici parti: una spesa concentrata risulta in
anticipo, e nessun calcolo può saperlo — al budget non è mai stato detto *quando*. Per questo
il banner mostra anche **quanto resta del budget annuo**, l'unico numero che non dipende né dal
tempo né dalla forma del piano.

⚠️ Il banner della scheda **Mese** usa ancora il tempo trascorso, e deve continuare a farlo:
lì il budget del mese è un numero solo, senza forma interna, quindi il calendario è l'unico
riferimento disponibile. Le due schede si somigliano ma questo pezzo non va uniformato.

---

## Chiave `#` nella descrizione: lega movimenti diversi

Un anticipo e i suoi rientri hanno descrizioni diverse («salami 2026», «salami Francesco»),
e nessuna regola sulle parole sa dire a quale anticipo appartiene un rientro: due anticipi
simili («salami 2026» e «salami 2027») si confondono. Il legame lo scrive l'utente, come
**chiave** dentro la descrizione: `#salami26 salami Francesco`. Il resoconto la raggruppa con
**«Per chiave #»** (un gruppo per chiave, in alto quelle con l'ultimo movimento più recente,
«(senza chiave)» in fondo; stesso ordine per «Per descrizione»), e il modale transazione
suggerisce sotto la descrizione le chiavi usate di recente. Il clic **aggiunge** la chiave in coda
a quelle già scritte (`#regalo_lidia` + `#chiuso` → `#regalo_lidia #chiuso`), o in testa se non ce
n'erano: la prima chiave non cambia mai, perché è quella su cui raggruppa il resoconto.

⚠️ **La regola che riconosce la chiave sta in un posto solo: `descKey` / `descKeys` / `DESC_KEY_RE` in
[utils.js](src/main/resources/web/js/utils.js)**. `Database.getKeyedDescriptions` filtra solo
sul carattere `#` e restituisce le descrizioni intere: se anche il Java estraesse la chiave,
resoconto e suggerimenti potrebbero riconoscere cose diverse.

- `#` seguito da lettere, cifre, `_`, `-` ed **emoji**, in qualsiasi punto (`#☑️chiuso`,
  `#chiuso☑️`, `#prestito_☑️_chiuso`); lo spazio chiude la chiave. Non vale se attaccato a una
  lettera o cifra (`n#12`); maiuscole indifferenti. I caratteri ammessi stanno in
  `DESC_KEY_CHARS`, che usa anche il modale transazione per la chiave che si sta scrivendo.
  ⚠️ Un emoji è spesso più caratteri (selettore di variante, ZWJ, carnagione, indicatori
  regionali), e ognuno deve stare nell'elenco o la chiave si spezza a metà dell'emoji. E
  **mai `\p{Emoji}` / `\p{Emoji_Component}`**: comprendono anche `#`, e `#a#b` diventerebbe una
  chiave sola.
- **Per il raggruppamento conta solo la prima chiave**: un movimento sta in un gruppo solo, con
  due verrebbe sommato due volte. Le successive sono **marcatori** (`#chiuso`) da filtrare nel
  resoconto. ⚠️ Per questo i suggerimenti raccolgono **tutte** le chiavi (`descKeys`), non solo
  la prima: un marcatore sta sempre dopo, e con `descKey` non verrebbe mai proposto.
- I suggerimenti **non filtrano per categoria**, di proposito: la chiave nasce sull'anticipo e
  serve al rientro, che sta in un'altra categoria. Sono ordinati per **ultimo uso**, così le
  faccende aperte stanno davanti.
- Nel modale del resoconto il campo **Descrizione** accetta più voci separate da virgola (basta
  che ne contenga una) e `!` davanti per escludere: `!#chiuso` tiene le faccende non chiuse. La
  regola sta in `_reportSearchTerms` ([analytics.js](src/main/resources/web/js/pages/analytics.js))
  e si applica in `runReport`, **non nel DB**: la ricerca di `getTransactions` resta a voce
  singola, quella della pagina Transazioni.

**La ✕ su una chip toglie quella chiave da tutte le descrizioni** che la contengono: è la pulizia
delle faccende chiuse, che altrimenti restano fra i suggerimenti. La conferma prende il posto
delle chip **dentro** il modale (il modale è uno solo: `confirm()` chiuderebbe la transazione in
compilazione) e dice cosa cambia, compreso l'effetto meno visibile: nel resoconto quei movimenti
passano alla chiave che seguiva — `#oktoberfest #chiuso` finisce sotto `#chiuso` — o restano
senza gruppo. È **un gesto solo** (`CHIAVE TOLTA` in cronologia), quindi si annulla in un colpo.

- ⚠️ **Il testo nuovo lo calcola il JS** (`descSenzaChiave` in utils.js): il Java
  (`replaceDescriptions`) riceve coppie `{da, a}` di descrizioni intere e le scrive, senza
  riconoscere chiavi per conto suo — stessa regola di `getKeyedDescriptions`. Il confronto è
  esatto su `TRIM(description)`, e fa anche da guardia: una descrizione cambiata nel frattempo
  non corrisponde più e resta com'è.
- ⚠️ **Tocca anche le pianificate** (`getHashDescriptions` legge le due tabelle): ogni
  registrazione ricopia la descrizione della pianificata, e lasciata com'era rimetterebbe in giro
  la chiave appena tolta.
- Toglie la chiave esatta (`#pizza` lascia stare `#pizza-u13`), in qualsiasi maiuscola, con gli
  spazi attorno; se apriva la descrizione se ne va anche il separatore che la seguiva
  (`#dentista: otturazioni` → `otturazioni`). Il resto del testo non si tocca, doppi spazi
  compresi. Una descrizione fatta della sola chiave resta vuota.

Ha preso il posto di due cose: i suggerimenti di descrizione (`getTopDescriptions`) e la
modalità «rientri con il loro anticipo» del raggruppamento per descrizione, con le correzioni a
mano 🔗 salvate nel resoconto (`desc_joins`). Correzioni per descrizione, nel JSON di **un**
resoconto: non distinguevano due movimenti con lo stesso testo e diventavano invisibili appena
uscivano dal periodo. Un `desc_joins` rimasto in un resoconto salvato non lo legge più nessuno
e sparisce al primo salvataggio dal modale; `desc_match: 'loans'` vale come `'contains'`.

---

## Convenzioni

- **Lingua:** tutto in italiano (commenti, stringhe UI, messaggi errore)
- **Naming:** PascalCase classi, camelCase metodi/variabili, UPPER_SNAKE_CASE costanti, snake_case tabelle DB
- **Nessun test automatico** sulla logica — test manuale via UI. Fanno eccezione quattro verifiche di non regressione: `test-titoli.ps1` (portafoglio), `test-giornale.ps1` (cattura delle modifiche), `test-annulla.ps1` (annullamento, 74 scenari) e `confronta-query.ps1` (ogni lettura di `Database`, prima/dopo una modifica). Per la **resa grafica** esiste una verifica automatizzabile: vedi "Verifica visiva dell'UI" più sotto
- ⚠️ **I banchi di prova si misurano a differenze, mai a valori assoluti.** Partono da una copia del DB vero, il cui giornale contiene già le operazioni di chi usa l'app: un controllo che pretende `COUNT(*) = 0` passa solo il primo giorno
- **Nessun framework JS** — Vanilla JS puro
- **Guida dei campi:** il «?» accanto a un'etichetta si fa con `helpDot(testo)` ([utils.js](src/main/resources/web/js/utils.js));
  il fumetto è uno solo per tutta l'app, gestito in `ui-shell.js` (mouse, focus e tocco). Il testo
  descrive il comportamento **vero**: cambiando quello, va cambiata la guida (per i resoconti
  sta tutta in `_RM_HELP`, in `analytics.js`)
- **Simboli nei campi di testo:** l'attributo `data-simboli` su un campo di un modale gli dà il
  pulsante 😊 (inserisce un simbolo dove sta il cursore). La lista è **una sola**, `EMOJI_GROUPS`
  in [utils.js](src/main/resources/web/js/utils.js), la stessa dell'icona delle categorie: un
  simbolo si aggiunge lì, con le parole di ricerca, e compare in tutti e due
- **Commenti sezione** con separatori Unicode `── ──`
- **SQL:** text blocks Java (`"""..."""`)
- Non aggiungere feature extra o refactoring non richiesti
- **Commenti:** ammessi commenti esplicativi su funzioni e parti di codice (Java, JS, HTML, CSS); tenerli aggiornati quando si modifica il codice commentato, per evitare che vadano fuori sync

---

## UI — Temi

Quattro temi built-in, più quelli personalizzati dall'utente. **Il default è chiaro** (Warm Gray):
il tema scuro non è più il riferimento, ed è la causa della maggior parte delle trappole qui sotto.

| Tema | Chiave | Dove vive | `--bg` |
|---|---|---|---|
| 🪨 Warm Gray (default) | `warm_gray` | `:root` — **nessun** `data-theme` | `#fefdfc` |
| 📜 Carta | `carta` | `[data-theme="carta"]` | `#ece5d8` |
| 🌙 Warm Gray Dark | `warm_gray_dark` | `[data-theme="warm_gray_dark"]` | `#23211f` |
| 🪟 Vetro | `glassy` | `[data-theme="glassy"]` | `#161b25` |

Warm Gray e Carta sono chiari; Warm Gray Dark e Vetro scuri. **Warm Gray** è la palette chiara
`warm-gray` di [MangoDisk](https://github.com/harry0703/MangoDisk/tree/main/src/assets/themes)
(lì in oklch, qui convertita in hex): superfici piatte, grigi caldi tendenti al beige, sidebar
`#f4efea`, un solo accento arancio bruciato `#b64e00`, icone della sidebar monocrome, niente
gradienti né vetro, raggi più stretti (10/6/5 px), font di sistema (Segoe UI). Tutto il tema sta
in un solo blocco CSS annidato (`html:not(:where(...)) { & ... }`); la palette ha copie in
`_BUILTIN_VARS.warm_gray` (settings.js), nello sfondo del primo paint (index.html, e i due
colori Swing/Chromium in `App`/`MainWindow`) e in `chartColors()` (utils.js).
**Warm Gray Dark** (ex Petrolio) è la variante scura della stessa palette (blocco
`[data-theme='dark']` di MangoDisk): sidebar `#191715`, area di lavoro `#23211f`, card `#2d2b28`,
accento mango `#fd8204` con testo quasi nero sopra. È il gemello del chiaro — stessa struttura,
colori rovesciati — in un blocco annidato `[data-theme="warm_gray_dark"] { & ... }`. Un solo
scostamento voluto da MangoDisk: `--expense` è `#f66d67` e non il `#cc272e` del loro
`--destructive`, che è un fondo da bottone e come testo sulle card scende a 2,6:1.
⚠️ I raggi `--radius`/`--radius-ctl`/`--radius-pill` di `:root` valgono anche per Carta e
Vetro, che non li ridefiniscono: quelli di Warm Gray stanno nel blocco del tema (`&:root`).
⚠️ **Le due varianti si tengono allineate a mano**: un ritocco di struttura (sidebar, schede,
tabelle) fatto su una va riportato sull'altra.
⚠️ Cambiando font del corpo, verificare che `tnum` (applicato a tutte le celle) tocchi solo le
cifre: Inter allarga anche trattino, virgola e spazio ("Famiglia - Noi : Fuori").
I temi personalizzati (chiave `c:<id>`)
applicano le proprie variabili **inline** su `<html>`, quindi vincono su qualsiasi regola di tema.
`applyTheme()` ([settings.js](src/main/resources/web/js/pages/settings.js)) migra le chiavi
storiche: `dark`/`nebbia`→`warm_gray`, e `salvia`/`cristallo`/`nebula`/`twilight`/`chiaro`/`petrolio`→`warm_gray_dark`.
La migrazione è solo in lettura: il valore salvato in `appearance.theme` resta quello vecchio
finché l'utente non sceglie un tema (nessuna scrittura all'avvio).

**Regole da rispettare:**

- **Mai bianco puro** sui temi chiari — l'utente lo trova aggressivo. **Eccezione voluta:** le
  card di Warm Gray sono `#ffffff` come in MangoDisk (lo sfondo resta `#fefdfc`).
- **Gerarchia obbligatoria `bg3 < bg < bg2`**: le card (`bg2`) sono più chiare dello sfondo (`bg`),
  `bg3` è il livello più scuro (header tabella, righe alternate, hover). C'è anche `bg4`.
- ⚠️ **Molte regole base hanno colori fissi nati quando il default era scuro** (toast su fondo
  scuro, `color:#000` sulle superfici d'accento, trasparenze bianche per hover). Servono ancora a
  Warm Gray Dark e Vetro, quindi restano: Warm Gray e Carta le neutralizzano in blocchi di override
  dedicati. Aggiungendo una regola con un colore fisso, verifica che regga su **tutti e quattro**.
- ⚠️ **Il selettore del default elenca in negativo gli altri temi**
  (`html:not(:where([data-theme="carta"],...))`) e non `:not([data-theme])`: `applyTheme` imposta
  `dataset.theme = ""` — attributo **presente ma vuoto** — quindi `:not([data-theme])` non
  farebbe mai match. **Aggiungendo un tema built-in va aggiornata ogni occorrenza di quella lista.**
- Badge mensile/annuale sui temi chiari richiedono override con colori solidi (le trasparenze
  pensate per i temi scuri non funzionano).

Il commento in testa a [style.css](src/main/resources/web/css/style.css) tiene il dettaglio completo,
incluso il perché di `:where()` e cosa si rompe in silenzio se cala la specificità (testo dei bottoni
primari nero su blu, 3.79:1 — nessun altro sintomo visibile). Dopo aver toccato i temi, `check-ui.ps1`.

---

## UI — Layout per telefono (≤ 820px)

L'interfaccia nasce desktop, ma la stessa UI è raggiungibile dal browser del telefono via
`WebServer` (accesso LAN). Con sidebar fissa da 236px su ~390px di schermo restava una
striscia di contenuto: in fondo a [style.css](src/main/resources/web/css/style.css) c'è una
sezione **Responsive** con un unico `@media (max-width: 820px)` che rimedia. Sotto quella
soglia la sidebar diventa un **cassetto a scomparsa** (classe `nav-open` su `<body>`, aperta
dall'hamburger di `#mobilebar`, chiusa dal velo `#navScrim`, da Esc o da `navigate()`), le
griglie collassano su una colonna e le tabelle più larghe perdono le colonne accessorie.

⚠️ Regole da rispettare:

1. **La soglia 820px sta sotto il minimo della finestra desktop** (900px,
   `MainWindow.setMinimumSize`): è ciò che garantisce che in JCEF queste regole non si
   attivino mai. Alzando l'una o abbassando l'altro le due si incrociano e il desktop si
   ritrova il layout da telefono.
2. **La titlebar non va nascosta lì dentro.** In modalità browser la nasconde già `init.js`;
   in JCEF con zoom spinto il viewport può scendere sotto gli 820px, e nasconderla
   toglierebbe gli unici controlli finestra disponibili.
3. Le pagine che compongono le griglie **inline** dal JS (Reports soprattutto) si scavalcano
   solo per attributo: `[style*="grid-template-columns"]`. L'esclusione
   `:not([style*="min-width"])` protegge l'unica griglia che deve restare larga e scorrere.
4. Le colonne nascoste in Transazioni si scelgono **per classe** (`td-account`, `td-type`…);
   in Pianificate, che di classi non ne ha, **per posizione** — spostando una colonna lì
   vanno rivisti gli indici `nth-child`.

Si verifica come tutto il resto, dando una larghezza allo strumento:
`.\tools\screenshot.ps1 -Port 7891 -Width 390 -Height 844 -NoCache -Js "navigate('budgets')"`
e `.\tools\interact.ps1 -Port 7891 -Width 390 -Height 844 -Do "click #mbBurger; ..."`.

---

## Verifica visiva dell'UI (screenshot automatici)

**Le modifiche a CSS/layout/temi vanno verificate guardando l'app, non deducendole dal codice.**
Grep e lettura dei file dimostrano che una regola è scritta, non che si veda bene: il contrasto,
l'impaginazione e il cascade tra temi si giudicano solo sul rendering reale.

### Come funziona

Sfrutta due cose già presenti, senza installare nulla (niente Node/npm/Playwright):

1. **`WebServer`** espone UI + bridge API su HTTP → l'app è pilotabile da un browser normale,
   con dati veri e non una vista statica.
2. **Chrome** (già installato) guidato via **DevTools Protocol** (`--remote-debugging-port`).

### Prerequisiti

- App **in esecuzione** con WebServer attivo (Impostazioni → accesso LAN).
- Porta: **7890** in produzione. L'istanza lanciata da VSCode usa il DB di progetto
  (`D:\progetti-github\LucaMoneyManager\lucatest.db`) e conviene tenerla su una porta diversa (es. **7891**),
  così non c'è modo di confondersi coi dati reali su OneDrive.
- ⚠️ Prima di test che **scrivono**, verificare sempre su quale DB si sta operando:
  `getSettings` restituisce `db.path`.
- ⚠️ **E anche `backup.dir` — e `attachments.dir`, che ha lo stesso problema.** Le impostazioni
  stanno dentro il DB (`app_settings`): un DB di progetto che le avesse ereditate da quello vero
  punterebbe alle **cartelle di produzione su OneDrive**. Un «Backup e manutenzione ora»
  dall'istanza di sviluppo scriverebbe lì un `.bak` del DB di prova e — peggio — la rotazione a
  `backup.max` copie ne butterebbe fuori uno **vero**; togliere un allegato da una transazione
  di prova **eliminerebbe il file vero**. Per questo `copy-db.ps1` **non copia il file**:
  ricostruisce le tabelle e lascia `app_settings` del test com'è (vedi «Leggere il DB senza
  avviare l'app»). Le due cartelle si puntano in locale **una volta** — il backup su
  `D:\progetti-github\LucaMoneyManager\backups-test`, in `.gitignore` — e restano; a ogni giro lo script le
  stampa e **avvisa** se una è identica a quella di prod. Su un DB di test nato adesso
  `app_settings` è vuota: senza cartella backup l'app rifiuta il backup, senza cartella allegati
  rifiuta gli allegati — non scrive da nessuna parte.

### Uso

```powershell
# Screenshot di una pagina (il -Js gira nella pagina: vede navigate, applyTheme, currentPage...)
.\tools\screenshot.ps1 -Port 7891 -Js "navigate('budgets')" -Out budget
.\tools\screenshot.ps1 -Port 7891 -Js "applyTheme('carta'); navigate('transactions')" -Out tx-carta

# Controllo automatico su tutte le pagine: errori JS, overflow-X, elementi che sforano,
# contrasto WCAG sui bottoni pieni
.\tools\check-ui.ps1 -Port 7891 -Theme carta
.\tools\check-ui.ps1 -Port 7891 -AllThemes            # tutti e 4 i temi (~50s)
.\tools\check-ui.ps1 -Port 7891 -NoShots              # solo diagnostica, niente PNG
```

Gli screenshot finiscono in `tools/screenshots/` (in .gitignore: sono artefatti, non codice).

**Opzioni utili di `screenshot.ps1`:**

| Opzione | A cosa serve |
|---|---|
| `-Stamp` | nome progressivo (`out-001.png`, `-002`…): mai sovrascritto |
| `-Probe` | solo la misura JS, nessun PNG — il modo più rapido di leggere uno stato |
| `-NoCache` | ignora la cache HTTP: **da usare dopo aver ridistribuito CSS/JS** |
| `-FullPage` | cattura l'intera pagina, non solo la viewport |
| `-SettleMs` | forza un'attesa fissa; di default l'attesa è automatica |

L'attesa è **automatica**: lo script aspetta documento pronto, rete ferma e DOM stabile
(tipicamente ~0,5s invece di 7s fissi), con un tetto di `-MaxWaitMs`. Aspetta anche **dopo**
il `-Js`, perché `navigate()`/`applyTheme()` ridisegnano: scattare subito catturerebbe il
render precedente.

`-Js` supporta `await` diretto e più istruzioni separate da `;` (l'ultima fa da valore di
ritorno, come nella console del browser):
```powershell
-Js "(await api.getSettings())['db.path']"          # su quale DB sto lavorando
-Js "applyTheme('carta'); navigate('budgets'); currentPage"
```

`-Js` serve soprattutto a **misurare** invece che stimare — es. leggere i colori calcolati:
```js
getComputedStyle(document.querySelector('.btn-primary')).color   // "rgb(255, 255, 255)"
```

### Pilotare l'app davvero: `interact.ps1`

`screenshot.ps1 -Js` chiama le funzioni dell'app **scavalcando l'interfaccia**: verifica che la
logica sia giusta, non che un bottone sia collegato a quella logica. `tools\interact.ps1` inietta
invece eventi veri via CDP `Input.*` — indistinguibili da mouse e tastiera reali. Serve per menu
contestuali (richiedono un vero tasto destro con coordinate), handler agganciati per delega,
dialog, hover, focus, scorciatoie.

```powershell
.\tools\interact.ps1 -Port 7891 -Do "goto transactions; rightclick #txBody tr; expect #ctxMenu; shot menu"
.\tools\interact.ps1 -Port 7891 -DoFile .\mio-flusso.txt      # un'azione per riga, per i flussi lunghi
```

Azioni (`-Do`, una per riga o separate da `;`): `goto` · `click` · `rightclick` · `dblclick` ·
`hover` · `type` · `key` · `wait` · `shot` · `expect`/`expectnot` (verificano la visibilità e
stampano l'esito) · `eval`. Il selettore è CSS normale; `<css>|<testo>` sceglie il primo elemento
che contiene quel testo (es. `click .ctx-item|Duplica`).
`key` accetta i modificatori come prefisso (`key Alt+ArrowLeft`, `key Ctrl+Shift+F`).
⚠️ `eval` deve stare su una riga sua: è l'unica azione in cui i `;` non separano, appartengono al JS.

### Leggere l'esito: la riga `PIXEL`

Ogni scatto stampa `PIXEL <hash> <3 colori campionati>`. Serve a non farsi ingannare da una
**vista in cache** del PNG: se l'immagine sembra invariata ma l'hash cambia, è stantia la
vista, non il rendering. I colori dicono a colpo d'occhio quale tema è a schermo, senza
nemmeno aprire il file:

```
PIXEL F0783EE7  #ffffff #f4efea #fefdfc     <- warm_gray (bianco + beige della sidebar)
PIXEL 82FE213E  #f4ede0 #f4ede0 #f4ede0     <- carta  (beige)
PIXEL BDD168D7  #2d2b28 #191715 #2d2b28     <- warm_gray_dark (grigio caldo scuro)
PIXEL A4E0F03C  #222732 #222c40 #212631     <- vetro/glassy (blu-grigio scuro)
```

⚠️ **Su vetro i campioni NON coincidono con `--bg`, e non è un errore.** Negli altri tre temi
`--bg2`/`--bg3` sono colori solidi, quindi il campione corrisponde a un valore che trovi nel CSS.
Su vetro sono trasparenze (`rgba(255,255,255,.045)` e `.085`) composte sopra la base `#161b25`:
il campione mostra il **risultato della composizione**, mai il fondo nudo.
`#161b25` + 4,5% di bianco = `#21262f`, che è quanto si legge sopra.

Corollario pratico: per sapere quale tema è attivo **non dedurlo dai colori** — chiedilo:

```powershell
.\tools\screenshot.ps1 -Port 7891 -Probe -Js "document.documentElement.dataset.theme"
```

Vale doppio perché warm_gray non imposta `data-theme` (resta stringa vuota) e i temi personalizzati
valgono `c:<id>`: sono gli unici due casi in cui la risposta non è il nome di un tema built-in.

### Limiti (importanti)

- **Chrome non è JCEF**: stesso motore Chromium, ma font, emoji e `backdrop-filter`
  (tema glassy) possono rendere diversamente. Ottima approssimazione, non prova definitiva.
- **Non copre Swing**: titlebar custom, tray, splash, dialog nativi, resize handles.
  Quella parte resta verificabile solo a mano. In modalità browser la titlebar è nascosta:
  per ispezionarla serve `-Js "document.getElementById('titlebar').style.display='flex'"`.
- ⚠️ **Riaprire lo stesso path può mostrare una copia vecchia.** Chi legge i PNG (editor,
  visualizzatori, agenti) può servirli dalla cache: si finisce per giurare che il rendering
  sia sbagliato quando il file su disco è giusto. Difese: usare `-Stamp` quando si
  confrontano più scatti, e **credere alla riga `PIXEL`** più che all'immagine.
- ⚠️ **Dopo aver ridistribuito CSS/JS** in `target/classes/web/`, usare `-NoCache`: Chrome
  riusa il foglio di stile precedente e mostrerebbe la versione vecchia.

---

## Leggere il DB senza avviare l'app: `db.ps1`

Tutto quanto sopra richiede l'**app accesa**: `screenshot.ps1 -Probe` passa dalle api del
bridge, quindi a app chiusa non risponde. `tools\db.ps1` legge invece il file SQLite
direttamente e funziona sempre.

```powershell
.\tools\db.ps1 "SELECT COUNT(*) FROM transactions"
.\tools\db.ps1 -Database prod "SELECT * FROM accounts" -Limit 50
.\tools\db.ps1 -File .\query.sql -Json -Quiet
```

`-Database local` (default) è `D:\progetti-github\LucaMoneyManager\lucatest.db`, `prod` è quello su OneDrive;
accetta anche un path esplicito. Ogni esecuzione stampa in testa **quale DB** ha aperto, con
dimensione e data di modifica — è l'errore che costa di più. Altre opzioni: `-Limit`
(default 200), `-Json`, `-Quiet` (niente intestazione, output parsabile).

Per **rifare il DB di test sui dati veri** c'è `tools\copy-db.ps1` (il motore è
[CopiaDb.java](tools/CopiaDb.java), come `DbQuery.java` per `db.ps1`): prod → test in una
direzione sola (l'inversa sovrascriverebbe i dati veri). Mostra i due DB e le cartelle impostate
nel test, e chiede conferma con INVIO (`-Yes` per saltarla). Il DB di test viene ricostruito
senza copie di sicurezza: è una copia di lavoro, si rigenera rilanciando lo script. Si ferma
prima di toccare qualcosa se il DB di test è bloccato dall'app aperta.

**Non copia il file**: droppa e ricrea le tabelle del test rileggendole da prod, che apre in sola
lettura (`ATTACH … ?mode=ro`: il driver rifiuta ogni scrittura, come in `DbQuery`). Fa eccezione
`app_settings`, di cui restano **le righe** — cartella backup, cartella allegati e ogni altra
preferenza sono quelle del test, non di prod. La copia di file le riportava indietro tutte, e il
DB di progetto andava ripuntato in locale a ogni giro.

⚠️ Su cosa si regge, da non toccare:

1. **Una transazione sola.** SQLite ha il DDL transazionale: DROP + CREATE + INSERT sono atomici,
   e la verifica contro prod (schema, righe di ogni tabella, contatori, `integrity_check`) gira
   **prima** del COMMIT. Se qualcosa non torna, ROLLBACK e il test resta com'era — misurato: dopo
   un COMMIT fallito il file è byte-identico. La copia di file poteva lasciarlo a metà.
2. **Indici, trigger e viste dopo i dati.** I 57 trigger di cattura scrivono in `change_log` a
   ogni INSERT: creati prima, il giornale del test si riempirebbe di una riga per ogni riga
   copiata.
3. **Foreign key spente** per tutto il lavoro: accese, un DROP TABLE innesca le CASCADE o viene
   rifiutato, e l'ordine dei DROP diventerebbe un problema.
4. **`sqlite_sequence` si copia.** Il contatore AUTOINCREMENT può essere più alto di `MAX(id)`
   (righe eliminate) e decide l'id della prossima riga. Le `sqlite_stat*` no: `PRAGMA optimize`
   le rifà alla chiusura dell'app.
5. **Di `app_settings` restano le righe, non gli oggetti attorno**: indici e trigger si rifanno da
   prod come per ogni altra tabella (sono derivati, e quelli vecchi possono riferirsi a tabelle
   che prod non ha). Se la tabella manca del tutto, nasce vuota.

Ne discende che il DB di test ha sempre lo **schema di prod**, anche se l'app di sviluppo l'aveva
già migrato più avanti (`schema_version` compresa): la migrazione a cui si sta lavorando si
riprova sui dati veri a ogni giro.

**Read-only per costruzione**: `tools/DbQuery.java` apre la connessione con
`SQLiteConfig.setReadOnly(true)`, quindi il driver rifiuta ogni DML (`SQLITE_READONLY`) — non
è una convenzione da ricordare, è un vincolo. Non disturba il lock dell'app né la
sincronizzazione OneDrive, e SQLite ammette più lettori: si può interrogare anche ad app
aperta. Non installa niente: usa il driver `sqlite-jdbc` già dentro `target/moneymanager-*.jar`
(fallback sulla cache `~/.m2`) e gira in *source-file mode* di Java 25, senza compilazione.

⚠️ Tre trappole già pagate, da non ripetere:

1. Il parametro è **`-Database`, non `-Db`**: `db` è l'alias del parametro comune `-Debug` e
   PowerShell rifiuta lo script all'avvio per collisione di alias.
2. `-Dstdout.encoding=UTF-8` sulla riga di comando **non funziona**: PowerShell 5.1 spezza
   l'argomento sul punto e java non trova la main class. L'UTF-8 lo imposta `DbQuery` da sé su
   `System.out`/`err`, altrimenti le accentate dei nomi di categorie e conti escono come `?`.
3. Serve `--enable-native-access=ALL-UNNAMED`, altrimenti Java 25 antepone quattro righe di
   WARNING a ogni risultato (sqlite-jdbc carica una libreria nativa).

⚠️ **I dati anteriori a marzo 2026 non sono normale amministrazione**: importati da un
programma precedente, e il 2025 contiene un'eredità e il saldo del mutuo (ottobre 2025 da solo
vale il 69% delle entrate della finestra ago 25 → lug 26). Qualsiasi analisi su medie, mediane
o tassi va filtrata da `2026-01-01` in avanti, salvo diverso accordo.

---

## Verifica di non regressione sui titoli: `test-titoli.ps1`

Il portafoglio è l'unico punto in cui l'app **crea denaro**: una plusvalenza non è un
giroconto. Se il calcolo sbaglia i saldi restano plausibili e non se ne accorge nessuno per
mesi — motivo per cui questa parte, sola in tutto il progetto, ha una verifica automatica.

```powershell
.\tools\test-titoli.ps1                 # sul DB di progetto
.\tools\test-titoli.ps1 -Database prod  # sui dati veri, senza toccarli
.\tools\test-titoli.ps1 -Verbose        # stampa anche atteso/ottenuto di ogni controllo
.\tools\test-titoli.ps1 -Keep           # conserva la copia per ispezionarla
```

**Ottantanove controlli** su quattro suite: azioni (acquisto con commissione, vendita in utile e
in perdita, imposta differita anche a posizione chiusa, rifiuti attesi, annullamento),
obbligazioni (prezzo in percentuale, vendita parziale, rimborso a scadenza, e il rateo lordo
d'acquisto: non tocca il PMC, esce dal conto liquidità insieme al carico, compare come riga di
storico dedicata, sparisce annullando l'acquisto), cedole/dividendi (che devono restare
**dentro** budget e previsioni, e nascere col tag Investimenti sia dalla pagina sia da una
pianificata) e **difese** — quello che l'utente può fare per sbaglio:
smontare una vendita dalla pagina Transazioni, e spostare o eliminare la categoria in cui
l'app registra le plusvalenze (dopo uno "sposta ed elimina" la vendita successiva deve
scrivere nella destinazione scelta, senza far rinascere la categoria vecchia).

Le proprietà difese sono quelle che si rompono in silenzio: il conto investimenti si muove
sempre del **solo carico**, mai del ricavo; annullare un'operazione riporta i saldi esattamente
dov'erano; e nessuna singola scrittura di un'operazione può sparire da sola.

⚠️ **Lo strumento scrive** — compra, vende, annulla. Per questo non lavora mai sul DB indicato
ma su una **copia temporanea**, che cancella alla fine. Da qui due comodità: si lancia ad app
aperta senza contendere il lock, e
`-Database prod` è innocuo perché i dati veri vengono solo letti per fare la copia.

Il classpath mette `target\classes` **prima** del fat JAR: nel JAR ci sono le classi
dell'ultima build, in `target\classes` quelle appena compilate. Senza quest'ordine si
verificherebbe il codice vecchio credendo di provare il nuovo — quindi prima serve
`mvn -o compile`. Esce con codice diverso da zero se un controllo fallisce.

⚠️ **`mvn -o compile` è incrementale e può dire `BUILD SUCCESS` su un albero che non compila.**
Ricompila i soli sorgenti più recenti dei rispettivi `.class` e risolve gli altri dalle classi
già in `target\classes`: togliendo un metodo da una classe, chi lo chiama continua a vedere la
versione vecchia e non protesta. Da lì in poi i banchi provano un misto di codice nuovo e
vecchio. Dopo aver **rimosso o rinominato** qualcosa di pubblico, `rm -rf target/classes/com` e
ricompilare — oppure fidarsi solo di una compilazione pulita.

---

## Verifica di non regressione sulla cronologia: `test-giornale.ps1`

Il giornale registra ciò che serve ad **annullare**: se sbaglia, i dati restano plausibili e lo
si scopre il giorno in cui si prova a tornare indietro. Difende le proprietà che cedono in
silenzio.

```powershell
.\tools\test-giornale.ps1                 # sul DB di progetto
.\tools\test-giornale.ps1 -Database prod  # sui dati veri, senza toccarli
.\tools\test-giornale.ps1 -Verbose        # stampa anche atteso/ottenuto
```

**Cinquantanove controlli**, in dodici gruppi:

| gruppo | cosa difende |
|---|---|
| schema e trigger | i 57 trigger ci sono tutti, e quello di `app_settings` tiene fuori lo stato di navigazione |
| **avvio a scrittura zero** | change counter nell'header, dimensione e mtime invariati dopo una seconda apertura. Su OneDrive un avvio che scrive costa il ricaricamento del file **a ogni apertura, per sempre** |
| una lettura non lascia traccia | stesso danno, moltiplicato per ogni pagina aperta |
| un gesto con le sue figlie | eliminando una transazione con split e tag, il giornale deve averle **tutte** (le figlie arrivano dalle `ON DELETE CASCADE`): senza, l'annullamento restituirebbe il guscio, con i totali per categoria sbagliati e nessun segnale |
| **un orologio solo** | il gesto e la riga che ha creato portano la **stessa ora**, e nessuna tabella ha più un DEFAULT in UTC. Vedi "L'ora: un orologio solo" |
| preferenze sì, navigazione no | cambiare periodo in Transazioni non deve scrivere in cronologia |
| gesto fallito | niente operazione, niente dati, **nessuna riga orfana** (`op_id IS NULL`): una riga orfana verrebbe assegnata al gesto successivo, cioè a quello sbagliato |
| cambio di database | rifiutato a metà gesto (`close()` non chiude con lavoro in volo: la connessione vecchia resterebbe **orfana**, col lock su OneDrive per sempre), e un cambio legittimo non ruba il contesto alla richiesta che l'ha chiesto |
| il vecchio `.log` non si scrive più | cinque gesti veri producono **una riga di cronologia ciascuno** e **non toccano di un byte** il file di testo, che dalla 1.26.0 è un archivio di sola lettura |
| **backup a caldo** | il `.bak` nasce a connessione aperta, è integro, contiene gli stessi dati **e il proprio giornale** (che ha preso il posto del sidecar); dentro un'operazione è rifiutato e **non lascia il file parziale da 0 byte** |
| **potatura** | con retention 0 non si pota; con retention 30 restano solo le operazioni dentro la finestra e le loro righe di dati **se ne vanno con loro** — è il controllo che smaschera la connessione esclusiva senza `foreign_keys=ON`, dove resterebbero tutte |
| **potatura a mano** | usa i giorni chiesti e non la retention, funziona anche con la retention a 0, e **fa il backup prima di tagliare** — dimostrato non contando i file (due backup nello stesso secondo hanno lo stesso nome e si sovrascrivono) ma verificando che la copia contenga ancora le operazioni che il taglio ha portato via |
| **ripristino a caldo** | il `.bak` prodotto così si rimette davvero al suo posto, e quello che è successo dopo sparisce |

Il gruppo sul `.log` difende il passaggio alla 1.26.0. Fino alla fase 2 faceva il confronto
opposto — una riga di log e una di `op_log`, stessa etichetta — per dimostrare che nel passaggio
non si perdeva niente.

Valgono le stesse regole di `test-titoli.ps1`: **lo strumento scrive**, quindi lavora su una
copia temporanea che cancella alla fine, si può lanciare ad app aperta, e `-Database prod` è
innocuo. Il classpath mette `target\classes` **prima** del fat JAR, quindi serve prima
`mvn -o compile`.

---

## Audit dell'annullamento: `test-annulla.ps1`

Per ogni **tipo** di scrittura dell'app: esegue il gesto, lo annulla dal solo giornale, e
confronta **l'intero database riga per riga** con com'era prima.

```powershell
.\tools\test-annulla.ps1                 # sul DB di progetto
.\tools\test-annulla.ps1 -Database prod  # sui dati veri, senza toccarli
.\tools\test-annulla.ps1 -Verbose        # stampa il motivo anche dove l'esito è quello atteso
```

⚠️ **Il confronto è sul contenuto completo di tutte le tabelle journalate, non sui saldi né su
qualche campo scelto a mano.** È l'unico modo per vedere i danni che non si vedono: la riga
figlia sparita, il tag perso, il prezzo medio ricalcolato invece che ripristinato. Un banco che
guardasse solo i totali li dichiarerebbe tutti superati — ed è esattamente l'errore che ha
lasciato passare per mezza giornata il bug di `INSERT OR REPLACE` qui sotto.

**74 scenari**: 70 che devono tornare **identici** (conti, categorie con riassegnazione,
transazioni con split e tag, giroconti, allegati, tag, note, budget in tutte le forme
— compresa la generazione da ~300 scritture — pianificate con avanzamento, l'intero
portafoglio, previsioni, report, periodi, preferenze) e **4 che devono essere rifiutati**,
perché annullare lì farebbe danno:

| rifiuto atteso | chi lo intercetta |
|---|---|
| annullare un acquisto che ha già una vendita | controllo 1 (stessa riga `portfolio` toccata dopo) |
| ripristinare una transazione il cui tag è stato poi eliminato | controllo 2 (dipendenza mancante) |
| annullare un budget la cui categoria è stata poi eliminata | tutti e tre |
| annullare la prima registrazione di una pianificata registrata due volte | controllo 1 |

⚠️ Un rifiuto con un messaggio opaco (`FOREIGN KEY constraint failed`) conta come fallimento
quanto un annullamento sbagliato: il banco verifica che il motivo sia leggibile.

Gli stessi quattro scenari girano poi **due volte ancora**: con `annullaACatena` (che annulla
anche l'insieme minimo di chi blocca) e con `riportaA` (che annulla tutto ciò che è venuto
dopo). In entrambi i casi il database deve tornare al punto fissato prima del gesto.

⚠️ **L'annullamento a catena applica gli inversi di tutte le operazioni come UN solo gesto.**
Annullarle una per una non funzionerebbe: ogni annullamento è a sua volta un'operazione che
tocca quelle stesse righe, quindi l'annullamento della seconda diventerebbe subito un conflitto
per la prima. In cronologia resta una riga sola, che si può disfare in un colpo.

Il settantaduesimo scenario sta a sé, nel gruppo **`RIPORTA INDIETRO CON ANNULLAMENTI IN
MEZZO`**: una nota eliminata, rimessa annullando, **rieliminata a mano** e rimessa di nuovo, poi
riportata indietro tutta. Difende l'invariante di `riportaA` — l'insieme comprende anche le
operazioni già annullate, vedi "Le due strade larghe" — ed è il caso che l'ha rotta nell'uso
vero. Se torna a fallire, è tornato il filtro `stato='attiva'`.

⚠️ La seconda eliminazione è un **gesto vero**, non l'annullamento dell'annullamento: da quando
un annullamento non si annulla, quella catena non è più producibile — né dalla pagina né dal
Bridge. Questa ha la stessa forma (due attive che inseriscono entrambe) ed è anche più
realistica. Verificato rimettendo il filtro: l'esito è `[DIFFERENZE] notes: 1 non tornate`.

Gli altri due sono arrivati da una sessione di test esplorativi (simulare operazioni vere e
provare i ripristini in condizioni strane), non da un caso d'uso singolo: **`ANNULLA A CATENA
DOPO UN REDO`** (una transazione con split e tag, modificata, annullata, ri-fatta con `↷ Ripeti`
sul gesto, poi ricatenata) e **`RIPORTA INDIETRO CON UNA CATEGORIA NATA E MORTA NELLA FINESTRA`** (categoria
creata, usata da una transazione, sposta-ed-eliminata, tutto nella stessa finestra). Difendono
i due errori descritti in "Due errori nel combinare più operazioni" qui sopra. Se tornano a
fallire con un messaggio su `transaction_splits` o su una categoria "che non esiste più", sono
tornati quei due bug.

**Non copre** tre scritture, e per scelta: `seedExampleData` (procedura di primo avvio),
`syncCardSettlements` (automatica, e già coperta da `test-titoli.ps1` per i suoi effetti) e
`importPending` (richiede un `pending.jsonl` vero).

---

## Verifica di non regressione sulle letture: `confronta-query.ps1`

`test-titoli.ps1` controlla regole scritte a mano; questo strumento risponde a un'altra
domanda: **la modifica che sto facendo cambia un numero che l'app mostra?** È la rete sotto
ogni intervento su `Database.java` che *non dovrebbe* cambiare nulla (riscrittura di query,
frammenti SQL messi in comune, ottimizzazioni), e dice esattamente cosa si sposta quando
invece un cambiamento è voluto.

```powershell
.\tools\confronta-query.ps1                  # modifiche in corso contro HEAD, sul DB di progetto
.\tools\confronta-query.ps1 -Database prod   # sui dati veri, senza toccarli
.\tools\confronta-query.ps1 -Rif HEAD~1      # l'ultimo commit contro quello prima
.\tools\confronta-query.ps1 -Keep            # conserva la cartella di lavoro in %TEMP%
```

**Come lavora.** Estrae i sorgenti di `-Rif` con `git archive` e compila con `javac`, **con lo
stesso comando**, quella versione e il working tree. Copia il DB una volta sola, così le due
versioni leggono gli stessi byte. Poi [ConfrontaQuery.java](tools/ConfrontaQuery.java) chiama
circa 250 letture di `Database` (conti, categorie, transazioni con i filtri della pagina,
pianificate, portafoglio, budget, dashboard, Analytics, previsioni, più `generateBudget` in
fondo) e salva per ognuna il risultato e il **testo SQL** di ogni query, intercettato da una
spia sulla `Connection`. Due scenari: `reale`, e `escluse`, con le categorie più usate (anche
dagli split) marcate escluse da budget. Senza il secondo, il filtro sulle escluse non
verrebbe mai messo alla prova, perché sui dati veri quasi nulla ci ricade.

**Come si legge.**
- `risultati` è l'esito: IDENTICI → exit 0; DIVERSI → exit 1, con il punto esatto in cui il
  JSON diverge (es. `current_partial_net: -3271.7` → `-2739.54`).
- `testo SQL` è informativo: elenca le chiamate con SQL cambiato **e** risultato identico,
  che è normale per una riscrittura ma sospetto se non si voleva toccare quella query. Gli
  spazi non contano (a capo, rientri, spazi attorno a parentesi e virgole).
- Il riferimento gira **due volte**: una chiamata che cambia fra le due esecuzioni dello
  stesso codice non è deterministica e viene elencata a parte, invece di far fallire il
  confronto per un motivo finto.

⚠️ Quattro dettagli su cui si regge, da non togliere:
1. **`-Xprefer:source` in `javac`.** Il fat JAR contiene anche le classi dell'app, compilate
   all'ultimo `mvn package`. Con la regola di default ("vince il più recente") `javac`
   potrebbe usare quelle invece dei sorgenti estratti, e si confronterebbe altro codice.
2. **Stesso nome di file per la copia in tutte le esecuzioni** (`lavoro.db`): alcune letture
   restituiscono il path del DB, e con nomi diversi risulterebbero cambiate.
3. **Gli id da iterare si leggono con una connessione a parte**, prima di aprire `Database`:
   se venissero dal codice sotto esame, una modifica a `getAccounts` cambierebbe l'elenco
   stesso delle chiamate.
4. **Chiavi ordinate prima di serializzare**: `Map.of` ha un ordine di iterazione diverso a
   ogni avvio della JVM, e senza questo due esecuzioni dello stesso codice non coinciderebbero.

**Limiti.** Copre `Database` e basta: non il `Bridge`, non il JS, non la resa (per quella c'è
"Verifica visiva dell'UI"). Le date dei parametri sono relative a oggi, e le due versioni girano
a pochi secondi l'una dall'altra. Sulle scritture copre solo `generateBudget`: per acquisti,
vendite e annullamenti c'è `test-titoli.ps1`. Dura circa un minuto.

---

## Funzionalità principali

Dashboard · Conti (tipi, valute, icone emoji, colori) · Transazioni (split, tag, riconciliazione) · Categorie (gerarchiche, colori, filtri per Android/esclusione/portafoglio/natura) · Budget (mensile/annuale, master amount) · Pianificate (ricorrenti, previsioni) · Portfolio (ticker, buy/sell, dividendi) · Report (Chart.js) · Note (editor Quill, lazy-load) · Impostazioni (tema, backup)

---

## Android: il DB e la coda via Microsoft Graph (dal 2026-12-09)

Il telefono **non scrive mai nel DB**. Ne legge una copia locale in sola lettura e mette i
movimenti nella coda `pending.jsonl` accanto al DB; il desktop la importa (`importPending`,
idempotente su `imported_pending`) e marca le righe `applied`. Il formato delle righe e tutto il
lato desktop sono quelli di prima.

**Cosa è cambiato il 2026-12-09, e perché.** Fino ad allora DB e coda passavano dall'app OneDrive
via SAF. Quel giorno OneDrive ha cominciato a **dichiarare la coda non scrivibile**: per qualsiasi
modalità (`w`, `rw`, `wt`) restituiva la propria copia in cache aperta in sola lettura → `write
failed: EBADF`. Nessuna impostazione lato utente lo cambia, e Microsoft non ha mai promesso che
l'app OneDrive lasci scrivere le app di terzi: la strada supportata è Graph. Era anche la causa
del vecchio «non carica mai in background senza uno swipe nell'app OneDrive». ⚠️ **Non tornare a
SAF** nemmeno per leggere il DB, che lì funzionava: con due vie le scelte da fare sono due (il
file col selettore di Android, la cartella su Graph), ed era proprio il giro macchinoso che
l'utente ha bocciato provando l'app da zero.

### Un posto solo: Impostazioni → OneDrive

«Collega OneDrive», poi «Scegli il DB»: un **navigatore delle cartelle di OneDrive dentro l'app**
(il selettore di Android non le mostra) che elenca solo cartelle e file `.db`. Toccando il DB,
quella cartella diventa la cartella del DB **e** della coda: la coda sta accanto al DB perché è
lì che il desktop la cerca (`pendingQueuePath`). Si salvano `driveId` + **id della cartella** +
nome del DB, e i file si indirizzano come `/drives/{d}/items/{cartella}:/{nome}:` — per cartella,
non per id del file, così un file cancellato e ricreato resta raggiungibile.

⚠️ **Cambiando cartella, o scollegando l'account, si dimentica ciò che il telefono sapeva della
coda di prima** (`PendingQueue.dimenticaCoda`: copia letta e movimenti inviati). Non è pulizia:
la riconciliazione (qui sotto) rimanderebbe nella cartella nuova tutte le righe inviate a quella
vecchia, perché il DB nuovo non le ha importate — e il desktop dell'altro DB le importerebbe.
L'outbox invece resta: sono movimenti mai partiti, e partono verso la cartella scelta.

### Il DB: si scarica solo se è cambiato (`DbOneDrive`)

Confronto sul **cTag** (cambia col contenuto; l'eTag anche per un rinomina). Il file nuovo si
scarica a parte, si controlla — dimensione attesa, si apre come SQLite — e solo allora prende il
posto della copia vecchia con un **rename**: un download a metà non lascia mai il telefono senza
DB. Una connessione aperta continua a leggere la copia vecchia finché `DbHelper` non la riapre
(`usaFile` → `daRiaprire`, alla prossima query): chiuderla subito la strapperebbe a una lettura
in corso su un altro thread.

### La coda: outbox, poi un PUT condizionato (`PendingQueue`, `CodaOneDrive`, `InvioCodaWorker`)

```
Salva → outbox.jsonl (filesDir, AtomicFile: non può fallire per la rete)
      → InvioCodaWorker (WorkManager, vincolo rete) → CodaOneDrive.sincronizza:
        GET pending.jsonl + eTag (404 = vuoto) · aggiunge per id · riconcilia · annulla
        PUT con If-Match: eTag  (If-None-Match: * se non c'era) · 412/409 → rilegge, max 3
        → confermaInvio (toglie dall'outbox solo la fotografia) · salvaCache
```

Le regole che lo tengono in piedi:

1. **`If-Match` sull'eTag è ciò che non cancella il lavoro del desktop.** Il PUT riscrive il file
   intero: senza condizione, una riscrittura del desktop (righe marcate `applied`) arrivata fra il
   GET e il PUT sparirebbe in silenzio.
2. **Si aggiunge per `id`**: se il PUT riesce ma la risposta si perde, il giro dopo trova le righe
   già lì e non le duplica.
3. **Il giro toglie dall'outbox solo ciò che stava nella sua fotografia** (presa sotto lock): quello
   che si salva mentre il giro è in rete resta per il giro dopo.
4. **Annullare non cancella una riga**: accoda `{"op":"cancel","id":…}`, che il giro applica
   marcando la riga `applied` + `cancelled` (il desktop la salta già). L'operazione si accoda
   **anche** se il movimento era ancora nell'outbox: il worker può averlo già fotografato.
5. **Riconciliazione**: le righe inviate negli ultimi 60 giorni che non stanno più nel file e che
   il DB non ha importato si rimandano (copie di conflitto del client OneDrive del PC, riscritture
   che le hanno scavalcate). Sempre sicuro, perché il desktop non importa due volte lo stesso id.
   ⚠️ **Gira solo se `imported_pending` della copia locale si legge**: senza, una riga potata dal
   desktop dopo l'import sembrerebbe persa, e la si rimanderebbe.
6. **L'invio lo accoda chi salva** (`AddTransactionActivity`), non la schermata principale al
   ritorno: dal widget l'inserimento si apre da solo e nessuno raccoglierebbe il risultato.

### Il saldo: delta per id, non per `applied`

Il saldo mostrato somma le pendenti (`PendingQueue.deltasByAccount`). ⚠️ **Una pendente si conta
se il suo `id` non è in `imported_pending` della copia del DB che si sta mostrando**, non se è
`applied:false`: coda e DB arrivano in momenti diversi, e col flag una riga già importata sul PC
ma non ancora nella copia del telefono sparirebbe dal saldo per un po'. Per id, ciò che il DB
contiene si esclude e ciò che non contiene si aggiunge, qualunque sia la freschezza dei due.
Se `imported_pending` non si legge si ricade sul flag. Stesso criterio per «Da importare».

### Il controllo a ogni avvio

A ogni avvio, swipe e ritorno da Impostazioni — e quando l'app torna in primo piano dopo almeno
due minuti — `MainActivity` controlla rete, token silenzioso e DB nella cartella (scaricandolo
se è cambiato), poi allinea la coda. L'esito sta **sempre** nel sottotitolo, sotto il nome del
DB: `OneDrive ✓` · `offline · dati del …` · `⚠ accesso a OneDrive scaduto` (dialog
**Ricollega**) · `⚠ DB non trovato su OneDrive` (rimando a Impostazioni).

⚠️ **«Ricollega» non è un nuovo login**: in modalità account singolo MSAL rifiuta `signIn` se un
account c'è già. Per un token scaduto si chiede un token **interattivo per quell'account**
(`OneDriveAuth.accedi`); solo senza account si fa un login vero.

### Login e registrazione

MSAL Android, account singolo, solo account Microsoft personali (`consumers`), permesso delegato
`Files.ReadWrite`. Il **client ID** sta in `res/raw/auth_config.json` e non è un segreto (app
pubblica, niente client secret). ⚠️ **Il redirect è legato alla firma dell'APK**: l'hash
`QvZmezu95LbuA64ERd3d7wykVvY=` (certificato `CN=LucaMoney` della CI) deve coincidere in **tre**
posti — `AndroidManifest.xml` (`BrowserTabActivity`), `auth_config.json` (URL-encoded) e la
registrazione sul portale Entra. Cambiando keystore il login smette di funzionare finché non si
aggiornano tutti e tre; le build di debug, firmate diversamente, non fanno login per costruzione.

### I file

- `OneDriveAuth.kt` — MSAL: login, token silenzioso (`LoginRichiesto` se serve l'utente), «Ricollega»
- `Graph.kt` — HTTP nudo verso Graph: navigazione cartelle, metadati e download del DB, lettura e scrittura condizionata della coda
- `DbOneDrive.kt` — la scelta di cartella e DB, e il download quando cambia
- `CodaOneDrive.kt` — il giro di invio della coda, sotto un lock di processo
- `PendingQueue.kt` — tutto locale: `outbox.jsonl`, `inviate.jsonl`, `coda-cache.jsonl`, saldo e «Da importare»
- `InvioCodaWorker.kt` — un giro alla volta, con rete; login da rifare → notifica, l'outbox resta
- `DbHelper.kt` — la copia locale in sola lettura: conti, categorie, `imported_pending`
- `MainActivity.kt` — conti preferiti, controllo a ogni avvio, stato nel sottotitolo
- `AddTransactionActivity.kt` — inserimento: importo grande col tastierino dell'app (niente tastiera di sistema, che compare solo per la nota in un dialog), categorie preferite come chip a un tocco, «Altre…» apre il BottomSheet con l'elenco completo
- `SettingsActivity.kt` — Impostazioni: sync periodico, OneDrive (account e navigatore delle cartelle)
- `SyncWorker.kt` — DB + coda + widget: periodico (1-24h, da Impostazioni) e una tantum dal widget
- `AccountsWidget.kt` — widget home screen statico (7 righe). Il pulsante di aggiornamento accoda un `SyncWorker` invece di scaricare nel ricevitore: un download può durare più dei secondi concessi a un broadcast
- `onStop()` chiude la connessione al DB locale e accoda un giro di invio
- Tutti gli elementi widget devono essere `<ImageView>` o `<TextView>`, mai `<View>` base (non è nell'allowlist RemoteViews)
