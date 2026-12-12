/* ═══════════════════════════════════════════════════════════════════════════
   LucaMoneyManager — utils.js
   Helper puri condivisi (estratti da app.js, stadio 2 del refactor)
═══════════════════════════════════════════════════════════════════════════ */

/* ─── Chart theme helpers ─────────────────────────────────────────────────── */
Chart.defaults.animation.duration = 700;
Chart.defaults.animation.easing   = 'linear';

// Colori di assi e griglie dei grafici, per tema.
// ⚠️ Warm Gray (default, fondo CHIARO) va nel suo ramo esplicito: prima cadeva nel
// return finale, tarato per un tema scuro, con due effetti — tick #8b949e a
// contrasto 2.62:1 sul fondo delle card (sotto il minimo AA di 4.5) e griglia
// bianca al 6%, di fatto invisibile sul chiaro. Glassy resta l'unico sul default.
const chartColors = () => {
  const t = document.documentElement.dataset.theme;
  if (t === 'carta') return { tick: '#6b5a42', grid: 'rgba(90,70,40,0.10)' };
  if (t === 'warm_gray_dark') return { tick: '#b1ada8', grid: 'rgba(237,235,231,0.08)' };
  if (t === 'glassy') return { tick: '#8b949e', grid: 'rgba(255,255,255,0.06)' };
  return { tick: '#665f58', grid: 'rgba(38,33,28,0.10)' };     // warm_gray
};

const zoomOpts = () => ({
  zoom: { wheel: { enabled: true }, pinch: { enabled: true }, mode: 'x' },
  pan:  { enabled: true, mode: 'x' }
});

/* ─── Leggibilità dei colori categoria ────────────────────────────────────── */
// I colori delle categorie sono scelti per distinguersi tra loro, non per essere
// leggibili come TESTO: sui temi chiari i verdi acqua e i gialli scendono anche a
// 1.2:1 sul fondo delle card. Questa funzione scurisce (o schiarisce, sui temi
// scuri) il colore quel tanto che basta a raggiungere `target`, MANTENENDO la
// tinta — così la categoria resta riconoscibile ma il testo si legge.
// Usarla solo per il testo: come sfondo/bordo il colore originale va benissimo.
// `veloAlpha`: opacità di un eventuale velo dello STESSO colore dietro al testo
// (i badge di Natura Spese usano `colore + '22'`). Chi non ha velo passa 0.
function readableColor(hex, target = 4.5, veloAlpha = 0) {
  const m = /^#?([a-f\d]{6})$/i.exec(String(hex || '').trim());
  if (!m) return 'var(--txt)';
  let [r, g, b] = [0, 2, 4].map(i => parseInt(m[1].substr(i, 2), 16));
  const lin = v => { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
  const lum = (r, g, b) => 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);

  // Chiaro o scuro? Si deduce da --txt, non dai --bg*: in Glassy i livelli di
  // sfondo sono rgba() traslucidi (es. --bg2: rgba(255,255,255,.045)) e leggerli
  // come esadecimale falliva, facendo scurire il testo su un tema SCURO.
  // --txt invece è sempre un esadecimale ed è, per definizione, il colore
  // leggibile sul fondo corrente: se è chiaro, il tema è scuro.
  const tv = getComputedStyle(document.documentElement).getPropertyValue('--txt').trim();
  const tm = /^#?([a-f\d]{6})$/i.exec(tv);
  const [tr, tg, tb] = tm ? [0, 2, 4].map(i => parseInt(tm[1].substr(i, 2), 16)) : [27, 36, 48];
  const temaScuro = lum(tr, tg, tb) > 0.5;

  // Fondo di riferimento. Questi badge hanno il proprio colore al 13% (suffisso
  // '22') sopra il livello card, quindi il contrasto va calcolato su QUELLA
  // composizione, non sul fondo nudo: altrimenti si sottostima e il testo esce
  // comunque poco leggibile. Sui temi scuri (in Glassy le card sono traslucide)
  // si parte da --bg, che è sempre opaco.
  const bgv = getComputedStyle(document.documentElement).getPropertyValue(temaScuro ? '--bg' : '--bg2').trim();
  const bm = /^#?([a-f\d]{6})$/i.exec(bgv);
  let [br, bgc, bb] = bm ? [0, 2, 4].map(i => parseInt(bm[1].substr(i, 2), 16))
                         : (temaScuro ? [22, 27, 37] : [233, 237, 243]);
  if (veloAlpha > 0) {
    br  = Math.round(r * veloAlpha + br  * (1 - veloAlpha));
    bgc = Math.round(g * veloAlpha + bgc * (1 - veloAlpha));
    bb  = Math.round(b * veloAlpha + bb  * (1 - veloAlpha));
  }
  const bl = lum(br, bgc, bb);
  const cr = (r, g, b) => {
    const a = lum(r, g, b);
    return (Math.max(a, bl) + 0.05) / (Math.min(a, bl) + 0.05);
  };
  // tema scuro → schiarisci il testo; tema chiaro → scuriscilo
  const verso = temaScuro ? 255 : 0;
  for (let i = 0; i < 24 && cr(r, g, b) < target; i++) {
    r = Math.round(r + (verso - r) * 0.1);
    g = Math.round(g + (verso - g) * 0.1);
    b = Math.round(b + (verso - b) * 0.1);
  }
  return `rgb(${r}, ${g}, ${b})`;
}

/* ─── Lazy-load script vendor (caricamento on-demand) ─────────────────────── */
// Carica uno script una sola volta, restituendo una Promise risolta quando è
// pronto. Usato per librerie pesanti non necessarie all'avvio (es. Quill, usato
// solo nell'editor delle Note) così da non parsarle a ogni avvio dell'app.
const _lazyScripts = {};
function loadVendorScript(src) {
  if (_lazyScripts[src]) return _lazyScripts[src];
  _lazyScripts[src] = new Promise((resolve, reject) => {
    const s = document.createElement('script');
    s.src = src;
    s.onload = () => resolve();
    s.onerror = () => { delete _lazyScripts[src]; reject(new Error('Caricamento fallito: ' + src)); };
    document.head.appendChild(s);
  });
  return _lazyScripts[src];
}

/* ─── Account visibility helpers ─────────────────────────────────────────── */
// Tre stati: aperto (is_closed=0) → chiuso (is_closed=1) → chiuso e nascosto (is_hidden=1).
// "Nascosto" è un sotto-stato di "chiuso": is_hidden=1 implica sempre is_closed=1 (invariante
// garantita da Database.updateAccount). Un conto nascosto sparisce da liste, selettori, totali
// e report; resta raggiungibile solo dal toggle "Mostra nascosti" nella pagina Conti.
const isAccountHidden  = a => !!a.is_hidden;
// Dipende da _accFavoritesOnly (let globale dichiarata in app.js).
const isAccountVisible = a =>
  isAccountHidden(a) ? false : (_accFavoritesOnly ? (a.is_favorite && !a.is_closed) : true);
const isAccountActive  = a => !a.is_closed && !a.is_hidden;

// Saldo di un conto con le obbligazioni valutate "a 100" (valore di rimborso a scadenza)
// invece che al prezzo di mercato: si sostituisce bond_market con bond_nominal, campi che
// getAccounts espone già separati proprio per questo. È la convenzione con cui l'app mostra
// il patrimonio ovunque (Saldo Totale in Dashboard, Patrimonio netto in Conti): usare qui
// a.balance grezzo fa divergere i due totali della stessa cifra.
// Sui conti non-investment bond_market e bond_nominal valgono 0 → la formula è neutra.
const accountBalance100 = a => (a.balance || 0) - (a.bond_market || 0) + (a.bond_nominal || 0);
// true se il conto ha davvero obbligazioni: discrimina quando serve mostrare anche il
// valore di mercato reale accanto al saldo a 100.
const accountHasBonds   = a => (a.bond_nominal || 0) > 0;

/* ─── Calculator helper ────────────────────────────────────────────────────── */
/** Valuta una semplice espressione +/- (es. "40+10.30", "100-49.70").
 *  Accetta sia virgola che punto come separatore decimale.
 *  Ritorna un Number se valido, null altrimenti.
 *  Di default rifiuta i risultati negativi (campi importo); passare
 *  `allowNegative = true` (calcolatrice) per accettarli. */
