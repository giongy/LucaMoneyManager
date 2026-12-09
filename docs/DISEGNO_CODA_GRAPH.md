# DISEGNO — la coda del telefono scritta via Microsoft Graph

> Fonte unica finché il lavoro è aperto. A lavoro chiuso le invarianti migrano in `CLAUDE.md`,
> il flusso in `docs/ARCHITECTURE.md`, e questo file **si elimina**.

## Perché

Dal 2026-12-09 il telefono non riesce più a scrivere `pending.jsonl`. La diagnostica messa
nell'errore (commit `ac73e2a`) ha detto tutto:

```
Documento: dichiarato NON scrivibile · permessi lettura scrittura · provider com.microsoft.skydrive.documents
"w"  (sola lettura, /data/data/com.microsoft.skydrive/files/streamcache/…/pending.jsonl): EBADF
"rw" (sola lettura, …stesso file…): EBADF
"wt" (sola lettura, …stesso file…): EBADF
```

L'app ha il permesso, ma è **OneDrive** a dichiarare il file non scrivibile: a qualunque modalità
risponde con la sua copia in cache aperta in sola lettura. Nessuna modalità SAF lo aggira, e
nessun controllo dal lato utente cambia niente (spazio libero, file disponibile offline, file
ricreato e riselezionato, telefono riavviato).

Non è un guasto da aspettare che passi: Microsoft **non ha mai documentato** che l'app OneDrive
lasci scrivere le app di terzi, e indica come strada supportata Microsoft Graph. La coda si
reggeva su un comportamento non promesso, che OneDrive ha cambiato. Graph chiude anche il
problema di luglio: le scritture via SAF finivano nella cache e **non partivano mai** in
background senza uno swipe nell'app OneDrive.

## Cosa non cambia

- **Il desktop, per niente.** Legge `pending.jsonl` dalla cartella OneDrive accanto al DB,
  importa, marca `applied`, pota a 30 giorni. Il file lo porta giù il client OneDrive del PC,
  come oggi. Il formato delle righe resta identico.
- ~~La lettura del DB sul telefono resta via SAF~~ — **cambiato** dopo le prime prove: anche il
  DB si scarica via Graph, vedi «Un posto solo» qui sotto.
- **Le regole della coda**: `id` UUID come chiave d'idempotenza, annullamento come marcatura
  `applied:true` + `cancelled:true` (il desktop la capisce già), mai cancellare una riga dal
  telefono.

## Il flusso nuovo

```
Salva ──► outbox.jsonl (memoria privata dell'app: non può fallire per OneDrive)
              │
              ▼  WorkManager "invio-coda", vincolo: rete
          token silenzioso (MSAL)
          GET  pending.jsonl  → contenuto + eTag   (404 = file vuoto)
          aggiunge le righe dell'outbox il cui id non c'è già
          PUT  pending.jsonl  con If-Match: eTag    (If-None-Match: * se non esisteva)
              │ 412 → il file è cambiato nel frattempo: rilegge e riprova (max 3)
              ▼ 200/201
          toglie dall'outbox le righe inviate, le scrive in inviate.jsonl,
          aggiorna la copia locale coda-cache.jsonl
```

1. **Il salvataggio non tocca mai la rete.** La riga va in `outbox.jsonl` (`filesDir`, scrittura
   atomica con `AtomicFile`), e da lì la spedisce il worker. Senza rete il movimento resta
   salvato e parte quando torna: oggi un errore di OneDrive faceva perdere l'inserimento.
2. **`If-Match` sull'eTag è ciò che impedisce di cancellare le modifiche del desktop.** Il PUT
   sostituisce il file intero: senza la condizione, una riscrittura del desktop arrivata fra il
   GET e il PUT (righe marcate `applied`) verrebbe sovrascritta in silenzio.
3. **Aggiungere per id rende il reinvio innocuo.** Se il PUT riesce ma la risposta si perde, il
   giro dopo trova le righe già nel file e non le duplica.
