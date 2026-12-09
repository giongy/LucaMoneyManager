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
- **La lettura del DB sul telefono** resta via SAF: funziona, e non è il problema.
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
copia del DB (che arriva via SAF, quando arriva): una riga può risultare già `applied` mentre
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

## Dove sta il file su OneDrive

La coda deve stare **accanto al DB**: è lì che il desktop la cerca (`pendingQueuePath`).

- Dopo il login: ricerca Graph del **nome del DB** (`DbHelper.currentFilename`, es. `luca.db`).
  Un risultato → quella cartella; più d'uno → si sceglie dall'elenco dei percorsi.
- Si salvano `driveId` + **id della cartella**, e il file si indirizza come
  `/drives/{driveId}/items/{cartella}:/pending.jsonl:`. Per cartella e non per id del file:
  se il file viene cancellato e ricreato (è successo oggi), l'indirizzo resta valido.
- Il telefono può **creare** il file se manca (PUT con `If-None-Match: *`): sparisce il passaggio
  «seleziona pending.jsonl», e il desktop non è più l'unico a poterlo far nascere.
- **Scegliendo un altro DB la cartella si dimentica**, e si ritrova da Impostazioni: la coda deve
  seguire il DB, o i movimenti finirebbero nella coda del DB di prima.

## Login

- Libreria **MSAL Android**, modalità account singolo, account Microsoft personali.
- Permesso Graph delegato **`Files.ReadWrite`**. Dà accesso a tutto il tuo OneDrive: va bene
  per un'app personale; `Files.ReadWrite.AppFolder` (solo una cartella dell'app) obbligherebbe a
  spostare la coda fuori dalla cartella del DB, e il desktop a cercarla altrove.
- Menu/Impostazioni: «Collega OneDrive» → login nel browser una volta, poi mostra account e
  cartella, con «Scollega».
- Il worker chiede il token **in silenzio**. Se serve rifare il login (password cambiata, mesi
  senza usare l'app), notifica «Ricollega OneDrive» e l'outbox **resta com'è**: non si perde niente.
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
lancia subito il worker).

**Migrazione, una volta sola:** le righe della vecchia coda leggibili via SAF ma **assenti** dal
file su OneDrive (scritte nella cache in passato e mai caricate) passano nell'outbox. È il caso
che il «non carica mai in background» di luglio può aver lasciato indietro.

## Permessi Android

`INTERNET`, che oggi **manca** (l'app non è mai andata in rete da sé). L'activity di redirect di
MSAL (`BrowserTabActivity`) con lo schema `msauth`.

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
| 2+3 | outbox, worker di invio, annulla, riconciliazione, delta per id, «Da importare», via la coda SAF e migrazione | in prova |
| 4 | documentazione, questo file eliminato | `CLAUDE.md`, `ARCHITECTURE.md`, `README` |

La fase 1 è stata **sola lettura** di proposito: ha provato registrazione, login e indirizzo
del file sui dati veri senza poter rovinare niente. Le fasi 2 e 3 sono andate insieme perché
toccano le stesse funzioni di `PendingQueue`, e la coda SAF se n'è andata con loro: tenerla
avrebbe voluto dire mantenere una scrittura che OneDrive comunque rifiuta.

Prove della fase 2+3 sul telefono: inserimento online · modalità aereo, inserimento, poi rete ·
annulla prima e dopo l'invio · import sul desktop e saldo uguale prima e dopo · desktop aperto
mentre il telefono invia.