function evalAmount(raw, allowNegative = false) {
  if (!raw || !raw.toString().trim()) return null;
  const s = raw.toString().replace(/,/g, '.').replace(/\s/g, '');
  if (!/^[0-9+\-*/.][0-9+\-*/.]*$/.test(s)) return null;
  // Il test qui sopra valida solo l'ALFABETO dei caratteri, non la grammatica: "12.34.56"
  // lo supera. parseFloat non fallirebbe su un operando malformato — si ferma al primo
  // carattere non valido e ritorna il prefisso — quindi "12.34.56" diventerebbe 12.34 e
  // verrebbe salvato al posto dell'importo digitato, senza alcun segnale. Il tastierino
  // (calculator.js _append) non impedisce di inserire più punti, quindi il caso è
  // raggiungibile a mano. Da qui `num()`: accetta un solo separatore decimale e rifiuta
  // tutto il resto, così un operando malformato annulla l'intera espressione.
  // Forme accettate: "12", "12.5", ".5", "12." (punto finale di una digitazione a metà).
  const num = t => /^(?:\d+(?:\.\d*)?|\.\d+)$/.test(t) ? parseFloat(t) : NaN;
  // Split su + e - come nell'originale (lookahead, nessun lookbehind)
  const addTerms = s.split(/(?=[+\-])/).filter(t => t !== '');
  let result = 0;
  for (const term of addTerms) {
    // Estrai segno iniziale (+/-)
    let sign = 1, rest = term;
    if (rest[0] === '+') rest = rest.slice(1);
    else if (rest[0] === '-') { sign = -1; rest = rest.slice(1); }
    // Gestisci * e / all'interno del termine (split con delimitatori)
    const parts = rest.split(/([*\/])/);
    let val = num(parts[0]);
    if (isNaN(val)) return null;
    for (let i = 1; i < parts.length; i += 2) {
      const op = parts[i], n = num(parts[i + 1]);
      if (isNaN(n)) return null;
      if (op === '*') val *= n;
      else { if (n === 0) return null; val /= n; }
    }
    result += sign * val;
  }
  return (allowNegative || result >= 0) ? result : null;
}

/* ─── Utils ───────────────────────────────────────────────────────────────── */
// Restituisce solo le categorie foglia (quelle senza figli) da una lista di categorie.
function _leafCats(cats) {
  const pids = new Set(cats.filter(c => c.parent_id).map(c => c.parent_id));
  return cats.filter(c => !pids.has(c.id));
}

const fmt = {
  currency: v => new Intl.NumberFormat('it-IT',{style:'currency',currency:'EUR'}).format(v ?? 0),
  price:    v => new Intl.NumberFormat('it-IT',{style:'currency',currency:'EUR',minimumFractionDigits:2,maximumFractionDigits:4}).format(v ?? 0),
  date: s => s ? new Date(s + 'T00:00:00').toLocaleDateString('it-IT') : '',
  month: (m,y) => new Date(y,m-1,1).toLocaleDateString('it-IT',{month:'long',year:'numeric'}),
  pct: v => (v >= 0 ? '+' : '') + v.toFixed(2) + '%',
  // Currency con peso variabile: intero bold, decimali medium opachi, simbolo € light tenue.
  // Restituisce HTML (usare con innerHTML). Pensata per KPI dashboard / numeri grandi prominenti.
  currencyRich: v => {
    const formatted = new Intl.NumberFormat('it-IT',{style:'currency',currency:'EUR'}).format(v ?? 0);
    // Pattern italiano: "1.234,56 €" o "-1.234,56 €"
    const m = formatted.match(/^(-?)([\d.]+)(,\d{2})\s*(\D+)$/);
    if (!m) return formatted; // fallback safe
    const [, sign, intPart, decPart, symbol] = m;
    return `${sign}${intPart}<span style="font-weight:500;opacity:.75">${decPart}</span><span style="font-weight:400;opacity:.55;margin-left:2px">${symbol.trim()}</span>`;
  },
};