4. **Annullare** accoda sempre un'operazione `{"op":"cancel","id":…}`, che il worker applica
   marcando la riga `applied` + `cancelled` come oggi. Se la voce è ancora nell'outbox la si
   toglie anche da lì, ma l'operazione serve lo stesso: il worker può averla già fotografata
   per inviarla, e senza l'operazione arriverebbe su OneDrive una riga che l'utente crede
   annullata. Un'operazione che non trova la sua riga si consuma senza effetti.
5. **Il giro toglie dall'outbox solo ciò che stava nella sua fotografia**, presa in un colpo
   solo sotto lock: quello che si salva mentre il giro è in rete resta per il giro dopo.
6. **Lo accoda chi salva** (`AddTransactionActivity`), non la schermata principale al ritorno:
   dal widget la schermata di inserimento si apre da sola, e nessuno raccoglierebbe il risultato.

### La rete sotto: riconciliazione

Ogni giro del worker confronta `inviate.jsonl` (ultimi 60 giorni) con il file su OneDrive e con
`imported_pending` della copia del DB. Una riga **inviata, assente dal file e assente da
`imported_pending`** si è persa per strada (una copia di conflitto del client OneDrive sul PC,
una riscrittura che l'ha scavalcata) e **si rimanda**. È sempre sicuro: il desktop non importa
due volte lo stesso `id`. Chiude per costruzione ogni caso di riga persa, invece di doverli
prevedere uno per uno.

## Il saldo sul telefono: delta per id, non per `applied`

Oggi il delta somma le righe `applied:false` della coda. Con Graph la coda è **più fresca** della
copia del DB (che si riscarica solo all'avvio, allo swipe o dal worker periodico): una riga può
risultare già `applied` mentre
la copia del DB non ha ancora la transazione, e il saldo la perderebbe per un po'.

**La regola nuova:** il delta somma le righe note al telefono (coda in cache + outbox), non
annullate, il cui `id` **non è** in `imported_pending` **della copia del DB che si sta
mostrando**. Quello che il DB contiene si esclude, quello che non contiene si aggiunge, qualunque
sia la freschezza dei due: saldo coerente per costruzione. Stesso criterio per l'elenco
«Da importare».

⚠️ **Se `imported_pending` non si legge** (DB non scelto, tabella assente, file in riscrittura) si
ricade sul flag `applied`, e le righe di `inviate.jsonl` **non** si contano, e la riconciliazione
**non** gira: senza il DB non si distingue una riga persa da una potata dopo l'import, e un
insieme vuoto le conterebbe tutte.

## Un posto solo: la cartella si sceglie a mano, e il DB arriva via Graph

La coda deve stare **accanto al DB**: è lì che il desktop la cerca (`pendingQueuePath`). La prima
versione sceglieva il DB col selettore di file di Android (SAF) e poi **cercava** la cartella su
OneDrive per nome, con un secondo pulsante in Impostazioni. Provata da zero dopo aver cancellato
i dati dell'app, era due passaggi per una scelta sola — il DB l'avevi già trovato — e la ricerca
per nome poteva confondere due DB omonimi. Ora:

- **Impostazioni → OneDrive è l'unico posto.** «Collega OneDrive», poi «Scegli il DB»: un
  navigatore delle cartelle di OneDrive dentro l'app (il selettore di Android non le mostra) che
  elenca solo cartelle e file `.db`. Si tocca il file del DB: quella cartella è la cartella del
  DB **e** della coda. Appena collegati il navigatore si apre da sé.
- Si salvano `driveId` + **id della cartella** + nome del DB, e i file si indirizzano come
  `/drives/{driveId}/items/{cartella}:/{nome}:`. Per cartella e non per id del file: se il file
  viene cancellato e ricreato (è successo il 2026-12-09), l'indirizzo resta valido.
- **Il DB si scarica via Graph** (`DbOneDrive`), e solo se è cambiato: si confronta il `cTag`,
  che cambia col contenuto. Il file nuovo si scarica a parte, si controlla (dimensione attesa, si
  apre come SQLite) e solo allora prende il posto della copia vecchia con un rename: un download a
  metà non lascia il telefono senza DB. Sparisce la lettura via SAF, e con lei il selettore di
  file, il `ContentObserver` e «Scegli DB» dal menu.
- Il telefono può **creare** `pending.jsonl` se manca (PUT con `If-None-Match: *`): il desktop
  non è più l'unico a poterlo far nascere.
- ⚠️ **Cambiando cartella, ciò che il telefono sapeva della coda di prima si dimentica**
  (`coda-cache.jsonl`, `inviate.jsonl`), e così scollegando l'account. Non è pulizia: la
  riconciliazione rimanderebbe nella cartella nuova le righe inviate a quella vecchia che il DB
  nuovo non ha importato — cioè tutte, e il desktop dell'altro DB le importerebbe. L'outbox invece
  resta: sono movimenti mai partiti, e partono verso la cartella scelta.

## Il controllo a ogni avvio

A ogni avvio, a ogni swipe e al ritorno da Impostazioni la schermata principale controlla, in
quest'ordine: rete (senza aspettare un timeout), token silenzioso, DB ancora nella cartella
(scaricandolo se è cambiato); poi allinea la coda. «Avvio» comprende anche l'app rimasta in
memoria e riportata in primo piano dopo almeno due minuti: per chi la usa è un avvio come un altro.

L'esito sta **sempre** nel sottotitolo, sotto il nome del DB:

| esito | sottotitolo | cosa propone |
|---|---|---|
| tutto a posto | `luca.db · OneDrive ✓` | niente |
| niente rete, o Graph che non risponde | `luca.db · offline · dati del 09/12 08:15` | niente: si continua a inserire, partirà dopo |
| login scaduto | `luca.db · ⚠ accesso a OneDrive scaduto` | dialog **Ricollega**, che rifà l'accesso da lì |
| DB sparito dalla cartella | `luca.db · ⚠ DB non trovato su OneDrive` | dialog con il rimando a Impostazioni |
| altro errore | `luca.db · ⚠ errore OneDrive` | il messaggio |

⚠️ **«Ricollega» non è un nuovo login.** In modalità account singolo MSAL rifiuta `signIn` se
c'è già un account: per un token scaduto si chiede un token **interattivo per quell'account**
(`OneDriveAuth.accedi`), e solo senza account si fa un login vero.

Senza niente da mostrare (primo avvio, DB mai scaricato) al centro c'è un pannello con cosa manca
e il pulsante per rimediare: «Apri Impostazioni», «Riprova», «Ricollega».

## Login

- Libreria **MSAL Android**, modalità account singolo, account Microsoft personali.
- Permesso Graph delegato **`Files.ReadWrite`**. Dà accesso a tutto il tuo OneDrive: va bene
  per un'app personale; `Files.ReadWrite.AppFolder` (solo una cartella dell'app) obbligherebbe a
  spostare la coda fuori dalla cartella del DB, e il desktop a cercarla altrove.
- Menu/Impostazioni: «Collega OneDrive» → login nel browser una volta, poi mostra account e
  cartella, con «Scollega».
- Il worker chiede il token **in silenzio**. Se serve rifare il login (password cambiata, mesi
  senza usare l'app), notifica di aprire l'app e l'outbox **resta com'è**: non si perde niente.
  Nell'app, il controllo all'avvio propone «Ricollega».
- Il **client ID** non è un segreto (app pubblica, niente client secret): può stare nel
  repository. Il redirect è legato alla firma dell'APK.

## Registrazione sul portale — la fai tu, ti guido

**Passo 0, fattibilità — da fare prima di scrivere codice.** Le fonti Microsoft non concordano:
un account personale da solo potrebbe **non** poter registrare app, e servire prima un
*tenant* Entra. La strada indicata è un account Azure gratuito, che chiede una carta per
verificare l'identità; Entra ID Free non ha costi, ma va confermato sul momento. Si prova:
[entra.microsoft.com](https://entra.microsoft.com) → *Registrazioni app*. Se la pagina si apre,
si procede; se chiede una directory, si decide lì.

Dati della registrazione:

| campo | valore |
|---|---|
| nome | LucaMoney Android |
| tipi di account | solo account Microsoft personali |
| piattaforma | Android |
| package | `com.example.luca_wallet` |
| hash della firma | `QvZmezu95LbuA64ERd3d7wykVvY=` |
| permesso API | Microsoft Graph → delegato → `Files.ReadWrite` |

L'hash viene dall'APK pubblicato (certificato `CN=LucaMoney, O=Personal, C=IT`, SHA-1
`42:F6:66:7B:3B:BD:E4:B6:EE:03:AE:04:45:DD:DD:EF:0C:A4:56:F6`), quindi vale per le build di
CI firmate. Le build di debug delle pull request hanno un'altra firma: il login lì non funziona,
ed è voluto.

## Cosa sparisce

`queue_uri` e la selezione del file coda, `writeAll` / `kickUpload` / `forceUploadNow` con la
diagnostica di oggi, `UploadKickWorker`, il pulsante «Forza upload» (diventa «Invia ora», che
lancia subito il worker). Con «Un posto solo»: il selettore SAF del DB (`db_content_uri`,
`copyUriToLocal`), il `ContentObserver`, «Scegli DB» dal menu, la ricerca della cartella per nome
(«Trova cartella») e il pulsante di prova della fase 1.

**Migrazione, una volta sola:** le righe della vecchia coda leggibili via SAF ma **assenti** dal
file su OneDrive (scritte nella cache in passato e mai caricate) passano nell'outbox. È il caso
che il «non carica mai in background» di luglio può aver lasciato indietro.

## Permessi Android

`INTERNET`, che oggi **manca** (l'app non è mai andata in rete da sé). L'activity di redirect di
MSAL (`BrowserTabActivity`) con lo schema `msauth`. `ACCESS_NETWORK_STATE`, per dire «offline»
all'avvio senza aspettare il timeout di una richiesta.

## Rischi

1. **Registrazione bloccata** senza tenant: passo 0.
2. **Copia di conflitto sul PC.** Se il desktop riscrive la coda mentre il telefono ha appena
   caricato, il client OneDrive del PC tiene la versione del cloud e rinomina la sua
   (`pending-NOMEPC.jsonl`). Si perdono solo marcature `applied`, che il desktop rifà al giro
   dopo (`imported_pending`); se si perdesse una riga del telefono, la riconciliazione la
   rimanda. Da verificare nelle prove, non solo da dedurre.
3. **Nessuna compilazione in locale**: si verifica con la build di CI e le prove sul telefono.

## Fasi

| fase | cosa | stato |
|---|---|---|
| 0 | registrazione sul portale | ✅ client ID `5827a21d-…` |
| 1 | login, ricerca della cartella, **lettura** della coda via Graph — nessuna scrittura | ✅ `e5aee5c`, provata sul telefono: «0 righe» sul file vuoto |
| 2+3 | outbox, worker di invio, annulla, riconciliazione, delta per id, «Da importare», via la coda SAF e migrazione | ✅ `a73d0a5`, inserimento provato: sul PC in 10 s, importato una volta |
| 3b | un posto solo (cartella scelta a mano, DB via Graph), controllo a ogni avvio | in prova |
| 4 | documentazione, questo file eliminato | `CLAUDE.md`, `ARCHITECTURE.md`, `README` |

La fase 1 è stata **sola lettura** di proposito: ha provato registrazione, login e indirizzo
del file sui dati veri senza poter rovinare niente. Le fasi 2 e 3 sono andate insieme perché
toccano le stesse funzioni di `PendingQueue`, e la coda SAF se n'è andata con loro: tenerla
avrebbe voluto dire mantenere una scrittura che OneDrive comunque rifiuta.

Prove ancora da fare sul telefono: modalità aereo, inserimento, poi rete · annulla prima e dopo
l'invio · import sul desktop e saldo uguale prima e dopo · desktop aperto mentre il telefono invia.

Prove della 3b: dati dell'app cancellati → pannello «Apri Impostazioni» → Collega → navigatore →
tocco su `luca.db` → indietro: DB scaricato, `OneDrive ✓` · avvio in modalità aereo: `offline ·
dati del …` · modifica sul desktop, swipe: «DB aggiornato» · widget: pulsante di aggiornamento.