// Escape dei caratteri attivi in HTML, per interpolare testo dell'utente dentro un template
// letterale destinato a innerHTML. Serve perché la descrizione di una transazione può arrivare
// da pending.jsonl (scritto dall'app Android) e finisce in tabelle e notifiche senza passare da
// createTextNode. Copre anche apici e virgolette: alcuni punti la usano dentro un attributo
// (es. title="${esc(...)}"), dove & < > da soli non bastano a chiudere l'iniezione.
const esc = s => String(s ?? '')
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  .replace(/"/g, '&quot;').replace(/'/g, '&#39;');

// Simbolo «?» da mettere accanto all'etichetta di un campo: al passaggio del mouse, al focus da
// tastiera o al tocco mostra la guida in un fumetto (#helpPop, gestito in ui-shell.js). Testo
// semplice, niente HTML; gli a capo (\n) restano a capo.
const helpDot = text =>
  `<span class="help-dot" tabindex="0" role="button" aria-label="Guida" data-help="${esc(text)}">?</span>`;

/* ─── Date helpers ────────────────────────────────────────────────────────── */
// Formatta una Date come YYYY-MM-DD nel fuso locale (toISOString userebbe UTC e sfaserebbe di 1 giorno)
const _dateStr  = d => `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')}`;
const _todayStr = () => _dateStr(new Date());

// Mostra un toast effimero (success/error/info) in basso, auto-rimosso dopo 3.5s.
function toast(msg, type='success') {
  const c = document.getElementById('toastContainer');
  const t = document.createElement('div');
  const icon = type==='success'?'✅':type==='error'?'❌':type==='warning'?'⚠️':'ℹ️';
  t.className = `toast toast-${type}`;
  // Il messaggio è testo, mai HTML: dentro ci finiscono nomi scritti dall'utente e messaggi
  // d'errore, e con innerHTML un «<» in un nome verrebbe interpretato come un tag.
  const ic = document.createElement('span'), tx = document.createElement('span');
  ic.textContent = icon;
  tx.textContent = msg;
  t.append(ic, tx);
  c.appendChild(t);
  setTimeout(() => t.remove(), 3500);
}

// ── Chiave di una descrizione ───────────────────────────────────────────────
// «#» seguito da lettere, cifre, «_», «-» ed emoji, scritto nella descrizione: «#salami27
// Francesco», «#☑️chiuso», «#prestito_☑️_chiuso». L'emoji vale come una lettera, in qualsiasi
// punto; lo spazio chiude la chiave. Lega i movimenti di una stessa faccenda — un anticipo e i
// suoi rientri — ed è ciò su cui raggruppa il resoconto «Per chiave #». Regola unica: la usano
// il resoconto e i suggerimenti del modale transazione, e devono riconoscere la stessa cosa.
// Non vale se il «#» è attaccato a una lettera o cifra («n#12»). Per il raggruppamento conta
// solo la prima chiave: un movimento sta in un gruppo solo, con due verrebbe sommato due volte.
// Le altre sono marcatori — «#salami27 #chiuso» — da filtrare nel resoconto («!#chiuso»).
//
// I caratteri di una chiave. Un emoji spesso non è un carattere solo, e se un suo pezzo mancasse
// dall'elenco la chiave si spezzerebbe a metà dell'emoji: ☑️ è il simbolo più il selettore di
// variante (U+FE0F, un segno: \p{M}); 👍🏽 porta il modificatore di carnagione; 👨‍👩‍👧 è unito da
// ZWJ (U+200D); 🇮🇹 sono due indicatori regionali; 1️⃣ chiude col segno del tasto (U+20E3, \p{M});
// la bandiera dell'Inghilterra usa i caratteri «tag» (U+E0020–E007F).
// ⚠️ Niente \p{Emoji} né \p{Emoji_Component}: comprendono anche «#» e «*», e con «#» fra i
// caratteri ammessi «#a#b» diventerebbe una chiave sola.
// La usa anche il modale transazione per la chiave che si sta scrivendo (transactions.js): è
// per questo che sta in una costante a sé, invece di essere ricopiata. Sempre da qui passa la ✕
// che toglie una chiave da tutte le descrizioni (descSenzaChiave): il Java riceve le descrizioni
// già riscritte, e non riconosce chiavi per conto suo.
const DESC_KEY_CHARS = String.raw`[\p{L}\p{N}\p{M}_\-\p{Extended_Pictographic}\p{Emoji_Modifier}\p{Regional_Indicator}‍\u{E0020}-\u{E007F}]`;
const DESC_KEY_RE = new RegExp(String.raw`(?<![\p{L}\p{N}])#${DESC_KEY_CHARS}+`, 'u');

// La chiave di una descrizione, minuscola e col «#» («#salami27»), o null se non ne ha.
function descKey(desc) {
  const m = DESC_KEY_RE.exec(desc || '');
  return m ? m[0].toLowerCase() : null;
}

// Tutte le chiavi di una descrizione, minuscole, senza doppioni, nell'ordine in cui compaiono.
function descKeys(desc) {
  return [...new Set([...(desc || '').matchAll(new RegExp(DESC_KEY_RE.source, 'gu'))]
    .map(m => m[0].toLowerCase()))];
}

// La descrizione senza la chiave `key` (minuscola, col «#»), tutto il resto com'era: è ciò che
// scrive la ✕ dei suggerimenti nel modale transazione. Toglie la chiave esatta e non le sue
// cugine — «#pizza» lascia stare «#pizza-u13» —, in qualsiasi maiuscola, con gli spazi che la
// separavano dal resto. Se la chiave apriva la descrizione se ne va anche il separatore che la
// seguiva: «#dentista: otturazioni» → «otturazioni», non «: otturazioni».
function descSenzaChiave(desc, key) {
  const SEGNO = '\u0000';
  const t = (desc || '').replace(new RegExp(DESC_KEY_RE.source, 'gu'),
    m => m.toLowerCase() === key ? SEGNO : m);
  if (!t.includes(SEGNO)) return desc;
  const inTesta = /^\s*\u0000/.test(t);
  let out = t.replace(/(?:[ \t]*\u0000)+[ \t]*/g, ' ').trim();
  if (inTesta) out = out.replace(/^[:;,.|\-–—]+\s*/u, '');
  return out;
}

// ── Salute Finanziaria — calcolo score 0-100 ────────────────────────────────
// Single source of truth della tab "Salute Finanziaria" di Analytics.
// Input: balRows = [{ym, income, expense}, ...] (N mesi), accounts = lista conti.
// Output: oggetto con score + tutti gli intermedi (necessari per UI dettaglio analytics).
//
// ⚠️ Regola di onestà del punteggio: una componente che il periodo NON permette di calcolare
// non vale 0 — 0 significa "pessimo", non "non lo so" — e non riceve nemmeno un valore di
// comodo. Viene esclusa dal punteggio, che resta su base 100 rinormalizzando sui soli punti
// realmente in gioco (`applicable` dice quali). Se i mesi sono troppo pochi o il periodo è
// vuoto, `score` è null: meglio nessun numero che un numero inventato.
// Senza queste soglie un singolo mese dava 81/100 "Ottima" (trend 7/16 e riserva 14/14
// regalati) e un periodo senza movimenti dava 21/100 con "riserva 99+ mesi".
const HEALTH_MIN_MONTHS       = 3;   // sotto: nessun punteggio (una finestra da 3 mesi non esiste)
const HEALTH_MIN_MONTHS_TREND = 6;   // il trend confronta due metà: servono ≥3 mesi per parte
const HEALTH_MIN_MONTHS_VOL   = 4;   // una semi-deviazione su 3 punti è rumore, non variabilità
const HEALTH_MIN_MONTHS_REC   = 4;   // sotto: "mese peggiore" e "mese buono tipico" sono lo stesso dato

// ── Scala del tasso di risparmio: nodi [tasso %, punti] ────────────────────
// Era una catena di ternari a gradini: dentro una fascia il punteggio non si muoveva, poi
// al bordo saltava di 7-8 pt. Un 9,9% valeva come un 7,0% (26 pt entrambi), e €200 di spese
// in meno potevano spostare il punteggio finale di 7 punti su 100. Ora fra due nodi si
// interpola linearmente: i valori sui nodi sono gli stessi di prima, cambia solo cosa
// succede in mezzo — niente pianerottoli, niente scalini da rincorrere.
//
// Le pendenze restano decrescenti (3,67 → 3,50 → 3,50 → 2,67 → 2,60 pt per punto
// percentuale): salire dal 3% al 5% vale più che salire dal 10% al 15%.
// ⚠️ Il massimo è a 15%, non a 20%: con il tetto a 20% il tratto 10→15% valeva 1,4 pt/pp,
// il più piatto della scala e proprio nella fascia realistica — il punteggio smetteva di
// rispondere dove serviva di più. Modificando i nodi tenere le pendenze monotone.
const SAVINGS_ANCHORS = [
  [-15, -23], [-10, -15], [-5, -8], [0, 0], [3, 11], [5, 18], [7, 25], [10, 33], [15, 46],
];

// Interpola linearmente x sulla spezzata pts (nodi [x, y] ordinati per x crescente).
// Fuori dagli estremi appiattisce sul nodo: interpolare vuol dire stare *fra* valori noti,
// estrapolare la retta darebbe 92 pt a un 30% di risparmio e -60 a un -30%.
function lerpScale(x, pts) {
  if (x <= pts[0][0])                 return pts[0][1];
  if (x >= pts[pts.length - 1][0])    return pts[pts.length - 1][1];
  for (let i = 1; i < pts.length; i++) {
    const [x0, y0] = pts[i - 1], [x1, y1] = pts[i];
    if (x <= x1) return y0 + (x - x0) / (x1 - x0) * (y1 - y0);
  }
  return pts[pts.length - 1][1];   // irraggiungibile: i due clamp coprono tutto
}

// Mediana di un array di numeri (0 se vuoto). A livello di modulo perché serve in due punti
// della scoring function, e il `const` locale non è hoistato: definirla dentro, più in basso,
// la renderebbe inaccessibile alle componenti che vengono prima (TDZ).
const _medianOf = arr => {
  if (!arr.length) return 0;
  const s = [...arr].sort((a, b) => a - b), m = s.length >> 1;
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
};

function computeHealthScore(balRows, accounts) {
  const incomes  = balRows.map(r => r.income  || 0);
  const expenses = balRows.map(r => r.expense || 0);
  const savings  = incomes.map((v, i) => v - expenses[i]);
  const n        = balRows.length;

  const totalIncome    = incomes.reduce((a, b) => a + b, 0);
  const totalExpense   = expenses.reduce((a, b) => a + b, 0);
  const totalSavings   = totalIncome - totalExpense;
  const avgSavingsRate = totalIncome > 0 ? (totalSavings / totalIncome) * 100 : 0;
  const hasData        = totalIncome !== 0 || totalExpense !== 0;

  // 1. Tasso risparmio (-23–46 pt) — spezzata continua su SAVINGS_ANCHORS
  const scoreSavings = hasData ? Math.round(lerpScale(avgSavingsRate, SAVINGS_ANCHORS)) : 0;
  // Pendenza del tratto in cui cadiamo: quanto vale, qui, un punto percentuale in più.
  // Serve alla UI per dire "muoverti da dove sei vale tot" al posto della vecchia lista di
  // soglie — che dopo l'interpolazione descriverebbe scalini non più esistenti.
  const savingsSlope = (() => {
    if (avgSavingsRate <= SAVINGS_ANCHORS[0][0]) return 0;   // sotto il primo nodo la scala è piatta
    for (let i = 1; i < SAVINGS_ANCHORS.length; i++) {
      const [x0, y0] = SAVINGS_ANCHORS[i - 1], [x1, y1] = SAVINGS_ANCHORS[i];
      if (avgSavingsRate < x1) return (y1 - y0) / (x1 - x0);
    }
    return 0;   // oltre l'ultimo nodo la scala è piatta: nessun punto in più da guadagnare
  })();

  // 2. Stabilità del risparmio (0–14 pt) — finestre rolling di 3 mesi (robusta alle spese lumpy)
  // Una grossa uscita pianificata in un mese (tasse, assicurazione, IMU) non conta come
  // "fallimento" se i mesi adiacenti la assorbono: valutiamo la somma mobile su 3 mesi.
  const posMonths = savings.filter(s => s > 0).length;   // per-month: usata per i chip e per i floor del trend
  const posPct    = n > 0 ? posMonths / n : 0;
  let roll3Pos = 0, roll3Total = 0;
  for (let i = 0; i + 3 <= n; i++) { roll3Total++; if (savings[i] + savings[i + 1] + savings[i + 2] > 0) roll3Pos++; }
  const roll3Pct  = roll3Total > 0 ? roll3Pos / roll3Total : posPct;   // fallback per-month se n < 3
  const scorePos  = roll3Pct === 1 ? 14 : roll3Pct >= 0.9 ? 13 : roll3Pct >= 0.75 ? 11 : roll3Pct >= 0.6 ? 8 : roll3Pct >= 0.4 ? 5 : roll3Pct >= 0.2 ? 2 : 0;

  // IQM uscite (media interquartile, robusta agli outlier)
  const expSorted = [...expenses].sort((a, b) => a - b);
  const expQ1 = Math.floor(n * 0.25), expQ3 = Math.ceil(n * 0.75);
  const expDiv = expQ3 - expQ1;
  const expMedian = expDiv > 0 ? expSorted.slice(expQ1, expQ3).reduce((a, b) => a + b, 0) / expDiv : 0;

  // 3. Riserva di emergenza (0–8 pt) — SOLA CASSA, piena a 4 mesi
  // Prima contava anche gli investimenti scontati al 75% e il pieno stava a 6 mesi. Con un
  // patrimonio investito di una certa dimensione quel conto dava 20+ mesi: 14 punti su 100
  // presi sempre, che non misuravano più niente e comprimevano gli altri 86. E lo sconto del
  // 75% era doppiamente sbagliato su obbligazioni tenute a scadenza — le gonfiava come
  // liquidità d'emergenza quando venderle in anticipo significa incassare il prezzo di
  // mercato, non il nominale.
  // Ora la domanda è una sola e viva: quanto reggo se le entrate si fermano SENZA toccare
  // gli investimenti. Il pieno è a 4 mesi (non 6) proprio perché il patrimonio investito
  // giustifica un cuscinetto di cassa più sottile; l'investito resta a video come contesto,
  // al suo valore pieno, ma non dà punti.
  // Le carte di credito restano separate: il saldo va sottratto (è un debito da pagare),
  // ma chiamarlo "liquidità" sarebbe falso — l'UI lo mostra su una riga sua.
  const RUNWAY_ANCHORS = [[0, 0], [1, 3], [2, 5], [3, 7], [4, 8]];
  const sumBal         = accs => accs.reduce((s, a) => s + (a.balance || 0), 0);
  const liquidAccs     = accounts.filter(a => a.type !== 'investment' && a.type !== 'credit' && !a.is_closed);
  const cardAccs       = accounts.filter(a => a.type === 'credit' && !a.is_closed);
  const investAccs     = accounts.filter(a => a.type === 'investment' && !a.is_closed);
  const liquidBalance  = sumBal(liquidAccs);
  const cardBalance    = sumBal(cardAccs);              // normalmente negativo: è un debito
  const investBalance  = sumBal(investAccs);
  const cashBalance    = liquidBalance + cardBalance;   // "conti non-investimento", al netto delle carte
  const reserveBalance = cashBalance;                   // = ciò che dà punti: gli investimenti sono contesto
  // Senza una spesa tipica il runway non esiste: null, non 99 (che valeva il pieno su un periodo vuoto)
  const runwayMonths   = expMedian > 0 ? cashBalance / expMedian : null;
  // Interpolata come la scala del risparmio: un gradino secco a 4,0 mesi rifarebbe lo stesso
  // errore di prima (€100 di cassa che spostano 1 punto pieno).
  // Il massimo si assegna solo a 4 mesi veri: senza il cap, 3,7 mesi arrotondavano a 8/8
  // mentre la card promette "pieno a 4 mesi". Non è un gradino — fra 7 e 8 c'è un punto solo.
  const scoreRunway    = runwayMonths === null ? 0
    : runwayMonths >= 4 ? 8 : Math.min(7, Math.round(lerpScale(runwayMonths, RUNWAY_ANCHORS)));
  // Mesi coperti contando anche gli investimenti: NON dà punti, serve solo a dire a video
  // "oltre alla cassa hai anche questo" senza spacciarlo per riserva d'emergenza.
  const investMonths   = expMedian > 0 ? (cashBalance + investBalance) / expMedian : null;

  // 6. Recupero del mese peggiore (0–6 pt) — la coda, che nessun'altra componente guarda.
  // Tasso/trend/stabilità sono tre statistiche della STESSA serie (media, deriva, segno) e
  // descrivono tutte il centro della distribuzione. La fragilità però sta nella coda: quanto
  // costa un incidente. Qui: il buco del mese peggiore diviso quanto si mette da parte in un
  // mese buono = mesi di risparmio per tornare al punto di partenza.
  // Non giudica la spesa (un mese a -6.000 € per le tasse è legittimo): dice che dopo quel
  // mese non ti puoi permettere il secondo.
  const worstMonth  = n > 0 ? Math.min(...savings) : 0;
  const posSavings  = savings.filter(s => s > 0);
  const medPosSaving = _medianOf(posSavings);
  const recoveryMonths = worstMonth >= 0 ? 0                       // nessun mese in rosso: niente da recuperare
    : medPosSaving > 0 ? -worstMonth / medPosSaving
    : Infinity;                                                    // nessun mese buono: non si recupera mai
  const RECOVERY_ANCHORS = [[0, 6], [2, 6], [4, 4], [8, 2], [12, 0]];
  const scoreRecovery = recoveryMonths === Infinity ? 0 : Math.round(lerpScale(recoveryMonths, RECOVERY_ANCHORS));

  // 4. Trend del risparmio (0–16 pt) — confronto robusto mediana 2ª metà vs 1ª metà del periodo.
  // Più stabile della regressione OLS su pochi mesi: un singolo mese-outlier non sposta il risultato.
  const incSorted = [...incomes].sort((a, b) => a - b);
  const incQ1 = Math.floor(n * 0.25), incQ3 = Math.ceil(n * 0.75);
  const incMedian = incQ3 > incQ1 ? incSorted.slice(incQ1, incQ3).reduce((a, b) => a + b, 0) / (incQ3 - incQ1) : 0;
  const trendHalf    = Math.floor(n / 2);
  const savMedFirst  = _medianOf(savings.slice(0, trendHalf));
  const savMedSecond = _medianOf(savings.slice(n - trendHalf));
  const trendMonths  = (n - trendHalf) || 1;   // ~distanza tra i centri delle due metà
  const savSlope     = trendHalf > 0 ? (savMedSecond - savMedFirst) / trendMonths : 0;   // €/mese (robusto)
  const savSlopePct  = incMedian > 0 ? savSlope / incMedian * 100 : 0;
  // Stesso confronto sulle MEDIE invece che sulle mediane: la mediana di 3 mesi ignora i due
  // estremi, quindi può dichiarare una crescita che sui totali non c'è. L'UI mostra entrambi
  // i numeri — il punteggio resta sulla mediana (robusta), ma chi legge vede lo scarto.
  const _mean        = arr => arr.length ? arr.reduce((a, b) => a + b, 0) / arr.length : 0;
  const savAvgFirst  = _mean(savings.slice(0, trendHalf));
  const savAvgSecond = _mean(savings.slice(n - trendHalf));
  const savSlopeAvg  = trendHalf > 0 ? (savAvgSecond - savAvgFirst) / trendMonths : 0;
  const savSlopeAvgPct = incMedian > 0 ? savSlopeAvg / incMedian * 100 : 0;
  const scoreIncTrendRaw = savSlopePct > 3 ? 16 : savSlopePct > 1 ? 13 : savSlopePct >= 0 ? 7 : savSlopePct > -1 ? 6 : savSlopePct > -3 ? 2 : 0;
  const scoreIncTrend = (posPct === 1 && avgSavingsRate >= 10) ? Math.max(scoreIncTrendRaw, 7)
    : (posPct >= 0.75 && avgSavingsRate >= 5) ? Math.max(scoreIncTrendRaw, 5) : scoreIncTrendRaw;

  // 5. Stabilità entrate (0–10 pt) — semi-deviazione downside
  const incSemiVar = n > 1 ? incomes.reduce((a, v) => a + (v < incMedian ? (v - incMedian) ** 2 : 0), 0) / n : 0;
  const incStddev  = Math.sqrt(incSemiVar);
  const incCV      = incMedian > 0 ? incStddev / incMedian * 100 : 100;
  const scoreVol   = n < 2 ? 0 : incCV < 3 ? 10 : incCV < 6 ? 9 : incCV < 12 ? 7 : incCV < 20 ? 4 : incCV < 30 ? 1 : 0;

  // ── Applicabilità: cosa il periodo permette davvero di misurare ───────────
  // Il punteggio si rinormalizza sui soli punti in gioco: se una componente è esclusa, i suoi
  // punti spariscono dal denominatore invece di pesare come uno 0. Con tutte le componenti
  // attive (il caso normale, ≥6 mesi con dati) maxApplicable = 100 e il punteggio è identico
  // alla somma secca di prima — nessuna sorpresa sui periodi lunghi.
  const applicable = {
    savings:  hasData,
    pos:      roll3Total > 0,
    runway:   runwayMonths !== null,
    trend:    n >= HEALTH_MIN_MONTHS_TREND,
    vol:      n >= HEALTH_MIN_MONTHS_VOL && incMedian > 0,
    // Il "mese peggiore" di 3 mesi è solo il minimo di tre numeri, e la mediana dei mesi
    // buoni si appoggerebbe a uno o due valori: sotto i 4 mesi è rumore, non una coda.
    recovery: hasData && n >= HEALTH_MIN_MONTHS_REC,
  };
  const parts = [
    ['savings',  scoreSavings,  46],
    ['pos',      scorePos,      14],
    ['runway',   scoreRunway,    8],
    ['recovery', scoreRecovery,  6],
    ['trend',    scoreIncTrend, 16],
    ['vol',      scoreVol,      10],
  ];   // 46+14+8+6+16+10 = 100
  const maxApplicable = parts.reduce((s, [k, , max]) => s + (applicable[k] ? max : 0), 0);
  const gotApplicable = parts.reduce((s, [k, got])  => s + (applicable[k] ? got : 0), 0);

  // noScoreReason: 'nodata' (nessun movimento) | 'short' (troppo pochi mesi) | null (calcolabile)
  const noScoreReason = !hasData ? 'nodata' : n < HEALTH_MIN_MONTHS ? 'short' : maxApplicable === 0 ? 'nodata' : null;
  const score   = noScoreReason ? null : Math.min(100, Math.round(gotApplicable / maxApplicable * 100));
  // partial = punteggio su base ridotta: l'UI deve dichiararlo, non spacciarlo per pieno
  const partial = !noScoreReason && maxApplicable < 100;

  // Variabili di tema anche per le fasce intermedie: i gialli/arancio fissi erano
  // tarati sui fondi scuri e sul chiaro scendevano a 1.4:1 (il punteggio è a 52px,
  // ma la soglia per il testo grande resta 3:1 e non era raggiunta).
  const scoreColor = score === null ? 'var(--txt3)'
    : score >= 75 ? 'var(--income)' : score >= 50 ? 'var(--warn)' : score >= 30 ? 'var(--orange)' : 'var(--expense)';
  const scoreLabel = score === null ? 'Non calcolabile'
    : score >= 75 ? 'Ottima' : score >= 60 ? 'Buona' : score >= 45 ? 'Discreta' : score >= 30 ? 'Sufficiente' : score >= 0 ? 'Attenzione' : 'Critica';

  return {
    // arrays
    incomes, expenses, savings, n,
    // totali
    totalIncome, totalExpense, totalSavings, avgSavingsRate, hasData,
    // scala del tasso di risparmio: nodi e pendenza locale, per disegnarla nella card
    savingsAnchors: SAVINGS_ANCHORS, savingsSlope,
    // componenti
    scoreSavings, scorePos, scoreRunway, scoreRecovery, scoreIncTrend, scoreVol,
    // recupero del mese peggiore
    worstMonth, medPosSaving, recoveryMonths, minMonthsRec: HEALTH_MIN_MONTHS_REC,
    // aggregato (score può essere null: vedi noScoreReason)
    score, scoreColor, scoreLabel, applicable, maxApplicable, gotApplicable, noScoreReason, partial,
    minMonths: HEALTH_MIN_MONTHS, minMonthsTrend: HEALTH_MIN_MONTHS_TREND, minMonthsVol: HEALTH_MIN_MONTHS_VOL,
    // dettaglio
    posMonths, posPct, roll3Pos, roll3Total, roll3Pct,
    expMedian, cashBalance, liquidBalance, cardBalance, investBalance, reserveBalance,
    liquidAccs, cardAccs, investAccs, runwayMonths, investMonths,
    incMedian, savSlope, savSlopePct, savMedFirst, savMedSecond, trendHalf,
    savAvgFirst, savAvgSecond, savSlopeAvg, savSlopeAvgPct,
    incStddev, incCV,
  };
}

// Sparkline cumulativa con confronto anno precedente.
// Linea solida (anno corrente) + linea tratteggiata grigia (anno precedente, stessi mesi).
// Il colore della solida è semanticamente corretto (verde = sopra/meglio dell'anno scorso, rosso = sotto).
// showXTicks opzionale: se true, disegna tick verticali sull'asse X per ogni punto dati.
function cumulativeCompareSvg(currCum, prevCum, color, w = 150, h = 48, showXTicks = false) {
  if (!currCum || !currCum.length) return '';
  const allValues = [...currCum, ...(prevCum || [])].filter(v => v != null);
  if (!allValues.length) return '';
  const min = Math.min(...allValues, 0);
  const max = Math.max(...allValues, 0);
  const range = max - min || 1;
  const pad = 2;
  const tickH = showXTicks ? 4 : 0;
  const chartH = h - tickH;
  const len = Math.max(currCum.length, (prevCum || []).length);
  const stepX = w / (len - 1 || 1);
  const toPoints = vals => vals.map((v, i) => {
    const y = (chartH - pad - ((v - min) / range) * (chartH - 2 * pad)).toFixed(1);
    return `${(i * stepX).toFixed(1)},${y}`;
  }).join(' ');
  const currPts = toPoints(currCum);
  const prevPts = prevCum && prevCum.length ? toPoints(prevCum) : '';
  // Baseline zero se la scala attraversa 0
  let zeroLine = '';
  if (min < 0 && max > 0) {
    const zy = (chartH - pad - ((0 - min) / range) * (chartH - 2 * pad)).toFixed(1);
    zeroLine = `<line x1="0" y1="${zy}" x2="${w}" y2="${zy}" stroke="rgba(255,255,255,.18)" stroke-width="0.6" stroke-dasharray="2,2"/>`;
  }
  // Tick verticali sull'asse X (uno per punto cumulativo)
  let xTicksHtml = '';
  if (showXTicks) {
    const yTop = chartH;
    const yBot = h - 1;
    xTicksHtml = currCum.map((_, i) => {
      const x = (i * stepX).toFixed(1);
      return `<line x1="${x}" y1="${yTop}" x2="${x}" y2="${yBot}" stroke="currentColor" stroke-width="0.8" opacity="0.5"/>`;
    }).join('');
  }
  return `<svg width="${w}" height="${h}" viewBox="0 0 ${w} ${h}" style="display:block;flex-shrink:0;color:var(--txt2)">
    ${zeroLine}
    ${prevPts ? `<polyline points="${prevPts}" fill="none" stroke="var(--txt3)" stroke-width="1.2" stroke-dasharray="3,2" opacity="0.55" stroke-linecap="round"/>` : ''}
    <polyline points="${currPts}" fill="none" stroke="${color}" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>
    ${xTicksHtml}
  </svg>`;
}

// Badge percentuale con freccia trend. goodIfPositive: true se aumento è positivo (es. entrate).
function trendBadge(pct, goodIfPositive = true) {
  if (pct === null || pct === undefined || !isFinite(pct)) return '';
  const abs = Math.abs(pct);
  const neutral = abs < 0.5;
  const good = goodIfPositive ? pct >= 0 : pct <= 0;
  const color = neutral ? 'var(--txt3)' : (good ? 'var(--income)' : 'var(--expense)');
  const arrow = neutral ? '→' : (pct > 0 ? '↑' : '↓');
  const sign = pct >= 0 ? '+' : '';
  return `<span style="font-size:11px;color:${color};font-weight:600">${arrow} ${sign}${pct.toFixed(1)}%</span>`;
}

// Toast con bottone azione (per soft-undo). Restituisce { dismiss } per chiusura manuale.
function toastWithAction(msg, actionLabel, actionCb, duration = 5000) {
  const c = document.getElementById('toastContainer');
  const t = document.createElement('div');
  t.className = 'toast toast-info';
  t.innerHTML = `<span>↩️</span><span>${msg}</span>`;
  const btn = document.createElement('button');
  btn.textContent = actionLabel;
  btn.className = 'toast-action-btn';
  btn.style.cssText = 'margin-left:auto;background:transparent;border:1px solid var(--txt2);color:var(--txt);cursor:pointer;padding:3px 12px;border-radius:4px;font-size:12px;font-weight:600';
  let done = false;
  btn.onclick = () => {
    if (done) return;
    done = true;
    try { actionCb(); } catch(e) { console.error(e); }
    t.remove();
  };
  t.appendChild(btn);
  c.appendChild(t);
  setTimeout(() => { if (!done) t.remove(); }, duration);
  return { dismiss: () => { done = true; t.remove(); } };
}

/* ─── Simboli: icone delle categorie e pulsante 😊 dei campi di testo ───── */
// ⚠️ Fonte unica: la stessa lista serve l'icona delle categorie (_iconPickerBuild) e il
// pulsante 😊 dei campi di testo liberi (data-simboli, più sotto). Un simbolo aggiunto qui
// compare in tutti e due; un secondo elenco finirebbe per divergere.
// k: parole di ricerca, in minuscolo. Gli accenti non contano: la ricerca li toglie sia da qui
// sia da ciò che si scrive, quindi «caffè» trova «caffe».
// ⚠️ Un simbolo in un gruppo solo: cercando, la stessa voce comparirebbe due volte.
const EMOJI_GROUPS = [
  { id:'cibo', nome:'Cibo e ristoranti', voci:[
    {e:'🍕',k:'pizza cibo ristorante'},{e:'🍔',k:'hamburger fast food burger'},
    {e:'🍜',k:'pasta noodle cibo ristorante'},{e:'🍣',k:'sushi pesce ristorante'},
    {e:'🥗',k:'insalata verdura pranzo'},{e:'🥩',k:'carne bistecca grill'},
    {e:'🍱',k:'pranzo box bento cibo'},{e:'🥐',k:'croissant colazione bar'},
    {e:'☕',k:'caffe bar colazione'},{e:'🍺',k:'birra bar locale'},
    {e:'🍷',k:'vino ristorante cena'},{e:'🍸',k:'cocktail aperitivo bar'},
    {e:'🍰',k:'torta dolci pasticceria'},{e:'🍦',k:'gelato dolci'},
    {e:'🍿',k:'popcorn cinema snack'},{e:'🥤',k:'bibita drink takeaway'},
    {e:'🧃',k:'succo bevanda'},{e:'🫖',k:'te infuso bevanda'},
    {e:'🥪',k:'panino sandwich pranzo'},{e:'🍞',k:'pane forno bakery'},
    {e:'🍝',k:'spaghetti pasta primo'},{e:'🍽️',k:'ristorante piatto cena pranzo'},
    {e:'🥖',k:'baguette pane forno'},{e:'🍗',k:'pollo carne rosticceria'},
    {e:'🍤',k:'gamberi pesce frittura'},{e:'🥡',k:'asporto takeaway cinese'},
    {e:'🍫',k:'cioccolato dolci'},{e:'🍪',k:'biscotti dolci'},
  ]},
  { id:'spesa', nome:'Spesa', voci:[
    {e:'🛒',k:'spesa supermercato alimentari'},{e:'🧺',k:'spesa acquisti'},
    {e:'🥛',k:'latte spesa alimenti'},{e:'🥚',k:'uova spesa alimenti'},
    {e:'🧀',k:'formaggio spesa alimenti'},{e:'🫙',k:'conserve dispensa'},
    {e:'🍎',k:'mela frutta fruttivendolo'},{e:'🍌',k:'banana frutta'},
    {e:'🥦',k:'verdura broccoli ortofrutta'},{e:'🥕',k:'carota verdura ortofrutta'},
  ]},
  { id:'trasporti', nome:'Trasporti', voci:[
    {e:'🚗',k:'auto macchina trasporto'},{e:'⛽',k:'benzina carburante auto'},
    {e:'🚌',k:'bus autobus trasporto pubblico'},{e:'🚇',k:'metro metropolitana'},
    {e:'🚂',k:'treno ferrovia'},{e:'✈️',k:'aereo volo viaggio'},
    {e:'🚕',k:'taxi uber trasporto'},{e:'🛵',k:'scooter moto'},
    {e:'🚲',k:'bici bicicletta'},{e:'🛳️',k:'nave traghetto'},
    {e:'🅿️',k:'parcheggio sosta'},
    {e:'🚙',k:'suv auto macchina'},{e:'🏍️',k:'moto motocicletta'},
    {e:'🛴',k:'monopattino'},{e:'🚐',k:'furgone pulmino'},
    {e:'🚚',k:'camion consegna corriere trasporto'},{e:'🔋',k:'batteria ricarica auto elettrica'},
    {e:'🛞',k:'gomme pneumatici ruota gommista'},{e:'🚨',k:'multa polizia sirena'},
    {e:'🪪',k:'patente carta identita documento'},
    {e:'🚄',k:'treno alta velocita frecciarossa italo'},{e:'🏎️',k:'auto da corsa formula 1 sportiva'},
  ]},
  { id:'casa', nome:'Casa', voci:[
    {e:'🏠',k:'casa affitto mutuo abitazione'},{e:'🔧',k:'manutenzione riparazioni'},
    {e:'💡',k:'elettricita luce bolletta'},{e:'💧',k:'acqua bolletta idrico'},
    {e:'🔥',k:'gas riscaldamento bolletta'},{e:'🔌',k:'elettricita energia'},
    {e:'🛋️',k:'arredamento mobili casa'},{e:'🪴',k:'piante giardino'},
    {e:'🧹',k:'pulizie casa domestico'},{e:'🪣',k:'pulizie casa'},
    {e:'🔑',k:'affitto casa chiavi'},{e:'🏗️',k:'ristrutturazione lavori'},
    {e:'📦',k:'trasloco spedizione pacco'},
    {e:'🏡',k:'casa giardino villa'},{e:'🛏️',k:'letto camera materasso'},
    {e:'🪑',k:'sedia mobili arredamento'},{e:'🚪',k:'porta infissi'},
    {e:'🛁',k:'vasca bagno'},{e:'🌡️',k:'termometro temperatura caldaia riscaldamento'},
    {e:'🔩',k:'bullone vite ferramenta'},{e:'🪚',k:'sega falegname legno bricolage fai da te'},
    {e:'🧱',k:'mattoni muratura edilizia lavori'},
  ]},
  { id:'salute', nome:'Salute e benessere', voci:[
    {e:'💊',k:'medicine farmacia salute'},{e:'🏥',k:'ospedale medico visita'},
    {e:'🩺',k:'medico visita salute'},{e:'🦷',k:'dentista odontoiatra'},
    {e:'👁️',k:'oculista vista occhi'},{e:'💪',k:'palestra fitness sport'},
    {e:'🧘',k:'yoga meditazione benessere'},{e:'💆',k:'massaggio benessere spa'},
    {e:'🧴',k:'cosmetici igiene cura'},{e:'🧼',k:'igiene personale'},
    {e:'🧪',k:'analisi esami sangue laboratorio'},{e:'🩻',k:'radiografia esami lastra'},
    {e:'🧠',k:'psicologo mente terapia'},{e:'🦴',k:'ortopedico ossa fisioterapia'},
    {e:'🤒',k:'malato febbre malattia'},
  ]},
  { id:'abbigliamento', nome:'Abbigliamento e shopping', voci:[
    {e:'👗',k:'vestiti abbigliamento shopping'},{e:'👔',k:'camicia vestiti lavoro'},
    {e:'👟',k:'scarpe sneaker abbigliamento'},{e:'👜',k:'borsa accessori'},
    {e:'💄',k:'trucco cosmetici bellezza'},{e:'🛍️',k:'shopping acquisti'},
    {e:'👒',k:'cappello accessori'},{e:'🧥',k:'giacca cappotto'},
    {e:'👓',k:'occhiali accessori'},{e:'⌚',k:'orologio accessori'},
  ]},
  { id:'svago', nome:'Intrattenimento', voci:[
    {e:'🎬',k:'cinema film intrattenimento'},{e:'🎵',k:'musica concerto spotify'},
    {e:'🎮',k:'videogiochi gaming intrattenimento'},{e:'📺',k:'tv streaming netflix'},
    {e:'🎭',k:'teatro spettacolo'},{e:'🎨',k:'arte hobby'},
    {e:'📚',k:'libri lettura cultura'},{e:'🎲',k:'giochi hobby'},
    {e:'🎤',k:'karaoke musica concerto'},{e:'🎸',k:'musica strumento hobby'},
    {e:'🎰',k:'gioco azzardo scommesse'},{e:'🎳',k:'bowling svago'},
    {e:'🎧',k:'cuffie audio musica podcast'},
    {e:'🎹',k:'pianoforte tastiera musica lezioni strumento'},{e:'🎫',k:'biglietto ingresso evento concerto'},
    {e:'🔮',k:'sfera magia oroscopo previsione futuro'},
  ]},
  { id:'finanza', nome:'Finanza e banca', voci:[
    {e:'💰',k:'soldi risparmio finanza'},{e:'💳',k:'carta credito banca pagamento'},
    {e:'💵',k:'contanti soldi'},{e:'🏦',k:'banca istituto finanziario'},
    {e:'📈',k:'investimenti borsa azioni'},{e:'📉',k:'perdita spese'},
    {e:'💹',k:'investimenti finanza'},{e:'💸',k:'spese uscite soldi'},
    {e:'🤑',k:'guadagno entrate soldi'},{e:'🪙',k:'moneta risparmio'},
    {e:'🏧',k:'bancomat prelievo'},
    {e:'💲',k:'dollaro valuta'},{e:'💷',k:'sterlina valuta'},
    {e:'📑',k:'fatture documenti estratto conto'},
  ]},
  { id:'lavoro', nome:'Lavoro', voci:[
    {e:'💼',k:'lavoro ufficio professione'},{e:'🖥️',k:'computer lavoro tech'},
    {e:'📱',k:'telefono cellulare abbonamento'},{e:'📊',k:'report lavoro'},
    {e:'📋',k:'documenti burocrazia'},{e:'🖊️',k:'scrittura ufficio'},
    {e:'🏢',k:'ufficio azienda lavoro'},{e:'📞',k:'telefono comunicazione'},
    {e:'💻',k:'laptop lavoro freelance'},{e:'🖨️',k:'stampa ufficio'},
    {e:'✉️',k:'posta spedizione busta'},
    {e:'🗃️',k:'archivio schedario documenti pratiche'},
  ]},
  { id:'famiglia', nome:'Famiglia', voci:[
    {e:'👶',k:'bambino figlio neonato'},{e:'🧒',k:'figlio bambino scuola'},
    {e:'👨‍👩‍👧‍👦',k:'famiglia'},{e:'❤️',k:'amore regalo donazione'},
    {e:'🎁',k:'regalo dono compleanno'},{e:'🎂',k:'compleanno festa'},
    {e:'🎓',k:'istruzione universita diploma'},{e:'🏫',k:'scuola istruzione'},
    {e:'🧸',k:'giocattoli bambini'},{e:'🍼',k:'bebé neonato'},
  ]},
  { id:'viaggi', nome:'Viaggi e vacanze', voci:[
    {e:'🌍',k:'viaggio estero vacanza'},{e:'🏖️',k:'vacanza mare spiaggia'},
    {e:'⛺',k:'camping vacanza'},{e:'🏔️',k:'montagna escursione'},
    {e:'🗺️',k:'viaggio tour'},{e:'🎒',k:'zaino vacanza scuola'},
    {e:'🏨',k:'hotel albergo soggiorno'},{e:'🗼',k:'turismo viaggio'},
    {e:'🌴',k:'vacanza tropici'},{e:'🎡',k:'parco divertimenti'},
    {e:'🧳',k:'valigia bagaglio viaggio'},{e:'🛂',k:'passaporto dogana viaggio'},
    {e:'🧭',k:'bussola orientamento escursione viaggio'},{e:'⛵',k:'barca vela nautica mare'},
    {e:'🎢',k:'montagne russe luna park gardaland divertimenti'},{e:'🏕️',k:'campeggio camping natura vacanza'},
  ]},
  { id:'sport', nome:'Sport', voci:[
    {e:'⚽',k:'calcio sport'},{e:'🏀',k:'basket sport'},
    {e:'🎾',k:'tennis sport'},{e:'🏊',k:'nuoto piscina sport'},
    {e:'🚴',k:'ciclismo bici sport'},{e:'🏋️',k:'palestra pesi fitness'},
    {e:'⛷️',k:'sci montagna sport invernale'},{e:'🧗',k:'arrampicata sport'},
    {e:'🏄',k:'surf mare sport'},{e:'⛳',k:'golf sport'},
    {e:'🎿',k:'sci sport invernale'},{e:'🥊',k:'boxe sport'},
    {e:'🏐',k:'pallavolo volley sport'},{e:'🏃',k:'corsa running sport'},
  ]},
  { id:'animali', nome:'Animali', voci:[
    {e:'🐶',k:'cane animale domestico'},{e:'🐱',k:'gatto animale domestico'},
    {e:'🐟',k:'pesce acquario animale'},{e:'🐰',k:'coniglio animale'},
    {e:'🐾',k:'veterinario animale cura'},
    {e:'🐴',k:'cavallo equitazione animale'},{e:'🐦',k:'uccello pappagallo animale'},
  ]},
  { id:'istruzione', nome:'Istruzione', voci:[
    {e:'✏️',k:'matita scuola istruzione'},{e:'📝',k:'appunti studio'},
    {e:'🔬',k:'scienza laboratorio corso'},{e:'🧮',k:'matematica calcolo'},
    {e:'📖',k:'libro scolastico studio lettura'},
  ]},
  { id:'varie', nome:'Varie', voci:[
    {e:'📁',k:'cartella generale'},{e:'⭐',k:'preferito speciale stella'},
    {e:'🔔',k:'abbonamento notifica'},{e:'🌱',k:'ambiente ecologia'},
    {e:'♻️',k:'riciclaggio ambiente'},{e:'🌞',k:'energia solare'},
    {e:'🎪',k:'eventi fiera'},{e:'🏛️',k:'comune burocrazia tasse'},
    {e:'⚖️',k:'legale avvocato tasse'},{e:'🧾',k:'ricevuta scontrino tasse'},
    {e:'📮',k:'posta corrispondenza'},{e:'🖼️',k:'arte quadri arredamento'},
    {e:'🕯️',k:'decorazione casa candela'},{e:'🧰',k:'attrezzi bricolage'},
    {e:'🪟',k:'finestre casa'},{e:'🚿',k:'bagno idraulico'},
    {e:'📷',k:'foto fotografia hobby'},{e:'🎥',k:'video riprese hobby'},
    {e:'🕹️',k:'gaming videogiochi hobby'},{e:'🧩',k:'hobby passatempo'},
    {e:'🌐',k:'internet web abbonamento'},{e:'☁️',k:'cloud storage servizi'},
    {e:'🔐',k:'sicurezza assicurazione'},
    {e:'⚙️',k:'ingranaggio meccanica ricambi impostazioni'},{e:'📜',k:'pergamena documento certificato storico'},
  ]},
  // Per categorie intestate a familiari: figli, coppia, ecc.
  { id:'persone', nome:'Persone', voci:[
    {e:'🧑',k:'persona adulto generico'},{e:'👨',k:'uomo padre papa persona'},
    {e:'👩',k:'donna madre mamma persona'},{e:'👦',k:'figlio bambino ragazzo persona'},
    {e:'👧',k:'figlia bambina ragazza persona'},{e:'🧔',k:'uomo barba persona'},
    {e:'👴',k:'nonno anziano persona'},{e:'👵',k:'nonna anziana persona'},
    {e:'🧑‍🤝‍🧑',k:'coppia insieme persone'},
  ]},
  // Voci nate dalle categorie vere dell'app.
  { id:'categorie', nome:'Altre voci', voci:[
    {e:'🤝',k:'prestito anticipo accordo finanziamento'},{e:'📃',k:'contratto documento prestito'},
    {e:'💶',k:'euro soldi denaro stipendio'},{e:'🛡️',k:'assicurazione polizza protezione bollo'},
    {e:'🎟️',k:'buono pasto ticket voucher biglietto'},{e:'🗑️',k:'rifiuti spazzatura tari immondizia'},
    {e:'🏘️',k:'condominio palazzo quartiere case spese condominiali'},{e:'🛣️',k:'autostrada pedaggio telepass strada'},
    {e:'💇',k:'parrucchiere capelli taglio'},{e:'💈',k:'barbiere capelli'},
    {e:'💉',k:'vaccino iniezione siringa salute'},{e:'🩹',k:'cerotto medicazione cura salute'},
    {e:'🪁',k:'centro estivo attivita bambini gioco'},{e:'🤸',k:'ginnastica attivita extrascolastica sport bambini'},
  ]},
  // Pensati per le descrizioni: stati di una faccenda (#☑️chiuso), promemoria, colori.
  { id:'segni', nome:'Segni e stati', voci:[
    {e:'✅',k:'fatto ok chiuso completato spunta'},{e:'☑️',k:'spunta chiuso fatto casella'},
    {e:'✔️',k:'spunta ok fatto'},{e:'❌',k:'no annullato errore croce'},
    {e:'⏳',k:'attesa in corso sospeso clessidra aperto'},{e:'⌛',k:'scaduto tempo clessidra'},
    {e:'⏰',k:'sveglia scadenza promemoria'},{e:'📅',k:'data calendario scadenza'},
    {e:'🗓️',k:'calendario pianificato agenda'},{e:'⚠️',k:'attenzione avviso'},
    {e:'❗',k:'importante urgente esclamativo'},{e:'❓',k:'domanda dubbio da verificare'},
    {e:'📌',k:'puntina fissato importante'},{e:'📍',k:'luogo posizione segnaposto'},
    {e:'🔁',k:'ripeti ricorrente periodico'},{e:'🔄',k:'aggiorna rinnovo'},
    {e:'↩️',k:'rimborso reso ritorno'},{e:'➡️',k:'freccia destra verso'},
    {e:'⬅️',k:'freccia sinistra indietro rientro'},{e:'⬆️',k:'freccia su aumento'},
    {e:'⬇️',k:'freccia giu diminuzione'},{e:'🔒',k:'lucchetto bloccato chiuso'},
    {e:'🔓',k:'lucchetto aperto sbloccato'},{e:'🏷️',k:'etichetta prezzo saldi sconto'},
    {e:'🔖',k:'segnalibro'},{e:'💬',k:'nota commento messaggio'},
    {e:'📎',k:'allegato graffetta'},{e:'🔗',k:'collegamento link legato'},
    {e:'➕',k:'piu aggiungi'},{e:'➖',k:'meno togli'},
    {e:'🚫',k:'vietato no bloccato'},{e:'💯',k:'cento perfetto'},
    {e:'🆕',k:'nuovo'},{e:'🆗',k:'ok'},
    {e:'🔴',k:'rosso cerchio pallino colore'},{e:'🟠',k:'arancione cerchio pallino colore'},
    {e:'🟡',k:'giallo cerchio pallino colore'},{e:'🟢',k:'verde cerchio pallino colore'},
    {e:'🔵',k:'blu cerchio pallino colore'},{e:'🟣',k:'viola cerchio pallino colore'},
    {e:'🟤',k:'marrone cerchio pallino colore'},{e:'⚫',k:'nero cerchio pallino colore'},
    {e:'⚪',k:'bianco cerchio pallino colore'},{e:'🟥',k:'rosso quadrato colore'},
    {e:'🟧',k:'arancione quadrato colore'},{e:'🟨',k:'giallo quadrato colore'},
    {e:'🟩',k:'verde quadrato colore'},{e:'🟦',k:'blu quadrato colore'},
    {e:'🟪',k:'viola quadrato colore'},
  ]},
  { id:'feste', nome:'Feste e ricorrenze', voci:[
    {e:'🎄',k:'natale albero'},{e:'🎅',k:'babbo natale regali'},
    {e:'❄️',k:'neve inverno fiocco'},{e:'⛄',k:'pupazzo neve inverno'},
    {e:'🎆',k:'capodanno fuochi artificio'},{e:'🥂',k:'brindisi capodanno festa'},
    {e:'🍾',k:'spumante champagne festa'},{e:'🎉',k:'festa evento party'},
    {e:'🎊',k:'festa coriandoli carnevale'},{e:'🎈',k:'palloncino festa compleanno'},
    {e:'🎃',k:'halloween zucca'},{e:'🐣',k:'pasqua pulcino'},
    {e:'🕊️',k:'colomba pasqua pace'},{e:'💐',k:'fiori mazzo festa mamma'},
    {e:'🌹',k:'rosa san valentino fiori'},{e:'💝',k:'regalo amore san valentino'},
    {e:'💍',k:'anello matrimonio fidanzamento'},{e:'💒',k:'matrimonio nozze'},
    {e:'⛪',k:'chiesa battesimo comunione cresima'},{e:'🎗️',k:'nastro beneficenza ricordo'},
  ]},
];
const EMOJI_LIST = EMOJI_GROUPS.flatMap(g => g.voci);

// Toglie gli accenti e porta in minuscolo: «Caffè» → «caffe».
const _senzaAccenti = s => s.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase().trim();

// Griglia dei simboli: a lista intera per gruppi, ognuno col suo nome; mentre si cerca, le sole
// voci trovate, di fila. I pulsanti portano il simbolo in data-e: il clic lo legge chi monta la
// griglia (un solo ascoltatore sul contenitore, non un onclick per pulsante).
// gruppi: l'ordine in cui mostrarli, di default quello dell'elenco.
function _emojiGridHtml(q, gruppi = EMOJI_GROUPS) {
  const btn = v => `<button type="button" class="icon-btn" data-e="${v.e}" title="${esc(v.k)}">${v.e}</button>`;
  const ql = _senzaAccenti(q || '');
  if (ql) {
    const trovate = gruppi.flatMap(g => g.voci).filter(v => _senzaAccenti(v.k).includes(ql));
    return trovate.length ? trovate.map(btn).join('')
      : `<div class="icon-grid-empty">Nessun simbolo per «${esc(q.trim())}»</div>`;
  }
  return gruppi.map(g => `<div class="icon-grid-group">${esc(g.nome)}</div>${g.voci.map(btn).join('')}`).join('');
}

// ── Icona della categoria: anteprima + pannello, apertura, ricerca e selezione ──
// Monta il selettore di emoji nel container, con anteprima e pannello di ricerca.
function _iconPickerBuild(containerId, currentEmoji) {
  const wrap = document.getElementById(containerId);
  if (!wrap) return;
  wrap.innerHTML = `
    <div class="icon-picker-preview" onclick="_iconPickerToggle('${containerId}')">
      <span id="${containerId}_preview" class="icon-picker-emoji">${currentEmoji}</span>
      <span class="icon-picker-hint">Clicca per cambiare</span>
    </div>
    <div id="${containerId}_panel" class="icon-picker-panel" style="display:none">
      <input type="text" class="form-control" style="margin-bottom:6px"
             placeholder="Cerca icona…" oninput="_iconPickerSearch('${containerId}',this.value)">
      <div id="${containerId}_grid" class="icon-grid"></div>
    </div>`;
  document.getElementById(containerId + '_grid').addEventListener('click', e => {
    const b = e.target.closest('[data-e]');
    if (b) _iconPickerSelect(containerId, b.dataset.e);
  });
  _iconPickerSearch(containerId, '');
}

// Apre/chiude il pannello e mette il focus sul campo ricerca.
function _iconPickerToggle(cid) {
  const panel = document.getElementById(cid + '_panel');
  const open = panel.style.display === 'none';
  panel.style.display = open ? '' : 'none';
  if (open) panel.querySelector('input').focus();
}

// Filtra le emoji per parola chiave e (ri)disegna la griglia. Niente tetto al numero di voci:
// quello di prima (150) lasciava fuori, a lista intera, tutte quelle in fondo all'elenco.
function _iconPickerSearch(cid, q) {
  document.getElementById(cid + '_grid').innerHTML = _emojiGridHtml(q);
}

// Applica l'emoji scelta (campo nascosto + anteprima) e chiude il pannello.
function _iconPickerSelect(cid, emoji) {
  document.getElementById('c_icon').value = emoji;
  document.getElementById(cid + '_preview').textContent = emoji;
  document.getElementById(cid + '_panel').style.display = 'none';
}

// ── Pulsante 😊 nei campi di testo liberi ──
// Un campo con l'attributo data-simboli riceve un pulsante 😊 dentro, a destra (stesso schema
// del 🧮 dei campi importo, calculator.js): apre la lista dei simboli e quello scelto entra
// dove stava il cursore, al posto dell'eventuale testo selezionato. Per aggiungerlo a un campo
// basta l'attributo: l'aggancio lo fa l'osservatore del modale, qui in fondo.
// Il pannello si chiude scegliendo un simbolo, con Esc, cliccando fuori o col secondo clic su
// 😊. In testa i due gruppi pensati per le descrizioni, poi gli altri nell'ordine di sempre.
let _simPanel = null, _simTarget = null, _simSel = null;
const _SIM_PRIMA = ['segni', 'feste'];
const _simGruppi = () => [
  ..._SIM_PRIMA.map(id => EMOJI_GROUPS.find(g => g.id === id)).filter(Boolean),
  ...EMOJI_GROUPS.filter(g => !_SIM_PRIMA.includes(g.id)),
];

function _simboliChiudi() {
  if (_simPanel) _simPanel.remove();
  _simPanel = _simTarget = _simSel = null;
}

function _simboliApri(campo, btn) {
  if (_simTarget === campo) { _simboliChiudi(); return; }
  _simboliChiudi();
  _simTarget = campo;
  // La selezione si legge adesso: il campo di ricerca del pannello prenderà il fuoco.
  const n = campo.value.length;
  _simSel = [campo.selectionStart ?? n, campo.selectionEnd ?? n];

  // ⚠️ Il pannello sta dentro il velo del modale, non nel corpo del modale: quello scorre
  // (overflow-y:auto) e lo ritaglierebbe, come succedeva al selettore delle categorie. Stando
  // nel velo, sparisce anche quando il modale si chiude senza un clic (es. Esc o Invio).
  // Il velo copre tutta la finestra, quindi le coordinate di position:fixed restano quelle
  // della finestra anche dove il tema gli dà un backdrop-filter.
  const host = campo.closest('.modal-overlay') || document.body;
  const p = document.createElement('div');
  p.className = 'icon-picker-panel simboli-panel';
  p.innerHTML = `<input type="text" class="form-control" placeholder="Cerca… (es. natale, fatto, auto)">
    <div class="icon-grid"></div>`;
  const cerca = p.querySelector('input'), griglia = p.querySelector('.icon-grid');
  const disegna = () => { griglia.innerHTML = _emojiGridHtml(cerca.value, _simGruppi()); };
  cerca.addEventListener('input', disegna);
  // Invio sceglie il primo simbolo trovato: si cerca e si inserisce senza mouse.
  cerca.addEventListener('keydown', e => {
    if (e.key !== 'Enter') return;
    e.preventDefault();
    const primo = griglia.querySelector('[data-e]');
    if (primo) _simboliInserisci(primo.dataset.e);
  });
  griglia.addEventListener('click', e => {
    const b = e.target.closest('[data-e]');
    if (b) _simboliInserisci(b.dataset.e);
  });
  disegna();
  host.appendChild(p);
  _simPanel = p;

  // Sotto il pulsante, allineato al suo bordo destro; sopra se sotto non c'è posto. Sempre
  // dentro la finestra.
  const r = btn.getBoundingClientRect(), w = p.offsetWidth, h = p.offsetHeight;
  const left = Math.max(8, Math.min(r.right - w, innerWidth - w - 8));
  const top  = r.bottom + 4 + h <= innerHeight - 8 ? r.bottom + 4 : Math.max(8, r.top - 4 - h);
  p.style.left = left + 'px';
  p.style.top  = top + 'px';
  cerca.focus();
}

function _simboliInserisci(sym) {
  const campo = _simTarget, [da, a] = _simSel || [0, 0];
  _simboliChiudi();
  if (!campo) return;
  campo.setRangeText(sym, da, a, 'end');
  campo.focus();
  // Chi ascolta il campo deve accorgersene come di un carattere scritto: in Transazioni i
  // suggerimenti di chiave # si ricalcolano su 'input'.
  campo.dispatchEvent(new Event('input', { bubbles: true }));
}

// Aggiunge il pulsante 😊 a un campo (idempotente). Avvolge il campo in un contenitore
// relativo, così il pulsante può stargli dentro, a destra.
function _simboliAggancia(campo) {
  if (campo.dataset.simboliPronto) return;
  campo.dataset.simboliPronto = '1';
  const wrap = document.createElement('div');
  wrap.className = 'simboli-field-wrap';
  campo.parentNode.insertBefore(wrap, campo);
  wrap.appendChild(campo);
  campo.classList.add('has-simboli-btn');
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'simboli-field-btn';
  btn.tabIndex = -1;                                     // il Tab resta fra i campi
  btn.title = 'Inserisci un simbolo';
  btn.textContent = '😊';
  btn.addEventListener('mousedown', e => e.preventDefault());   // non togliere il fuoco al campo
  btn.addEventListener('click', () => _simboliApri(campo, btn));
  wrap.appendChild(btn);
}

// Fuori dal pannello e dal suo pulsante, un clic lo chiude; Esc pure, e lì si ferma (fase di
// cattura): non deve arrivare a chi chiuderebbe anche altro.
document.addEventListener('mousedown', e => {
  if (_simPanel && !_simPanel.contains(e.target) && !e.target.closest('.simboli-field-btn')) _simboliChiudi();
}, true);
document.addEventListener('keydown', e => {
  if (_simPanel && e.key === 'Escape') { e.stopPropagation(); e.preventDefault(); _simboliChiudi(); }
}, true);
window.addEventListener('resize', () => { if (_simPanel) _simboliChiudi(); });

// Osserva il corpo del modale: a ogni openModal() aggancia il pulsante ai campi data-simboli
// nuovi, e chiude il pannello se il campo a cui serviva non c'è più.
(function () {
  const installa = () => {
    const body = document.getElementById('modalBody');
    if (!body) return;
    const scan = () => {
      body.querySelectorAll('[data-simboli]').forEach(_simboliAggancia);
      if (_simTarget && !_simTarget.isConnected) _simboliChiudi();
    };
    scan();
    new MutationObserver(scan).observe(body, { childList: true, subtree: true });
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', installa);
  else installa();
})();
