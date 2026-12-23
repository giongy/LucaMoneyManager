/* ═══════════════════════════════════════════════════════════════════════════
   LucaMoneyManager — pages/portfolio.js
   Pagina Portafoglio (4 tab: portfolio/analisi/storico/proiezione — l'ultima in proiezione.js)
   (estratta da app.js, stadio 7d del refactor)

   Dipendenze esterne (lazy a runtime):
   - FREQ_LABELS (scheduled.js)
   - _todayStr, _dateStr (transactions.js)
   - currentPage, renderDashboard (router / dashboard)
═══════════════════════════════════════════════════════════════════════════ */

// Stato pagina (era in scheduled.js con FIXME, ora nel posto corretto)
let _portfolioActiveOnly = 'active'; // 'active' | 'closed' | 'all'
let _portfolioTypeFilter = 'all';    // 'all' | 'equity' | 'bond'
let _portfolioSort = { col: 'ticker', dir: 1 };
let _portfolioTab = 'portfolio';
let _portfolioItems = [];
let _portStoricoExp    = new Set();
let _portStoricoFilter = 'all'; // 'all' | 'active' | 'closed'
let _portfolioPriceStatus = {}; // id → 'ok' | 'fail' | undefined (grigio)

// ── Ordine cronologico delle righe di portfolio_transactions ────────────────
// Il backend le restituisce `date DESC, id DESC`. Per mostrarle servono due cose insieme:
// rimetterle in ordine cronologico, e tenere le righe FIGLIE (commissione, rateo,
// plus/minusvalenza — quelle con parent_pt_id) subito SOTTO l'operazione che le ha generate.
// A parità di data il solo confronto sulla data non basta: Array.sort è stabile, quindi
// conserva l'id decrescente del backend e le figlie finiscono SOPRA la madre — dove la loro
// ✕ diventa un "↳ generata dall'operazione qui sopra" che punta alla riga sbagliata.
// La chiave di gruppo è l'id della madre (per la madre stessa, il proprio id): le figlie
// portano sempre la data della madre (buyStock/sellStock), quindi il gruppo non si spezza mai.
// ⚠️ Lo usano sia la scheda Storico sia il modale "Storico operazioni": l'ordine deve essere
// lo stesso nei due posti, ed è per questo che il comparatore sta qui e non dentro l'uno o
// l'altro — duplicato, era già divergito una volta.
function sortPortfolioTxsChrono(txs) {
  const groupKey = t => t.parent_pt_id || t.id;
  return [...txs].sort((a, b) =>
       a.date.localeCompare(b.date)
    || groupKey(a) - groupKey(b)
    || (a.parent_pt_id ? 1 : 0) - (b.parent_pt_id ? 1 : 0)
    || a.id - b.id);
}

// ── Categorie di sistema degli investimenti (system_key, v25) ───────────────
// La chiave è l'indirizzo a cui il codice scrive; il NOME lo decide l'utente, che può
// rinominare la categoria, spostarla sotto un'altra o farla assorbire da un'altra con
// "sposta ed elimina". Quindi ogni testo che dice DOVE finisce un movimento deve leggere il
// nome da qui: scriverlo a mano significa raccontare il falso al primo rinomina.
// Il nome di riserva serve solo finché la categoria non esiste (DB nuovo, o eliminata da vuota):
// è quello con cui l'app la ricreerà alla prima operazione.
const SYS_CAT_FALLBACK = {
  plusvalenze:      'Plusvalenze',
  minusvalenze:     'Minusvalenze',
  imposte_rendite:  'Imposte su rendite',
  cedole_dividendi: 'Cedole e dividendi',
};

// Categoria agganciata a una chiave, con il segnale "non esiste ancora" (_missing) per poterlo
// dire invece di far finta che ci sia. excluded_from_budget riflette la realtà: se l'utente ha
// spostato le plusvalenze su una categoria non esclusa, i testi lo devono ammettere.
function sysCat(cats, key) {
  const c = (cats || []).find(x => x.system_key === key);
  if (c) return c;
  return { name: SYS_CAT_FALLBACK[key], icon: '', system_key: key, _missing: true,
           excluded_from_budget: key === 'cedole_dividendi' ? 0 : 1 };
}

// Etichetta pronta per i testi: "📁 Nome" (senza icona se non c'è).
function sysCatLabel(cats, key) {
  const c = sysCat(cats, key);
  return `${c.icon ? esc(c.icon) + ' ' : ''}${esc(c.name)}`;
}

// Calcola valore di mercato di una posizione (gestisce equity e bond)
// Convenzione: bond price stored in forma percentuale (99.5 = 99.5% di par),
// quindi cash bond = qty × price / 100, cash equity = qty × price.
function portfolioItemValue(i, useAvg = false) {
  const price = useAvg ? i.avg_price : (i.current_price || i.avg_price);
  if (i.asset_type === 'bond') return i.quantity * price / 100;
  return i.quantity * price;
}

// Commissione d'acquisto ancora "dentro" la posizione detenuta.
// avg_price incorpora le commissioni di acquisto (vedi buyStock), quindi ogni calcolo
// basato su avg_price le sconta già. La Var. prezzo (ex P&L mkt) però deve misurare la sola variazione
// di prezzo: per scorporarle serve la quota di commissione relativa alle quote ancora
// in portafoglio — sul venduto la commissione è già confluita nel realized.
function heldBuyCommission(i) {
  const buyComm = i.total_buy_commissions || 0;
  if (!buyComm) return 0;
  const soldQty = i.total_sold_qty || 0;
  const totQty  = i.quantity + soldQty;
  if (totQty <= 0) return 0;
  return buyComm * (i.quantity / totQty);
}

// Costi di una posizione: tutto ciò che è uscito oltre al prezzo dei titoli, per comprarli e
// tenerli — commissioni di acquisto e vendita più le altre spese registrate sul titolo (Tobin
// tax, bollo…). Restano fuori il rateo (torna con la cedola) e le imposte su rendite, che sono
// una quota del guadagno e non un costo.
function positionCosts(i) {
  return (i.total_commissions || 0) + (i.total_other_expenses || 0);
}

// Tariffa di commissione stimata per tipo ('equity'/'bond'), ricavata dalle operazioni già fatte:
// mediana di commissione/controvalore (api.getPortfolioCommissionRates). La mediana e non la
// media perché qualche riga anomala (mercato estero, commissione inserita a mano) non deve
// spostare la stima. Senza storico per quel tipo si usa quello dell'altro; senza nessuno, 0.
let _portfolioCommRates = { equity: 0, bond: 0 };
function _computeCommRates(rows) {
  const median = a => { if (!a.length) return null; const s = a.slice().sort((x,y)=>x-y), m = s.length >> 1;
                        return s.length % 2 ? s[m] : (s[m-1] + s[m]) / 2; };
  const by = t => rows.filter(r => (r.asset_type || 'equity') === t && r.rate > 0).map(r => r.rate);
  const all = median(rows.filter(r => r.rate > 0).map(r => r.rate)) || 0;
  return { equity: median(by('equity')) ?? all, bond: median(by('bond')) ?? all };
}

// "Netto se vendi": cosa resta in tasca, rispetto a quanto speso, se si vendesse tutto ora.
// Parte dal Rendimento (ex Tot. Return) (prezzo + plusvalenze realizzate + cedole/dividendi − commissioni e
// spese) e toglie ciò che manca per chiudere davvero la posizione:
//   - commissione di vendita stimata (tariffa mediana dello storico × valore attuale);
//   - imposta sulla plusvalenza: (valore − commissione − carico) × aliquota, solo se positiva.
//     Il carico (avg_price) contiene già le commissioni d'acquisto, che sono deducibili; la
//     Tobin tax invece no, quindi resta fuori dalla base ma è già tolta nel Rendimento.
//     Aliquota: 26% per le azioni, quella della cedola per le obbligazioni (12,5% titoli di
//     Stato, 26% gli altri — la stessa che vale sulla plusvalenza);
//   - imposta sulle plusvalenze GIÀ REALIZZATE (realized_pnl − commissioni di vendita), per la
//     parte non ancora coperta dalle imposte su rendite registrate (registerPortfolioTax): la
//     banca le addebita settimane dopo la vendita, e fino ad allora il Rendimento contiene la
//     plusvalenza lorda. Senza questa voce una compravendita in utile faceva SALIRE il netto,
//     perché alzava il carico delle quote rimaste (meno imposta stimata sul non realizzato)
//     senza stimare quella dovuta sul realizzato.
//   L'imposta si calcola sul guadagno complessivo (realizzato + non realizzato), così una
//   perdita realizzata compensa un utile latente sullo stesso titolo e viceversa.
// Non conosce le minusvalenze pregresse ("zainetto"): se ce ne sono, l'imposta vera è minore.
// Su una posizione chiusa la commissione stimata vale 0 e resta il risultato effettivo, al netto
// dell'imposta eventualmente ancora da pagare.
function positionNetIfSold(i) {
  const isBond = i.asset_type === 'bond';
  const div    = isBond ? 100 : 1;
  const tr     = positionTotalReturn(i);
  const value  = tr.currentValue;
  const carico = i.quantity * (i.avg_price || 0) / div;
  const rate   = _portfolioCommRates[isBond ? 'bond' : 'equity'] || 0;
  const sellComm = i.quantity > 0 ? value * rate : 0;
  const taxRate  = (isBond ? (i.coupon_tax ?? 12.5) : 26) / 100;
  const gain     = i.quantity > 0 ? value - sellComm - carico : 0;     // non realizzato
  const realizedGain = (i.realized_pnl || 0) - (i.total_sell_commissions || 0);
  const totalGain = gain + realizedGain;
  const taxTotal  = totalGain > 0 ? totalGain * taxRate : 0;           // imposta su tutto il guadagno
  const paidTax   = i.total_taxes || 0;
  const tax       = Math.max(0, taxTotal - paidTax);                   // quella ancora da pagare
  const net = tr.totalReturn - sellComm - paidTax - tax;
  // % sulla stessa base del Rendimento (positionTotalReturn), così le due si confrontano
  const maxInvested = (i.quantity + (i.total_sold_qty || 0)) * (i.avg_price || 0) / div;
  const pct = maxInvested > 0 ? (net / maxInvested) * 100 : 0;
  // Ripartizione per il tooltip. "Già guadagnato" = ciò che non dipende più dal prezzo:
  // plusvalenze realizzate al netto della loro imposta (pagata o ancora da pagare) + cedole e
  // dividendi (registrati già netti). "Vendendo ora" è il resto, per differenza, così le due
  // parti sommano sempre al netto: contiene il non realizzato, la commissione stimata e le
  // spese del titolo (Tobin tax, bollo…), che appartengono alla posizione e non a una vendita.
  const income  = (i.total_coupons || 0) + (i.total_dividends || 0);
  const realizedNet = realizedGain > 0 ? realizedGain * (1 - taxRate) : realizedGain;
  const earned  = realizedNet + income;
  return { net, pct, sellComm, tax, taxRate, rate, gain, realizedGain, totalGain, paidTax,
           totalReturn: tr.totalReturn, value, income, realizedNet, earned, pending: net - earned };
}

// Il conto di "Netto se vendi" riga per riga, per il tooltip della colonna.
function _netIfSoldTooltip(n, open) {
  const pct = v => (v * 100).toLocaleString('it-IT', { maximumFractionDigits: 3 }) + '%';
  const lines = [
    open ? 'Se vendessi tutto ora, rispetto a quanto hai speso:' : 'Posizione chiusa: risultato effettivo',
    `Rendimento (prezzo, cedole/dividendi, costi già pagati)  ${fmt.currency(n.totalReturn)}`,
  ];
  if (open) lines.push(`− commissione di vendita stimata (${pct(n.rate)} del valore)  ${fmt.currency(n.sellComm)}`);
  if (n.paidTax > 0) lines.push(`− imposte su rendite già pagate  ${fmt.currency(n.paidTax)}`);
  if (open || Math.abs(n.realizedGain) > 0.005) {
    const parti = [];
    if (open) parti.push(`${fmt.currency(n.gain)} se vendi ora`);
    if (Math.abs(n.realizedGain) > 0.005) parti.push(`${fmt.currency(n.realizedGain)} già realizzati`);
    const base = `plusvalenza ${fmt.currency(n.totalGain)} (${parti.join(' + ')})`;
    if (n.totalGain <= 0) lines.push(`− imposta: nessuna, ${base} non positiva`);
    else if (n.tax > 0) lines.push(`− imposta ${pct(n.taxRate)} ancora da pagare su ${base}  ${fmt.currency(n.tax)}`);
    else lines.push(`− imposta ${pct(n.taxRate)} su ${base}: già coperta da quelle pagate`);
  }
  lines.push(`= ${fmt.currency(n.net)}`);
  // Di cui: già guadagnato / vendendo ora. Solo su posizione aperta con qualcosa di già
  // incassato: chiusa è tutto "già", e senza incassi sarebbe tutto "vendendo ora".
  if (open && Math.abs(n.earned) > 0.005) {
    lines.push('', 'di cui:');
    const voci = [];
    if (Math.abs(n.realizedNet) > 0.005) voci.push(`vendite ${fmt.currency(n.realizedNet)} netto imposta`);
    if (Math.abs(n.income) > 0.005) voci.push(`cedole/dividendi ${fmt.currency(n.income)}`);
    lines.push(`  già guadagnato  ${fmt.currency(n.earned)}  (${voci.join(' + ')})`);
    lines.push(`  vendendo ora  ${fmt.currency(n.pending)}  (prezzo attuale, meno commissione, imposta e spese del titolo)`);
  }
  if (open) lines.push('', 'Tariffa stimata dalle tue compravendite passate (mediana). Non tiene conto di eventuali minusvalenze pregresse, che ridurrebbero l\'imposta.');
  return lines.join('\n');
}

// Vero se un'obbligazione attiva, con cedola (non zero-coupon) e scadenza ancora futura, non ha
// nessuna pianificata ATTIVA collegata (scheduled_transactions.portfolio_id, contata lato server
// in active_scheduled_count, vedi Database.getPortfolio). "Aggiungi cedola a pianificate" è un
// passo separato dall'acquisto: se lo si dimentica, prima di questo controllo non c'era alcun
// segnale finché non mancava davvero l'incasso di una cedola attesa.
function bondMissingCouponSchedule(i) {
  if (i.asset_type !== 'bond' || !(i.quantity > 0) || !(i.coupon_rate > 0) || !i.maturity_date) return false;
  const today = new Date(); today.setHours(0,0,0,0);
  if (new Date(i.maturity_date + 'T00:00:00') < today) return false;
  return !(i.active_scheduled_count > 0);
}

// ── Metriche di rendimento ──────────────────────────────────────────────────

// Current yield netto annuo: cedola netta annua / prezzo attuale × 100
// Es. bond cedola 4%, tax 12.5%, prezzo 95 → (4×0.875)/95×100 = 3.68% annuo netto
function bondCurrentYield(i) {
  if (i.asset_type !== 'bond' || !i.coupon_rate || !i.current_price) return null;
  const tax = i.coupon_tax != null ? i.coupon_tax : 12.5;
  const annualNet = i.coupon_rate * (1 - tax / 100);
  return annualNet / i.current_price * 100;
}

// YTM approssimato (bond-equivalent yield)
// YTM ≈ (C + (100-P)/n) / ((100+P)/2)
// dove C=cedola%/anno, P=prezzo attuale %, n=anni a scadenza
// Restituisce { gross, net, years } o null se manca scadenza/cedola/prezzo
function bondYTM(i) {
  if (i.asset_type !== 'bond' || !i.coupon_rate || !i.maturity_date || !i.current_price) return null;
  const today = new Date();
  const mat   = new Date(i.maturity_date);
  const years = (mat - today) / (365.25 * 24 * 3600 * 1000);
  if (years <= 0.01) return null;  // scaduto o troppo vicino
  const C = i.coupon_rate;
  const P = i.current_price;
  const gross = (C + (100 - P) / years) / ((100 + P) / 2) * 100;
  const tax = i.coupon_tax != null ? i.coupon_tax : 12.5;
  const net = gross * (1 - tax / 100);
  return { gross, net, years };
}

// Total Return € — unrealized da avg_price corrente, realized calcolato lato server
//   unrealized = (current_price − avg_price) × qty_attuale
//   realized   = i.realized_pnl (walking-through cronologico dei buy/sell con avg runtime — vedi Database.getPortfolio)
//   totalReturn = unrealized + realized + cedole + dividendi − commissioni_vendita − altre_spese
//   (commissioni di acquisto sono già incluse in avg_price/realized tramite la formula in buyStock)
// Convenzione: bond price stored in forma percentuale (99.5 = 99.5% di par),
// quindi ogni cash bond = qty × price / 100. Per equity div=1.
function positionTotalReturn(i) {
  const isBond = i.asset_type === 'bond';
  const div    = isBond ? 100 : 1;
  const avg    = i.avg_price || 0;
  const cur    = i.current_price || avg;

  const currentValue   = i.quantity * cur / div;
  const heldCostBasis  = i.quantity * avg / div;
  const unrealized     = currentValue - heldCostBasis;

  const soldQty        = i.total_sold_qty || 0;
  const realized       = i.realized_pnl || 0;

  const coup    = i.total_coupons          || 0;
  const divi    = i.total_dividends        || 0;
  const sellCom = i.total_sell_commissions || 0;
  const otherE  = i.total_other_expenses   || 0;

  const totalReturn = unrealized + realized + coup + divi - sellCom - otherE;
  // % sul max capitale investito (posizione attuale + venduta, tutte al costo medio)
  const maxInvested = (i.quantity + soldQty) * avg / div;
  const pct = maxInvested > 0 ? (totalReturn / maxInvested) * 100 : 0;
  return { totalReturn, pct, currentValue, unrealized, realized };
}

// Disegna la pagina Portafoglio: barra tab (Portafoglio/Analisi/Storico) + filtri (stato, tipo)
// e la vista attiva. Carica posizioni e conti, calcola i totali e collega gli handler.
async function renderPortfolio() {
  const pg = document.getElementById('pg-portfolio');
  const [items, accounts, commRates] = await Promise.all([api.getPortfolio(), api.getAccounts(),
                                                          // la stima è un di più: se manca, la pagina resta in piedi
                                                          api.getPortfolioCommissionRates().catch(() => [])]);
  _portfolioItems = items;
  _portfolioCommRates = _computeCommRates(commRates || []);
  const investAccounts = accounts.filter(a => a.type === 'investment' && !a.is_closed);

  const visibleItems = items
    .filter(i => _portfolioActiveOnly === 'active' ? i.quantity > 0 : _portfolioActiveOnly === 'closed' ? i.quantity === 0 : true)
    .filter(i => _portfolioTypeFilter === 'all' ? true : (i.asset_type || 'equity') === _portfolioTypeFilter);

  const totalInvested    = visibleItems.reduce((s,i) => s + portfolioItemValue(i, true), 0);
  const totalCurrent     = visibleItems.reduce((s,i) => s + portfolioItemValue(i, false), 0);
  const totalCosts       = visibleItems.reduce((s,i) => s + positionCosts(i), 0);
  const totalCommissions = visibleItems.reduce((s,i) => s + (i.total_commissions || 0), 0);
  // P&L mercato = sola variazione di prezzo: scorpora le commissioni d'acquisto che
  // avg_price (e quindi totalInvested) include già. Coerente con la colonna "Var. prezzo".
  const totalHeldBuyComm = visibleItems.reduce((s,i) => s + heldBuyCommission(i), 0);
  const totalPnL         = totalCurrent - totalInvested + totalHeldBuyComm;
  const pnlBase          = totalInvested - totalHeldBuyComm;
  const pnlPct           = pnlBase ? (totalPnL/pnlBase)*100 : 0;
  const totalNominal     = visibleItems.filter(i => i.asset_type === 'bond').reduce((s,i) => s + (i.quantity || 0), 0);
  const totalCoupons     = visibleItems.reduce((s,i) => s + (i.total_coupons   || 0), 0);
  const totalDividends   = visibleItems.reduce((s,i) => s + (i.total_dividends || 0), 0);
  const totalReturnAll   = visibleItems.reduce((s,i) => s + positionTotalReturn(i).totalReturn, 0);
  // Base = somma di max invested (posizione attuale + venduta al costo medio)
  const totalMaxInvested = visibleItems.reduce((s,i) => {
    const div = i.asset_type === 'bond' ? 100 : 1;
    const soldQty = i.total_sold_qty || 0;
    return s + (i.quantity + soldQty) * (i.avg_price || 0) / div;
  }, 0);
  const totalReturnPct   = totalMaxInvested > 0 ? (totalReturnAll / totalMaxInvested) * 100 : 0;

  pg.innerHTML = `
    <div style="display:flex;align-items:center;gap:0;flex-shrink:0;margin-bottom:16px">
      <div class="scheduled-tabs" style="margin-bottom:0">
        <button class="sched-tab ${_portfolioTab==='portfolio'?'active':''}" onclick="_setPortfolioTab('portfolio')">📋 Portafoglio</button>
        <button class="sched-tab ${_portfolioTab==='analisi'?'active':''}"   onclick="_setPortfolioTab('analisi')">📊 Analisi</button>
        <button class="sched-tab ${_portfolioTab==='storico'?'active':''}"   onclick="_setPortfolioTab('storico')">📋 Storico</button>
        <button class="sched-tab ${_portfolioTab==='proiezione'?'active':''}" onclick="_setPortfolioTab('proiezione')">🔮 Proiezione</button>
      </div>
      <button class="btn btn-ghost" style="margin-left:10px;flex-shrink:0" onclick="showPortfolioHelp()"
              title="Dove finiscono i soldi di un acquisto, cosa sono plusvalenze e imposte, cosa succede se tocchi le categorie">❓ Come funziona</button>
      ${investAccounts.length && _portfolioTab==='portfolio' ? `
        <div style="margin-left:auto;padding-bottom:2px;display:flex;align-items:center;gap:10px">
          <div style="display:flex;flex-direction:column;align-items:center;gap:5px;padding:6px 10px;background:var(--bg3);border-radius:10px;border-top:2px solid var(--accent);box-shadow:0 0 0 1px color-mix(in srgb,var(--accent) 22%,transparent) inset">
            <span style="font-size:10px;color:var(--accent);text-transform:uppercase;letter-spacing:.7px;line-height:1;font-weight:700">Visualizza</span>
            <div class="theme-toggle-group" style="margin:0">
              <button class="btn theme-btn ${_portfolioActiveOnly==='active'?'theme-btn-active':''}" style="${_portfolioActiveOnly==='active'?'background:var(--accent);border-color:var(--accent);color:#fff':''}" onclick="_setPortfolioFilter('active')">Solo attivi</button>
              <button class="btn theme-btn ${_portfolioActiveOnly==='closed'?'theme-btn-active':''}" style="${_portfolioActiveOnly==='closed'?'background:var(--accent);border-color:var(--accent);color:#fff':''}" onclick="_setPortfolioFilter('closed')">Chiusi</button>
              <button class="btn theme-btn ${_portfolioActiveOnly==='all'?'theme-btn-active':''}"    style="${_portfolioActiveOnly==='all'?'background:var(--accent);border-color:var(--accent);color:#fff':''}" onclick="_setPortfolioFilter('all')">Tutti</button>
            </div>
          </div>
          <div style="display:flex;flex-direction:column;align-items:center;gap:5px;padding:6px 10px;background:var(--bg3);border-radius:10px;border-top:2px solid var(--accent2);box-shadow:0 0 0 1px color-mix(in srgb,var(--accent2) 22%,transparent) inset">
            <span style="font-size:10px;color:var(--accent2);text-transform:uppercase;letter-spacing:.7px;line-height:1;font-weight:700">Tipo</span>
            <div class="theme-toggle-group" style="margin:0">
              <button class="btn theme-btn ${_portfolioTypeFilter==='all'?'theme-btn-active':''}"    style="${_portfolioTypeFilter==='all'?'background:var(--accent2);border-color:var(--accent2);color:#fff':''}" onclick="_setPortfolioTypeFilter('all')">Tutti</button>
              <button class="btn theme-btn ${_portfolioTypeFilter==='equity'?'theme-btn-active':''}" style="${_portfolioTypeFilter==='equity'?'background:var(--accent2);border-color:var(--accent2);color:#fff':''}" onclick="_setPortfolioTypeFilter('equity')">Azioni</button>
              <button class="btn theme-btn ${_portfolioTypeFilter==='bond'?'theme-btn-active':''}"   style="${_portfolioTypeFilter==='bond'?'background:var(--accent2);border-color:var(--accent2);color:#fff':''}" onclick="_setPortfolioTypeFilter('bond')">Obbligazioni</button>
            </div>
          </div>
          <div style="width:1px;height:36px;background:var(--border);margin:0 4px;flex-shrink:0"></div>
          <button class="btn btn-success" id="btnRefreshPrices">🌐 Aggiorna valori online</button>
          <div style="width:1px;height:36px;background:var(--border);margin:0 4px;flex-shrink:0"></div>
          <button class="btn btn-primary" id="btnBuyStock">+ Acquista</button>
        </div>` : ''}
    </div>
    <div id="portfolioContent" style="flex:1;overflow-y:auto">
    ${!investAccounts.length ? `
      <div class="card" style="padding:32px;text-align:center;color:var(--txt2)">
        <div style="font-size:32px;margin-bottom:12px">💼</div>
        <div style="font-size:16px;font-weight:600;margin-bottom:8px">Nessun conto investimento</div>
        <div style="margin-bottom:16px">Per usare il portafoglio crea prima un conto di tipo <strong>Investimento</strong>.</div>
        <button class="btn btn-primary" onclick="navigate('accounts')">Vai ai Conti →</button>
      </div>` : _portfolioTab === 'analisi' ? `
    <div id="pgPortfolioAnalisi"></div>
    ` : _portfolioTab === 'storico' ? `
    <div id="pgPortfolioStorico"></div>
    ` : _portfolioTab === 'proiezione' ? `
    <div id="pgPortfolioProiezione"></div>
    ` : `
    <div class="portfolio-summary">
      <div class="stat-card">
        <div class="stat-label">💼 Investito</div>
        <div class="stat-value" style="color:var(--accent)">${fmt.currency(totalInvested)}</div>
      </div>
      <div class="stat-card">
        <div class="stat-label">📊 Valore Attuale</div>
        <div class="stat-value" style="color:var(--accent2)">${fmt.currency(totalCurrent)}</div>
      </div>
      <div class="stat-card" title="Variazione di prezzo dei titoli ancora in portafoglio: valore attuale − prezzo pagato al mercato (commissioni escluse, sono nel Rendimento)">
        <div class="stat-label">📈 Var. prezzo</div>
        <div class="stat-value ${totalPnL>=0?'pnl-positive':'pnl-negative'}">${fmt.currency(totalPnL)}</div>
        <div class="stat-sub ${totalPnL>=0?'pnl-positive':'pnl-negative'}">${fmt.pct(pnlPct)}</div>
      </div>
      <div class="stat-card" title="Rendimento totale, già maturato: variazione di prezzo + cedole + dividendi + plusvalenze realizzate − tutte le commissioni e spese">
        <div class="stat-label">🏁 Rendimento</div>
        <div class="stat-value ${totalReturnAll>=0?'pnl-positive':'pnl-negative'}">${fmt.currency(totalReturnAll)}</div>
        <div class="stat-sub ${totalReturnAll>=0?'pnl-positive':'pnl-negative'}">${fmt.pct(totalReturnPct)}</div>
      </div>
      ${(totalCoupons + totalDividends) > 0 ? `
      <div class="stat-card" title="Cedole bond + dividendi azioni incassati netti">
        <div class="stat-label">💵 Incassi</div>
        <div class="stat-value" style="color:var(--income)">${fmt.currency(totalCoupons + totalDividends)}</div>
        ${totalCoupons > 0 && totalDividends > 0 ? `<div class="stat-sub" style="color:var(--txt3)">Ced. ${fmt.currency(totalCoupons)} · Div. ${fmt.currency(totalDividends)}</div>` : ''}
      </div>` : ''}
      ${totalNominal > 0 ? `
      <div class="stat-card">
        <div class="stat-label">🏷️ Nominale (a 100)</div>
        <div class="stat-value" style="color:var(--txt2)">${fmt.currency(totalNominal)}</div>
      </div>` : ''}
      ${totalCosts > 0 ? `
      <div class="stat-card" title="Tutto ciò che è uscito oltre al prezzo dei titoli: commissioni di acquisto e vendita, Tobin tax e altre spese registrate sui titoli. Escluse le imposte sulle plusvalenze (sono una quota del guadagno) e il rateo (torna con la cedola).">
        <div class="stat-label">💸 Costi</div>
        <div class="stat-value" style="color:var(--txt2)">${fmt.currency(totalCosts)}</div>
        <div class="stat-sub" style="color:var(--txt3)">Comm. ${fmt.currency(totalCommissions)} · Altre ${fmt.currency(totalCosts - totalCommissions)}</div>
      </div>` : ''}
    </div>
    <div class="card">
      <div class="table-wrap">
        <table><thead><tr>
          ${[
            ['tipo',     'Tipo',          ''],
            ['acquisto', 'Acquisto',      ''],
            ['ticker',   'Ticker',        ''],
            ['nome',     'Nome',          ''],
            ['paese',    'Paese',         ''],
            ['scadenza', 'Scadenza',      ''],
            ['conto',    'Conto',         ''],
            ['qty',      'Qtà / Nominale',''],
            ['avg',      'Prezzo Medio',  ''],
            ['cur',      'Prezzo Att.',   ''],
            ['valore',   'Valore',        'text-right'],
            // Dal lordo al netto, da sinistra a destra: ogni colonna è la precedente con
            // qualcosa in più o in meno, e il risultato finale chiude la riga.
            ['pnl',      'Var. prezzo',   'text-right'],
            ['comm',     'Costi',         'text-right'],
            ['totret',   'Rendimento',    'text-right'],
            ['nettocg',  'Netto se vendi','text-right'],
          ].map(([col, label, cls]) => {
            const active = _portfolioSort.col === col;
            const ind = active ? (_portfolioSort.dir > 0 ? ' ▲' : ' ▼') : '';
            return `<th class="${cls} sched-th-sort" style="cursor:pointer;white-space:nowrap" onclick="_portfolioSortBy('${col}')">${label}<span class="sort-ind">${ind}</span></th>`;
          }).join('')}
        </tr></thead><tbody>
        ${(() => {
          let rows = visibleItems.slice();
          // Calcola valori per il sort
          rows = rows.map(i => {
            const val  = portfolioItemValue(i, false);
            const cost = portfolioItemValue(i, true);
            const tr   = positionTotalReturn(i);
            // Var. prezzo = sola variazione di prezzo, al lordo della commissione d'acquisto
            // (che avg_price — e quindi cost — include già). Il Rendimento resta netto.
            const pnl  = val - cost + heldBuyCommission(i);
            // Netto se vendi: vedi positionNetIfSold (commissione di vendita e imposta stimate).
            const nis = positionNetIfSold(i);
            return { ...i, _val: val, _cost: cost, _pnl: pnl, _comm: positionCosts(i),
                     _totret: tr.totalReturn, _totretPct: tr.pct, _nettoCg: nis.net, _nis: nis };
          });
          const col = _portfolioSort.col, dir = _portfolioSort.dir;
          rows.sort((a, b) => {
            let va, vb;
            switch (col) {
              case 'tipo':     va = a.asset_type || ''; vb = b.asset_type || ''; break;
              case 'acquisto': va = a.first_buy_date||'9999'; vb = b.first_buy_date||'9999'; break;
              case 'ticker':   va = a.ticker || '';     vb = b.ticker || '';     break;
              case 'nome':     va = a.name || '';       vb = b.name || '';       break;
              case 'paese':    va = a.country || '';    vb = b.country || '';    break;
              case 'scadenza': va = a.maturity_date||'9999'; vb = b.maturity_date||'9999'; break;
              case 'conto':    va = a.account_name||''; vb = b.account_name||''; break;
              case 'qty':      va = a.quantity||0;      vb = b.quantity||0;      break;
              case 'avg':      va = a.avg_price||0;     vb = b.avg_price||0;     break;
              case 'cur':      va = a.current_price||0; vb = b.current_price||0; break;
              case 'valore':   va = a._val;             vb = b._val;             break;
              case 'nettocg':  va = a._nettoCg ?? -Infinity; vb = b._nettoCg ?? -Infinity; break;
              case 'comm':     va = a._comm;            vb = b._comm;            break;
              case 'pnl':      va = a._pnl;             vb = b._pnl;             break;
              case 'totret':   va = a._totret;          vb = b._totret;          break;
              default:         va = ''; vb = '';
            }
            if (typeof va === 'string') return dir * va.localeCompare(vb);
            return dir * (va - vb);
          });
          if (!rows.length) return '<tr><td colspan="15" style="text-align:center;padding:40px;color:var(--txt3)">Nessun titolo in portafoglio. Clicca "+ Acquista" per iniziare.<br><small style="color:var(--txt3)">Tasto destro su una riga per le azioni</small></td></tr>';
          return rows.map(i => {
            const isBond = i.asset_type === 'bond';
            const val = i._val, cost = i._cost, pnl = i._pnl, comm = i._comm;
            // Base coerente col numeratore: costo al netto della commissione già inclusa in avg_price
            const costMkt = cost - heldBuyCommission(i);
            const pnlP = costMkt ? (pnl/costMkt)*100 : 0;
            const totret = i._totret, totretPct = i._totretPct;
            const priceDisplay = isBond ? `${(i.avg_price||0).toFixed(4)} %` : fmt.price(i.avg_price);
            const priceUnit    = isBond ? '%' : '€';
            const typeBadge    = isBond
              ? `<span class="badge" style="background:#d29922;color:#fff;font-size:10px;padding:1px 5px;border-radius:4px">OBB</span>`
              : `<span class="badge" style="background:#7c6cff;color:#fff;font-size:10px;padding:1px 5px;border-radius:4px">AZI</span>`;
            const cy  = isBond ? bondCurrentYield(i) : null;
            const ytm = isBond ? bondYTM(i) : null;
            const yieldInfo = isBond && (cy != null || ytm != null)
              ? `<br><small style="color:var(--txt3);font-size:10px" title="CY = cedola netta annua / prezzo attuale &#10;YTM = rendimento netto a scadenza (formula approssimata)">
                  ${cy != null ? `CY ${cy.toFixed(2)}%` : ''}${cy != null && ytm != null ? ' · ' : ''}${ytm != null ? `YTM ${ytm.net.toFixed(2)}% (${ytm.years.toFixed(1)}y)` : ''}
                 </small>` : '';
            const noCouponWarn = bondMissingCouponSchedule(i)
              ? `<br><a href="#" onclick="event.preventDefault();event.stopPropagation();showAddCouponToScheduled(${i.id})"
                    style="font-size:10px;color:var(--expense);font-weight:600" title="Ha una cedola ma nessuna pianificata attiva: clicca per aggiungerla">⏰ Cedola non pianificata</a>`
              : '';
            const couponInfo = isBond && i.coupon_rate
              ? `<br><small style="color:var(--txt3);font-size:10px">Cedola ${i.coupon_rate}% lordo · ${((1-(i.coupon_tax??12.5)/100)*i.coupon_rate).toFixed(3)}% netto</small>${yieldInfo}${noCouponWarn}`
              : '';
            const qtyDisplay = isBond
              ? `<span title="Nominale totale">${fmt.currency(i.quantity)}</span>`
              : i.quantity;
            const scadenzaDisplay = i.maturity_date || '<span style="color:var(--txt3)">—</span>';
            const countryDisplay = i.country
              ? `<span style="font-size:12px">${esc(i.country)}</span>`
              : `<span style="color:var(--txt3)">—</span>`;
            const firstBuyDisplay = i.first_buy_date
              ? `<span style="font-size:12px;white-space:nowrap">${i.first_buy_date}</span>`
              : `<span style="color:var(--txt3)">—</span>`;
            const priceStatus = _portfolioPriceStatus[i.id];
            const statusDot = priceStatus === 'ok'   ? `<span style="color:#3fb950;font-size:12px;margin-left:4px" title="Prezzo aggiornato">●</span>`
                            : priceStatus === 'fail' ? `<span style="color:#e3b341;font-size:12px;margin-left:4px" title="Non trovato online">●</span>`
                            :                         `<span style="color:var(--txt3);font-size:12px;margin-left:4px" title="Non ancora aggiornato">●</span>`;
            return `<tr oncontextmenu="_showPortfolioCtx(${i.id},event)" style="cursor:context-menu" title="Tasto destro per le azioni">
              <td style="white-space:nowrap">${typeBadge}${statusDot}</td>
              <td>${firstBuyDisplay}</td>
              <td class="td-main" style="font-weight:700">${esc(i.ticker)}</td>
              <td>${esc(i.name)}${couponInfo}</td>
              <td>${countryDisplay}</td>
              <td style="font-size:12px;white-space:nowrap">${scadenzaDisplay}</td>
              <td><span style="color:${esc(i.account_color)}">${esc(i.account_icon)}</span> ${esc(i.account_name)}</td>
              <td>${qtyDisplay}</td>
              <td>${priceDisplay}</td>
              <td>
                <div style="display:flex;align-items:center;gap:3px">
                  <input type="text" inputmode="decimal" class="form-control" style="width:75px;padding:2px 6px;font-size:12px"
                    value="${i.current_price||''}"
                    onblur="updateStockPrice(${i.id}, this.value)"
                    onkeydown="if(event.key==='Enter'){this.blur()}"
                    placeholder="—">
                  <span style="font-size:11px;color:var(--txt3)">${priceUnit}</span>
                </div>
              </td>
              <td class="text-right">${fmt.currency(val)}</td>
              <td class="text-right ${pnl>=0?'pnl-positive':'pnl-negative'}" title="Variazione della sola quotazione: prezzo attuale vs prezzo pagato al mercato (esclusi cedole, dividendi, commissioni). Il Rendimento include invece tutto.">${fmt.currency(pnl)}<br><small>${fmt.pct(pnlP)}</small></td>
              <td class="text-right" style="color:var(--txt3);font-size:12px" title="Commissioni ${fmt.currency(i.total_commissions || 0)} · altre spese (Tobin tax…) ${fmt.currency(i.total_other_expenses || 0)}">${comm > 0 ? fmt.currency(comm) : '—'}</td>
              <td class="text-right ${totret>=0?'pnl-positive':'pnl-negative'}" title="Rendimento complessivo, già maturato: valore attuale + vendite + cedole/dividendi − acquisti − commissioni − spese">${fmt.currency(totret)}<br><small>${fmt.pct(totretPct)}</small></td>
              <td class="text-right ${i._nettoCg >= 0 ? 'pnl-positive' : 'pnl-negative'}" style="font-weight:600" title="${esc(_netIfSoldTooltip(i._nis, i.quantity > 0))}">${fmt.currency(i._nettoCg)}<br><small style="font-weight:400">${fmt.pct(i._nis.pct)}</small></td>
            </tr>`;
          }).join('');
        })()}
        </tbody></table>
      </div>
    </div>`}
    </div>`;

  if (investAccounts.length && _portfolioTab === 'portfolio') {
    document.getElementById('btnBuyStock').onclick      = () => showBuyModal(null, investAccounts, accounts).catch(e => toast(e.message,'error'));
    document.getElementById('btnRefreshPrices').onclick = () => refreshPortfolioPrices();
  }
  if (investAccounts.length && _portfolioTab === 'analisi') {
    renderPortfolioAnalisi(items);
  }
  if (_portfolioTab === 'storico') {
    renderPortfolioStorico(items);
  }
  if (investAccounts.length && _portfolioTab === 'proiezione') {
    renderPortfolioProiezione();
  }
}

// Cambia tab del portafoglio e ridisegna.
function _setPortfolioTab(tab) {
  _portfolioTab = tab;
  renderPortfolio();
}

// Filtra lo storico per stato posizione (tutte/attive/chiuse) e ridisegna.
function _setPortStoricoFilter(f) {
  _portStoricoFilter = f;
  renderPortfolioStorico(_portfolioItems);
}

// Espande/comprime i movimenti di una posizione nello Storico.
function _togglePortStorico(id) {
  if (_portStoricoExp.has(id)) _portStoricoExp.delete(id);
  else _portStoricoExp.add(id);
  renderPortfolioStorico(_portfolioItems);
}

// Tab "Storico": per ogni posizione mostra l'elenco espandibile dei movimenti (buy/sell/cedole/spese).
async function renderPortfolioStorico(items) {
  const container = document.getElementById('pgPortfolioStorico');
  if (!container) return;
  container.innerHTML = `<div style="text-align:center;padding:32px;color:var(--txt3)">⏳ Caricamento…</div>`;

  const filtered = _portStoricoFilter === 'active' ? items.filter(i => i.quantity > 0)
                 : _portStoricoFilter === 'closed'  ? items.filter(i => !(i.quantity > 0))
                 : items;

  const txResults = await Promise.all(filtered.map(i => api.getPortfolioTransactions(i.id)));
  const withTxs   = filtered.map((item, idx) => ({ item, txs: txResults[idx] })).filter(x => x.txs.length > 0);

  const toolbar = `
    <div style="display:flex;align-items:center;gap:6px;margin-bottom:10px">
      <div class="theme-toggle-group" style="margin:0">
        <button class="btn theme-btn ${_portStoricoFilter==='all'    ?'theme-btn-active':''}" onclick="_setPortStoricoFilter('all')">Tutti</button>
        <button class="btn theme-btn ${_portStoricoFilter==='active' ?'theme-btn-active':''}" onclick="_setPortStoricoFilter('active')">Attivi</button>
        <button class="btn theme-btn ${_portStoricoFilter==='closed' ?'theme-btn-active':''}" onclick="_setPortStoricoFilter('closed')">Chiusi</button>
      </div>
    </div>`;

  if (!withTxs.length) {
    container.innerHTML = toolbar + `<div class="empty-state"><div class="empty-icon">📋</div><p>Nessuno storico disponibile.</p></div>`;
    return;
  }

  // Le righe 'gain' portano l'importo col segno (price negativo = minusvalenza), quindi la
  // stessa riga si presenta in due modi: la chiave gainPos/gainNeg le tiene distinte senza
  // duplicare il rendering. 'tax' è l'imposta trattenuta alla vendita.
  const TYPE_LABEL = { buy:'Acquisto', sell:'Vendita', coupon:'Cedola', dividend:'Dividendo', expense:'Spesa',
                       gainPos:'Plusvalenza', gainNeg:'Minusvalenza', tax:'Imposta' };
  const TYPE_COLOR = { buy:'var(--expense)', sell:'var(--income)', coupon:'var(--income)', dividend:'var(--income)', expense:'var(--expense)',
                       gainPos:'var(--income)', gainNeg:'var(--expense)', tax:'var(--expense)' };
  const TYPE_SIGN  = { buy:'-', sell:'+', coupon:'+', dividend:'+', expense:'-',
                       gainPos:'+', gainNeg:'-', tax:'-' };
  const rowKind    = t => t.type === 'gain' ? (t.price >= 0 ? 'gainPos' : 'gainNeg') : t.type;
  // Note con cui il backend marca le righe expense di commissione (Database.buyStock/sellStock).
  const IS_COMMISSION_NOTE = n => n === 'Commissione' || n === 'Commissione acquisto';
  // Idem per il rateo lordo di un acquisto obbligazionario (Database.buyStock): non è una spesa
  // vera, torna con la prima cedola, quindi si esclude da totExpense come la commissione.
  const IS_ACCRUED_NOTE = n => n === 'Rateo acquisto';

  let grandBuy = 0, grandSell = 0, grandCoupon = 0, grandDividend = 0, grandExpense = 0, grandSellComm = 0;

  const cards = withTxs.map(({ item, txs }) => {
    // Convenzione percentage: bond price stored come % (99.5 = 99.5%), cash = qty*price/100.
    // Equity: cash = qty*price.
    const isB = item.asset_type === 'bond';
    // Il rateo (solo bond) esce davvero dal conto liquidità insieme al capitale e alla
    // commissione (vedi buyStock): entra quindi nel totale della riga come loro, pur restando
    // fuori dal prezzo di carico. Rientra con la cedola successiva (totCoupon).
    const buyValue  = t => (isB ? t.quantity * t.price / 100 : t.quantity * t.price) + (t.commission || 0) + (t.accrued_interest || 0);
    const sellValue = t => (isB ? t.quantity * t.price / 100 : t.quantity * t.price);
    const totBuy     = txs.filter(t=>t.type==='buy').reduce((s,t)=>s+buyValue(t), 0);
    const totSell    = txs.filter(t=>t.type==='sell').reduce((s,t)=>s+sellValue(t), 0);
    const totCoupon  = txs.filter(t=>t.type==='coupon').reduce((s,t)=>s+t.price, 0);
    const totDividend= txs.filter(t=>t.type==='dividend').reduce((s,t)=>s+t.price, 0);
    // Le commissioni d'acquisto e il rateo sono già inclusi in totBuy (buyValue li somma):
    // vanno esclusi da totExpense per non contarli due volte. Stessa esclusione del SQL
    // di total_other_expenses in Database.java (getPortfolio).
    const totExpense = txs.filter(t=>t.type==='expense' && !IS_COMMISSION_NOTE(t.notes) && !IS_ACCRUED_NOTE(t.notes)).reduce((s,t)=>s+t.price, 0);
    const totSellComm= txs.filter(t=>t.type==='expense' && t.notes==='Commissione').reduce((s,t)=>s+t.price, 0);
    grandBuy += totBuy; grandSell += totSell; grandCoupon += totCoupon; grandDividend += totDividend;
    grandExpense += totExpense; grandSellComm += totSellComm;

    const collapsed = !_portStoricoExp.has(item.id);
    // totBuy include già le commissioni d'acquisto; quelle di vendita si sottraggono a parte.
    const net = totSell + totCoupon + totDividend - totBuy - totExpense - totSellComm;

    const chips = [
      totBuy      > 0 ? `<span class="r-chip" style="color:var(--expense)">Acq. ${fmt.currency(totBuy)}</span>`     : '',
      totSell     > 0 ? `<span class="r-chip" style="color:var(--income)">Vend. ${fmt.currency(totSell)}</span>`    : '',
      totCoupon   > 0 ? `<span class="r-chip" style="color:var(--income)">Ced. ${fmt.currency(totCoupon)}</span>`   : '',
      totDividend > 0 ? `<span class="r-chip" style="color:var(--income)">Div. ${fmt.currency(totDividend)}</span>` : '',
      (totExpense + totSellComm) > 0 ? `<span class="r-chip" style="color:var(--expense)">Sp. ${fmt.currency(totExpense + totSellComm)}</span>`  : '',
      `<span class="r-chip" style="font-weight:600;color:${net>=0?'var(--income)':'var(--expense)'}">Netto ${net>=0?'+':''}${fmt.currency(net)}</span>`,
    ].filter(Boolean).join('');

    const isBond = item.asset_type === 'bond';
    const rows = sortPortfolioTxsChrono(txs).map(t => {
      const isValued = t.type === 'buy' || t.type === 'sell';
      const commPart = (t.type === 'buy' && t.commission > 0) ? t.commission : 0;
      const accruedPart = (t.type === 'buy' && t.accrued_interest > 0) ? t.accrued_interest : 0;
      const principal = isValued ? (isBond ? t.quantity * t.price / 100 : t.quantity * t.price) : t.price;
      const total = principal + commPart + accruedPart;
      const priceDisplay = !isValued ? '—'
        : isBond ? `${t.price.toFixed(4)} %`
        : `${t.price.toFixed(4)} €`;
      const kind = rowKind(t);
      const typeLabel = t.type === 'expense' && IS_COMMISSION_NOTE(t.notes)
        ? `<span style="color:${TYPE_COLOR.expense};font-weight:600">Commissione</span>`
        : t.type === 'expense' && IS_ACCRUED_NOTE(t.notes)
        ? `<span style="color:${TYPE_COLOR.expense};font-weight:600">Rateo</span>`
        : `<span style="color:${TYPE_COLOR[kind]||'var(--txt)'};font-weight:600">${TYPE_LABEL[kind]||t.type}</span>`;
      const noteText = (t.notes && !IS_COMMISSION_NOTE(t.notes) && !IS_ACCRUED_NOTE(t.notes)) ? esc(t.notes) : '';
      const extraNotes = [
        commPart    > 0 ? `+ comm. ${fmt.currency(commPart)}`    : '',
        accruedPart > 0 ? `+ rateo ${fmt.currency(accruedPart)}` : '',
      ].filter(Boolean).join(' ');
      const commNote = extraNotes ? `<small style="color:var(--txt3)">${extraNotes}</small>` : '';
      return `<tr>
        <td style="width:110px">${fmt.date(t.date)}</td>
        <td style="width:130px">${typeLabel}</td>
        <td style="width:100px;text-align:right">${isValued ? t.quantity : '—'}</td>
        <td style="width:160px;text-align:right">${priceDisplay}</td>
        <td style="width:160px;text-align:right;color:${TYPE_COLOR[kind]||'var(--txt)'}">${TYPE_SIGN[kind]||''}${fmt.currency(Math.abs(total))}${commNote ? '<br>' + commNote : ''}</td>
        <td>${noteText}</td>
        <td style="width:36px;text-align:center">
          ${t.parent_pt_id
            ? `<span style="color:var(--txt3);font-size:11px" title="Generata dall'operazione qui sopra: si annulla insieme a quella">↳</span>`
            : `<button class="btn btn-ghost" style="padding:2px 6px;font-size:11px;color:var(--txt3)"
                  onclick="deletePortfolioTransactionConfirm(${t.id},'${t.type}',${item.id})"
                  title="Annulla operazione">✕</button>`}
        </td>
      </tr>`;
    }).join('');

    return `
      <div class="card" style="margin-bottom:4px;${collapsed?'padding:6px 12px':''}">
        <div class="port-storico-row${collapsed?' port-storico-collapsed':''}" style="display:flex;align-items:center;gap:8px;cursor:pointer;user-select:none"
             onclick="_togglePortStorico(${item.id})">
          <span style="font-size:10px;color:var(--txt3);flex-shrink:0">${collapsed?'▶':'▼'}</span>
          <span style="font-weight:700;font-size:var(--fs-md,12px)">${esc(item.ticker)}</span>
          <span style="color:var(--txt2);font-size:var(--fs-md,12px)">${esc(item.name)}</span>
          <div style="display:flex;flex-wrap:wrap;gap:4px;margin-left:auto">${chips}</div>
          <!-- Unico punto da cui registrare l'imposta su un titolo VENDUTO: il menu contestuale
               vive nella tab Portafoglio, che le posizioni chiuse non le mostra nemmeno. E il
               capital gain arriva quasi sempre a posizione già chiusa. -->
          <button class="btn btn-ghost btn-xs" style="flex-shrink:0"
                  onclick="event.stopPropagation();showTaxModal(${item.id})"
                  title="Registra l'imposta sul capital gain addebitata dalla banca">🧾</button>
        </div>
        ${collapsed ? '' : `
        <div class="table-wrap" style="margin-top:10px">
          <table style="table-layout:fixed;width:100%"><thead><tr>
            <th style="width:110px">Data</th>
            <th style="width:130px">Tipo</th>
            <th style="width:100px;text-align:right">Qtà</th>
            <th style="width:160px;text-align:right">Prezzo</th>
            <th style="width:160px;text-align:right">Totale</th>
            <th>Note</th>
            <th style="width:36px"></th>
          </tr></thead><tbody>${rows}</tbody></table>
        </div>`}
      </div>`;
  });

  // grandBuy include già le commissioni d'acquisto; quelle di vendita si sommano alle spese.
  const grandExpTot = grandExpense + grandSellComm;
  const grandNet = grandSell + grandCoupon + grandDividend - grandBuy - grandExpTot;
  const showExp  = grandExpTot > 0;
  const showDiv  = grandDividend > 0;
  const showCoup = grandCoupon > 0;

  container.innerHTML = toolbar + cards.join('') + `
    <div class="card" style="margin-top:4px">
      <div style="font-weight:700;margin-bottom:10px">Totale complessivo</div>
      <div class="table-wrap">
        <table><thead><tr>
          <th class="text-right">Acquisti</th>
          <th class="text-right">Vendite</th>
          ${showCoup ? '<th class="text-right">Cedole</th>' : ''}
          ${showDiv  ? '<th class="text-right">Dividendi</th>' : ''}
          ${showExp ? '<th class="text-right">Spese</th>' : ''}
          <th class="text-right">Netto</th>
        </tr></thead><tbody><tr>
          <td class="text-right amount-expense">-${fmt.currency(grandBuy)}</td>
          <td class="text-right amount-income">+${fmt.currency(grandSell)}</td>
          ${showCoup ? `<td class="text-right amount-income">+${fmt.currency(grandCoupon)}</td>` : ''}
          ${showDiv  ? `<td class="text-right amount-income">+${fmt.currency(grandDividend)}</td>` : ''}
          ${showExp ? `<td class="text-right amount-expense">-${fmt.currency(grandExpTot)}</td>` : ''}
          <td class="text-right" style="font-weight:700;color:${grandNet>=0?'var(--income)':'var(--expense)'}">
            ${grandNet>=0?'+':''}${fmt.currency(grandNet)}
          </td>
        </tr></tbody></table>
      </div>
    </div>`;
}

// Tab "Analisi": instrada verso l'analisi azioni e/o obbligazioni in base alle posizioni presenti.
function renderPortfolioAnalisi(items) {
  const container = document.getElementById('pgPortfolioAnalisi');
  if (!container) return;

  const today     = new Date();
  const todayYear = today.getFullYear();

  const equities = items.filter(i => (i.asset_type || 'equity') === 'equity' && i.quantity > 0);
  const bonds    = items.filter(i => i.asset_type === 'bond' && i.quantity > 0);

  if (!equities.length && !bonds.length) {
    container.innerHTML = '<div class="card" style="padding:32px;text-align:center;color:var(--txt3)">Nessun titolo attivo in portafoglio.</div>';
    return;
  }

  // Render dinamico: prima equity (se presente), poi bond (se presente)
  let html = '';
  if (equities.length) html += `<div id="eqAnalisiSection"></div>`;
  if (bonds.length)    html += `<div id="bondAnalisiSection" style="${equities.length?'margin-top:24px':''}"></div>`;
  container.innerHTML = html;

  if (equities.length) renderEquityAnalisi(equities);
  if (!bonds.length) return;
  // Esegui il rendering bond dentro la propria sezione
  const bondContainer = document.getElementById('bondAnalisiSection');
  renderBondAnalisi(bonds, bondContainer, today, todayYear);
}

// ── Equity analytics ────────────────────────────────────────────────────────
// Analisi azioni: tabella/metriche per le posizioni equity (valore, P&L, total return).
function renderEquityAnalisi(equities) {
  const container = document.getElementById('eqAnalisiSection');
  if (!container) return;

  const palette = [
    '#58a6ff','#3fb950','#f85149','#d29922','#a371f7','#f0883e','#00d4aa','#ec4899',
    '#06b6d4','#84cc16','#6366f1','#fb7185','#22d3ee','#a3e635','#e879f9'
  ];

  // Allocation per posizione (valore attuale)
  const withVal = equities.map(i => ({
    ticker: i.ticker, name: i.name, account: i.account_name,
    val: portfolioItemValue(i, false),
    cost: portfolioItemValue(i, true),
    tr:   positionTotalReturn(i),
  }));
  const totalVal = withVal.reduce((s, x) => s + x.val, 0);

  // Top 10 + "Altri"
  const sortedByVal = [...withVal].sort((a, b) => b.val - a.val);
  const top10 = sortedByVal.slice(0, 10);
  const rest  = sortedByVal.slice(10);
  const restVal = rest.reduce((s, x) => s + x.val, 0);
  // In legenda il nome del titolo, non il codice: "Fincantieri" si riconosce a colpo
  // d'occhio, "IT0005599938" no. Il ticker resta nel tooltip (vedi allocTickers).
  const allocLabels  = [...top10.map(x => x.name || x.ticker), ...(rest.length ? ['Altri'] : [])];
  const allocTickers = [...top10.map(x => x.ticker),           ...(rest.length ? [''] : [])];
  const allocData    = [...top10.map(x => x.val),              ...(rest.length ? [restVal] : [])];
  const allocColors = allocLabels.map((_, i) => palette[i % palette.length]);

  // Allocazione per conto investimento
  const byAcct = {};
  withVal.forEach(x => { byAcct[x.account] = (byAcct[x.account] || 0) + x.val; });
  const acctLabels = Object.keys(byAcct);
  const acctData   = acctLabels.map(k => byAcct[k]);
  const acctColors = acctLabels.map((_, i) => palette[i % palette.length]);

  // Posizioni ordinate per rendimento % (cost=0 → % a 0 per evitare NaN)
  const ranked = withVal.map(x => ({
    ...x, retPct: x.cost > 0 ? x.tr.pct : 0, retEur: x.tr.totalReturn
  })).sort((a, b) => b.retPct - a.retPct);

  // Layout adattivo: con poche posizioni/conti i donut sono cerchi pieni inutili e lo split
  // Top/Peggiori mostrerebbe le stesse righe. Mostriamo quegli elementi solo quando hanno senso.
  const nPos = withVal.length;
  const showTitoloDonut = nPos >= 2;
  const showAcctDonut   = acctLabels.length >= 2;
  const splitPerf       = nPos >= 8;   // Top/Peggiori separati solo per portafogli ampi

  // Riga e tabella posizioni (con colonna allocazione % sul totale azionario)
  const posRow = x => `<tr style="border-bottom:1px solid var(--border)">
    <td style="padding:5px 6px"><strong>${esc(x.ticker)}</strong><br><small style="color:var(--txt3)">${esc(x.name)}</small></td>
    <td style="padding:5px 6px;text-align:right;color:${x.retEur>=0?'var(--income)':'var(--expense)'}">${fmt.currency(x.retEur)}</td>
    <td style="padding:5px 6px;text-align:right;color:${x.retPct>=0?'var(--income)':'var(--expense)'};font-weight:600">${fmt.pct(x.retPct)}</td>
    <td style="padding:5px 6px;text-align:right;color:var(--txt3)">${fmt.currency(x.val)}</td>
    <td style="padding:5px 6px;text-align:right;color:var(--txt3)">${totalVal>0?(x.val/totalVal*100).toFixed(1):'0.0'}%</td>
  </tr>`;
  const perfTable = rows => `<table style="width:100%;font-size:12px;border-collapse:collapse">
    <thead><tr style="color:var(--txt3);border-bottom:1px solid var(--border)">
      <th style="text-align:left;padding:4px 6px">Ticker</th>
      <th style="text-align:right;padding:4px 6px">Rendimento</th>
      <th style="text-align:right;padding:4px 6px">%</th>
      <th style="text-align:right;padding:4px 6px">Valore</th>
      <th style="text-align:right;padding:4px 6px">Alloc.</th>
    </tr></thead><tbody>${rows.map(posRow).join('')}</tbody></table>`;

  // Donut solo dove utili
  const donutCards = [];
  if (showTitoloDonut) donutCards.push(`<div class="card" style="padding:16px"><div style="font-weight:600;margin-bottom:12px">Allocazione per titolo</div><canvas id="eqAllocChart" style="max-height:260px"></canvas></div>`);
  if (showAcctDonut)   donutCards.push(`<div class="card" style="padding:16px"><div style="font-weight:600;margin-bottom:12px">Allocazione per conto</div><canvas id="eqAcctChart" style="max-height:260px"></canvas></div>`);
  const donutsHtml = donutCards.length
    ? `<div style="display:grid;grid-template-columns:repeat(${donutCards.length},1fr);gap:16px">${donutCards.join('')}</div>`
    : '';

  // Performance: split Top/Peggiori per portafogli ampi, altrimenti una sola tabella "Posizioni"
  const mt = donutsHtml ? 'margin-top:16px' : '';
  let perfHtml;
  if (splitPerf) {
    perfHtml = `<div style="display:grid;grid-template-columns:1fr 1fr;gap:16px;${mt}">
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:10px;color:var(--income)">▲ Top performer (Rendimento %)</div>
        ${perfTable(ranked.slice(0, 5))}
      </div>
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:10px;color:var(--expense)">▼ Peggiori (Rendimento %)</div>
        ${perfTable(ranked.slice(-5).reverse())}
      </div>
    </div>`;
  } else {
    perfHtml = `<div class="card" style="padding:16px;${mt}">
      <div style="font-weight:600;margin-bottom:10px">Posizioni azionarie</div>
      ${ranked.length ? perfTable(ranked) : '<div style="color:var(--txt3);font-size:12px">Nessuna posizione</div>'}
    </div>`;
  }

  container.innerHTML = `
    <div style="font-size:13px;font-weight:700;color:var(--txt2);margin-bottom:10px;letter-spacing:.3px">📈 AZIONARIO</div>
    ${donutsHtml}${perfHtml}`;

  const txtColor = getComputedStyle(document.documentElement).getPropertyValue('--txt').trim() || '#ccc';
  const donutOpts = extra => ({
    responsive: true,
    plugins: {
      legend: { position: 'bottom', labels: { color: txtColor, font: { size: 11 }, padding: 8 } },
      tooltip: { callbacks: {
        label: ctx => ` ${ctx.label}: ${fmt.currency(ctx.parsed)} (${(ctx.parsed/totalVal*100).toFixed(1)}%)`,
        ...extra
      } }
    }
  });

  if (showTitoloDonut) new Chart(document.getElementById('eqAllocChart'), {
    type: 'doughnut',
    data: { labels: allocLabels, datasets: [{ data: allocData, backgroundColor: allocColors, borderWidth: 1 }] },
    options: donutOpts({
      // Il codice ISIN/ticker non e' piu' in legenda: lo si ritrova qui sotto al nome.
      afterLabel: ctx => allocTickers[ctx.dataIndex] ? ` ${allocTickers[ctx.dataIndex]}` : '',
      footer: () => [`Totale: ${fmt.currency(totalVal)}`]
    })
  });

  if (showAcctDonut) new Chart(document.getElementById('eqAcctChart'), {
    type: 'doughnut',
    data: { labels: acctLabels, datasets: [{ data: acctData, backgroundColor: acctColors, borderWidth: 1 }] },
    options: donutOpts()
  });
}

// ── Bond analytics ──────────────────────────────────────────────────────────
// Analisi obbligazioni: metriche specifiche bond (current yield, YTM, scadenze, cedole annue).
function renderBondAnalisi(bonds, container, today, todayYear) {
  container.innerHTML = `<div style="font-size:13px;font-weight:700;color:var(--txt2);margin-bottom:10px;letter-spacing:.3px">📄 OBBLIGAZIONARIO</div><div id="bondCharts"></div>`;
  const inner = container.querySelector('#bondCharts');

  // Usa il campo country se presente, normalizzato (trim + title case), altrimenti "Sconosciuto"
  const normCountry = s => s.trim().toLowerCase().replace(/\b\w/g, c => c.toUpperCase());
  const bondCountry = b => (b.country && b.country.trim()) ? normCountry(b.country) : 'Sconosciuto';

  const palette = [
    '#e05252','#52aee0','#52c47d','#e0c952','#b352e0',
    '#e07852','#52d4c4','#8fe052','#e052b3','#52b8e0',
    '#e0a352','#7d88e0','#c4e052','#e05290','#52e0d4'
  ];

  const countries = [...new Set(bonds.map(bondCountry))];
  const countryColor = Object.fromEntries(countries.map((c,i) => [c, palette[i % palette.length]]));

  // ── Chart 1: Esposizione per Paese ────────────────────────────────────
  const byCountry = {};
  bonds.forEach(b => {
    const c = bondCountry(b);
    byCountry[c] = (byCountry[c] || 0) + b.quantity;
  });
  const c1Sorted = Object.entries(byCountry).sort((a, b) => b[1] - a[1]);
  const c1Labels = c1Sorted.map(([c]) => c);
  const c1Data   = c1Sorted.map(([, v]) => v);
  const c1Colors = c1Labels.map(c => countryColor[c] || palette[0]);
  const c1Total  = c1Data.reduce((a,b) => a+b, 0);

  // ── Chart 2: Ripartizione per durata (stacked per Paese) ─────────────
  // Una colonna per anno fino alla scadenza più lontana (min. 0..6), più "Scaduto / N.D." in coda.
  // Niente tetto fisso: con un Math.min(6, …) un titolo a 11 anni finiva nella colonna "6 anni".
  const yearsLeftOf = b => b.maturity_date
    ? (new Date(b.maturity_date) - today) / (365.25 * 24 * 3600 * 1000) : null;
  const maxDurYear = Math.max(6, ...bonds.map(yearsLeftOf).filter(y => y != null && y >= 0).map(Math.floor));
  const durLabels = [...Array.from({length: maxDurYear + 1}, (_, i) => i === 1 ? '1 anno' : `${i} anni`), 'Scaduto / N.D.'];
  const ndIdx = durLabels.length - 1;
  const durData = {};
  countries.forEach(c => { durData[c] = new Array(durLabels.length).fill(0); });
  bonds.forEach(b => {
    const c = bondCountry(b);
    const yearsLeft = yearsLeftOf(b);
    const idx = (yearsLeft != null && yearsLeft >= 0) ? Math.floor(yearsLeft) : ndIdx;
    if (durData[c]) durData[c][idx] += b.quantity;
  });

  // ── Chart 3: Ladder cumulativa ────────────────────────────────────────
  const byYear = {};
  bonds.forEach(b => {
    if (!b.maturity_date) return;
    const y = new Date(b.maturity_date).getFullYear();
    byYear[y] = (byYear[y] || 0) + b.quantity;
  });
  const maxYear = Object.keys(byYear).length ? Math.max(...Object.keys(byYear).map(Number)) : todayYear + 1;
  const allYears = [];
  for (let y = todayYear; y <= maxYear; y++) allYears.push(y);
  let cumul = 0;
  const ladderData = allYears.map(y => { cumul += (byYear[y] || 0); return cumul; });
  // Nominale in scadenza per anno (per tooltip)
  const ladderDeltaByYear = allYears.map(y => byYear[y] || 0);

  // ── Calendario cedole (base dei chart 4 e 5) ──────────────────────────
  // Le cedole cadono nel mese di scadenza e, a ritroso, ogni 12/freq mesi. Nell'anno di scadenza
  // si incassano solo quelle fino al mese del rimborso: una trimestrale che scade a marzo lì ne
  // paga una, non quattro. paysIn(anno, mese) è l'unico punto che lo decide, per entrambi i grafici.
  const freqMap = { annual:1, semiannual:2, quarterly:4, monthly:12 };
  const couponBonds = bonds.filter(b => b.coupon_rate > 0);
  const couponPlan = couponBonds.map(b => {
    const freq     = freqMap[b.coupon_frequency] || 2;
    const matMonth = b.maturity_date ? new Date(b.maturity_date).getMonth() + 1 : 6;
    const matYear  = b.maturity_date ? new Date(b.maturity_date).getFullYear() : 9999;
    const interval = 12 / freq;
    const payMonths = new Set();
    for (let i = 0; i < freq; i++) {
      const m = ((matMonth - 1 - Math.round(i * interval)) % 12 + 12) % 12 + 1;
      payMonths.add(m);
    }
    // ?? e non ||: un'aliquota 0 è un valore vero, non "non impostata" (come nel resto del file)
    const netPerPay = b.quantity * (b.coupon_rate / 100) * (1 - (b.coupon_tax ?? 12.5) / 100) / freq;
    const paysIn = (y, m) => payMonths.has(m) && (y < matYear || (y === matYear && m <= matMonth));
    return { ticker: b.ticker, netPerPay, paysIn };
  });

  // ── Chart 4: Cedole per mese ──────────────────────────────────────────
  // Somma per ticker (+=): due posizioni con lo stesso ISIN su conti diversi non si sovrascrivono.
  const months  = Array.from({length:12}, (_,i) => `${todayYear}-${String(i+1).padStart(2,'0')}`);
  const couponMonthData = {};
  couponPlan.forEach(p => {
    const data = couponMonthData[p.ticker] ||= new Array(12).fill(0);
    for (let m = 1; m <= 12; m++) if (p.paysIn(todayYear, m)) data[m - 1] += p.netPerPay;
  });

  // ── Chart 5: Cedole annue ─────────────────────────────────────────────
  const couponYears = allYears.length >= 2 ? allYears : [todayYear, todayYear + 1];
  const couponYearData = {};
  couponPlan.forEach(p => {
    const data = couponYearData[p.ticker] ||= new Array(couponYears.length).fill(0);
    couponYears.forEach((y, i) => {
      for (let m = 1; m <= 12; m++) if (p.paysIn(y, m)) data[i] += p.netPerPay;
    });
  });

  // ── HTML ───────────────────────────────────────────────────────────────
  inner.innerHTML = `
    <div style="display:grid;grid-template-columns:1fr 1fr;gap:16px">
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:12px">Esposizione per Paese</div>
        <canvas id="chAnPaese" style="max-height:340px"></canvas>
      </div>
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:12px">Ripartizione per durata (stacked per Paese)</div>
        <canvas id="chAnDurata" style="max-height:340px"></canvas>
      </div>
    </div>
    <div style="display:grid;grid-template-columns:2fr 3fr;gap:16px;margin-top:16px">
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:12px">Ladder cumulativa (per anno)</div>
        <canvas id="chAnLadder" style="max-height:320px"></canvas>
      </div>
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:12px">Incasso cedole per mese (stacked per ISIN)</div>
        <canvas id="chAnCedoleMese" style="max-height:320px"></canvas>
      </div>
    </div>
    <div style="margin-top:16px">
      <div class="card" style="padding:16px">
        <div style="font-weight:600;margin-bottom:12px">Cedole annue</div>
        <canvas id="chAnCedoleAnno" style="max-height:320px"></canvas>
      </div>
    </div>`;

  const txtColor    = getComputedStyle(document.documentElement).getPropertyValue('--txt').trim() || '#ccc';
  const txt2Color   = getComputedStyle(document.documentElement).getPropertyValue('--txt2').trim() || '#aaa';
  const borderColor = getComputedStyle(document.documentElement).getPropertyValue('--border').trim() || '#333';
  const SEP         = '─'.repeat(22);

  // Plugin inline per data labels (donut → %, bar → valore, line → valore sopra punto)
  let _pdlSeq = 0;
  const makeDataLabels = () => ({
    id: '_pdl_' + (++_pdlSeq),
    afterDatasetsDraw(chart) {
      const ctx  = chart.ctx;
      const type = chart.config.type;
      chart.data.datasets.forEach((ds, di) => {
        const meta = chart.getDatasetMeta(di);
        if (meta.hidden) return;
        meta.data.forEach((el, idx) => {
          const val = ds.data[idx];
          if (!val || val === 0) return;
          // Linea (ladder): etichetta solo dove il valore cambia, sui tratti piatti si sovrapponevano
          if (type === 'line' && idx > 0 && ds.data[idx - 1] === val) return;
          ctx.save();
          ctx.textAlign = 'center';
          if (type === 'doughnut') {
            const total = chart.data.datasets[0].data.reduce((a, b) => a + b, 0);
            const mid   = (el.startAngle + el.endAngle) / 2;
            const r     = (el.innerRadius + el.outerRadius) / 2;
            if ((el.endAngle - el.startAngle) * r < 28) { ctx.restore(); return; }
            ctx.font = 'bold 10px Segoe UI,sans-serif';
            ctx.textBaseline = 'middle';
            ctx.fillStyle = '#fff';
            ctx.shadowColor = 'rgba(0,0,0,.55)';
            ctx.shadowBlur  = 3;
            ctx.fillText(((val / total) * 100).toFixed(1) + '%',
              el.x + r * Math.cos(mid), el.y + r * Math.sin(mid));
          } else if (type === 'bar') {
            const segH = Math.abs(el.base - el.y);
            if (segH < 14) { ctx.restore(); return; }
            ctx.font = 'bold 9px Segoe UI,sans-serif';
            ctx.textBaseline = 'middle';
            const text = fmt.currency(val);
            if (ctx.measureText(text).width > Math.abs(el.width) - 6) { ctx.restore(); return; }
            ctx.fillStyle = '#fff';
            ctx.shadowColor = 'rgba(0,0,0,.55)';
            ctx.shadowBlur  = 3;
            ctx.fillText(text, el.x, (el.y + el.base) / 2);
          } else if (type === 'line') {
            ctx.font = 'bold 9px Segoe UI,sans-serif';
            ctx.textBaseline = 'bottom';
            ctx.fillStyle = txt2Color;
            ctx.shadowColor = 'rgba(0,0,0,.3)';
            ctx.shadowBlur  = 2;
            ctx.fillText(fmt.currency(val), el.x, el.y - 5);
          }
          ctx.restore();
        });
      });
    }
  });

  const axisOpts = (stacked = false) => ({
    x: { stacked, ticks: { color: txt2Color, maxRotation: 45 }, grid: { color: borderColor } },
    y: { stacked, ticks: { color: txt2Color, callback: v => fmt.currency(v) }, grid: { color: borderColor } }
  });

  // Tooltip helper per stacked bar / line: totale IN CIMA, poi lista valori
  const stackedTooltip = (extraFooter) => ({
    mode: 'index',
    intersect: false,
    callbacks: {
      beforeBody: items => {
        const visible = items.filter(i => i.parsed.y !== 0);
        if (!visible.length) return [];
        const total = visible.reduce((s,i) => s + i.parsed.y, 0);
        const lines = [`Totale: ${fmt.currency(total)}`, SEP];
        if (extraFooter) lines.push(...extraFooter(items));
        return lines;
      },
      label: ctx => ctx.parsed.y !== 0 ? ` ${ctx.dataset.label}: ${fmt.currency(ctx.parsed.y)}` : null,
    }
  });

  // Chart 1: Donut — vignetta con tutti i valori + totale
  new Chart(document.getElementById('chAnPaese'), {
    type: 'doughnut',
    plugins: [makeDataLabels()],
    data: { labels: c1Labels, datasets: [{ data: c1Data, backgroundColor: c1Colors, borderWidth: 1 }] },
    options: {
      responsive: true,
      plugins: {
        legend: { position: 'bottom', labels: { color: txtColor, font: { size: 11 }, padding: 8 } },
        tooltip: {
          callbacks: {
            label:     ctx => ` ${ctx.label}: ${fmt.currency(ctx.parsed)} (${((ctx.parsed/c1Total)*100).toFixed(1)}%)`,
            afterBody: () => [SEP],
            footer:    ()  => [`Totale: ${fmt.currency(c1Total)}`]
          }
        }
      }
    }
  });

  // Chart 2: Stacked bar – durata
  new Chart(document.getElementById('chAnDurata'), {
    type: 'bar',
    plugins: [makeDataLabels()],
    data: {
      labels: durLabels,
      datasets: countries.map(c => ({ label: c, data: durData[c], backgroundColor: countryColor[c], stack: 'st' }))
    },
    options: {
      responsive: true,
      interaction: { mode: 'index', intersect: false },
      plugins: {
        legend: { labels: { color: txtColor, font: { size: 11 } } },
        tooltip: stackedTooltip()
      },
      scales: axisOpts(true)
    }
  });

  // Chart 3: Ladder cumulativa
  new Chart(document.getElementById('chAnLadder'), {
    type: 'line',
    plugins: [makeDataLabels()],
    data: {
      labels: allYears,
      datasets: [{ label: 'Nominale cumulativo', data: ladderData, borderColor: '#7c6cff',
        backgroundColor: 'rgba(124,124,255,0.15)', fill: true, tension: 0.3, pointRadius: 5,
        // monotone: una cumulata non scende mai, la spline libera invece "sforava" sopra i
        // tratti piatti (es. 2032→2033) disegnando un calo che non esiste
        cubicInterpolationMode: 'monotone' }]
    },
    options: {
      responsive: true,
      layout: { padding: { right: 36 } },   // spazio per l'etichetta dell'ultimo punto (era tagliata)
      interaction: { mode: 'index', intersect: false },
      plugins: {
        legend: { display: false },
        tooltip: {
          callbacks: {
            label:  ctx => ` Cumulativo: ${fmt.currency(ctx.parsed.y)}`,
            footer: items => {
              const idx   = items[0]?.dataIndex ?? -1;
              const delta = idx >= 0 ? ladderDeltaByYear[idx] : 0;
              return delta > 0 ? [SEP, `In scadenza: ${fmt.currency(delta)}`] : [];
            }
          }
        }
      },
      scales: axisOpts()
    }
  });

  // Chart 4: Cedole per mese
  const tkList = Object.keys(couponMonthData);
  new Chart(document.getElementById('chAnCedoleMese'), {
    type: 'bar',
    plugins: [makeDataLabels()],
    data: {
      labels: months,
      datasets: tkList.map((tk, i) => ({ label: tk, data: couponMonthData[tk], backgroundColor: palette[i % palette.length], stack: 'st' }))
    },
    options: {
      responsive: true,
      interaction: { mode: 'index', intersect: false },
      plugins: {
        legend: { labels: { color: txtColor, font: { size: 10 } } },
        tooltip: stackedTooltip()
      },
      scales: axisOpts(true)
    }
  });

  // Chart 5: Cedole annue
  const tkYList = Object.keys(couponYearData);
  new Chart(document.getElementById('chAnCedoleAnno'), {
    type: 'bar',
    plugins: [makeDataLabels()],
    data: {
      labels: couponYears,
      datasets: tkYList.map((tk, i) => ({ label: tk, data: couponYearData[tk], backgroundColor: palette[i % palette.length], stack: 'st' }))
    },
    options: {
      responsive: true,
      interaction: { mode: 'index', intersect: false },
      plugins: {
        legend: { labels: { color: txtColor, font: { size: 10 } } },
        tooltip: stackedTooltip()
      },
      scales: axisOpts(true)
    }
  });
}

// Modale acquisto titolo: ticker, nome, tipo (equity/bond + campi cedola/scadenza), quantità,
// prezzo, commissioni e conto sorgente. portfolioId valorizzato → acquisto su posizione esistente.
async function showBuyModal(portfolioId, investAccounts, allAccounts) {
  if (!investAccounts || !allAccounts) {
    const accounts = await api.getAccounts();
    investAccounts = accounts.filter(a => a.type === 'investment' && !a.is_closed);
    allAccounts = accounts;
  }
  const regularAccounts = allAccounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const today = _todayStr();

  // If buying more of existing position, pre-fill ticker/name
  let prefillTicker = '', prefillName = '', prefillAccountId = '', prefillCountry = '';
  let prefillAssetType = 'equity', prefillFaceValue = 1;
  let prefillMaturity = '', prefillCouponRate = '', prefillCouponFreq = 'semiannual', prefillCouponTax = 12.5;
  if (portfolioId) {
    const items = await api.getPortfolio();
    const pos = items.find(i => i.id === portfolioId);
    if (pos) {
      prefillTicker     = pos.ticker; prefillName = pos.name; prefillAccountId = pos.account_id;
      prefillCountry    = pos.country || '';
      prefillAssetType  = pos.asset_type || 'equity';
      prefillFaceValue  = pos.face_value || 1;
      prefillMaturity   = pos.maturity_date || '';
      prefillCouponRate = pos.coupon_rate || '';
      prefillCouponFreq = pos.coupon_frequency || 'semiannual';
      prefillCouponTax  = pos.coupon_tax != null ? pos.coupon_tax : 12.5;
    }
  }

  const isBondPrefill = prefillAssetType === 'bond';
  let _rateoSuggerito = null;   // ultimo rateo netto calcolato, applicato al campo su richiesta

  const body = `
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Tipo titolo *</label>
        <div class="theme-toggle-group" style="width:100%">
          <button type="button" id="b_type_equity" class="btn theme-btn ${!isBondPrefill?'theme-btn-active':''}" onclick="_setBuyType('equity')" ${prefillTicker?'disabled':''}>📈 Azionario</button>
          <button type="button" id="b_type_bond"   class="btn theme-btn ${isBondPrefill?'theme-btn-active':''}"  onclick="_setBuyType('bond')"   ${prefillTicker?'disabled':''}>📄 Obbligazionario</button>
        </div>
      </div>
      <div class="form-group">
        <label class="form-label">Conto investimento *</label>
        <select class="form-control" id="b_inv_account">
          ${investAccounts.map(a=>`<option value="${a.id}" ${String(a.id)===String(prefillAccountId)?'selected':''}>${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Ticker *</label>
        <input class="form-control" id="b_ticker" placeholder="Es. AAPL / IT0001234567" value="${prefillTicker}" style="text-transform:uppercase" ${prefillTicker?'readonly':''}>
      </div>
      <div class="form-group">
        <label class="form-label">Nome *</label>
        <input class="form-control" id="b_name" placeholder="Es. Apple Inc." value="${prefillName}" ${prefillName?'readonly':''}>
      </div>
    </div>
    <!-- Campi specifici obbligazione -->
    <div id="b_bond_fields" style="display:${isBondPrefill?'block':'none'}">
      <div class="form-row">
        <div class="form-group">
          <label class="form-label">Data scadenza</label>
          <input type="date" class="form-control" id="b_maturity" value="${prefillMaturity}">
        </div>
        <div class="form-group">
          <label class="form-label">Tasso cedola (%/anno)</label>
          <input type="text" inputmode="decimal" class="form-control" id="b_coupon_rate" placeholder="Es. 4,5" value="${prefillCouponRate}">
        </div>
      </div>
      <div class="form-row">
        <div class="form-group">
          <label class="form-label">Frequenza cedola</label>
          <select class="form-control" id="b_coupon_freq">
            <option value="annual"     ${prefillCouponFreq==='annual'?'selected':''}>Annuale</option>
            <option value="semiannual" ${prefillCouponFreq==='semiannual'||!prefillCouponFreq?'selected':''}>Semestrale</option>
            <option value="quarterly"  ${prefillCouponFreq==='quarterly'?'selected':''}>Trimestrale</option>
            <option value="monthly"    ${prefillCouponFreq==='monthly'?'selected':''}>Mensile</option>
          </select>
        </div>
        <div class="form-group">
          <label class="form-label">Tassazione cedola (%)</label>
          <input type="text" inputmode="decimal" class="form-control" id="b_coupon_tax"
                 value="${prefillCouponTax}" placeholder="12,5">
        </div>
      </div>
      <div class="form-group">
        <label class="form-label" title="Quanto esce DAVVERO dal conto per il rateo: interesse maturato dall'ultima cedola (rateo lordo) meno lo storno d'imposta che la banca accredita all'acquisto. Non entra nel prezzo di carico: torna con la prima cedola che incassi.">Rateo netto pagato (€)</label>
        <input type="text" inputmode="decimal" class="form-control" id="b_accrued" placeholder="0">
        <!-- Calcolo automatico: tutti i dati servono già al modale (nominale, tasso, tassazione,
             scadenza, frequenza, data). Si mostra il dettaglio invece del solo risultato perché
             lo storno è la parte che non si indovina, ed è la stessa riga che compare
             sull'eseguito della banca. Il valore si applica solo su richiesta: chi ha
             l'eseguito davanti preferisce ricopiare il numero esatto. -->
        <div id="b_accrued_hint" style="display:none;margin-top:6px;background:var(--bg3);border-radius:8px;padding:8px 11px;font-size:11.5px;line-height:1.55;color:var(--txt2)"></div>
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Paga da *</label>
        <select class="form-control" id="b_from_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Data *</label>
        <input type="date" class="form-control" id="b_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label" id="b_qty_label">Nominale (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="b_qty" placeholder="Es. 10000">
      </div>
      <div class="form-group">
        <label class="form-label" id="b_price_label">Prezzo (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="b_price" placeholder="Es. 0,13">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Commissioni (€)</label>
        <input type="text" inputmode="decimal" class="form-control" id="b_comm" placeholder="0">
      </div>
      <div class="form-group">
        <label class="form-label" id="b_total_label">Totale (incl. comm.)</label>
        <input type="text" class="form-control" id="b_total" readonly placeholder="—" style="background:var(--bg3)">
      </div>
    </div>
    <!-- Paese: senza, la posizione finisce in "Sconosciuto" nei grafici della tab Analisi, e
         fino alla 1.25.14 si poteva compilare solo entrando in "Modifica" dopo l'acquisto. -->
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Paese / Emittente</label>
        <input class="form-control" id="b_country" placeholder="Es. Italia, Germania…" value="${esc(prefillCountry)}" ${prefillCountry?'readonly':''}>
      </div>
      <div class="form-group">
        <label class="form-label">Note</label>
        <input class="form-control" id="b_notes" placeholder="Opzionale">
      </div>
    </div>
    <!-- Un acquisto è un giroconto, non una spesa: senza dirlo, vedere il conto di liquidità
         scendere senza nessuna uscita in Budget sembra un buco. -->
    <div class="settings-hint" style="margin-top:6px;background:var(--bg3);border-radius:8px;padding:9px 12px;line-height:1.5">
      I soldi non si perdono: <b>si spostano</b> dal conto che paga al conto investimento — è un
      giroconto, quindi non è una spesa e non entra nel budget. La commissione è compresa nel
      totale e finisce nel <b>prezzo di carico</b>: alla vendita abbatterà il guadagno, non va
      registrata anche come uscita. Il rateo (se presente) invece <b>si aggiunge al totale ma
      resta fuori dal prezzo di carico</b>: quello che paghi è il <b>netto</b> — lordo meno lo
      storno d'imposta — e torna con la prima cedola.
      <a href="#" onclick="event.preventDefault();closeModal();showPortfolioHelp()">Come funziona →</a>
    </div>`;

  openModal('Acquisto Titolo', body, async () => {
    const assetType = document.getElementById('b_type_bond')?.classList.contains('theme-btn-active') ? 'bond' : 'equity';
    const isBond    = assetType === 'bond';
    const data = {
      account_id:      parseInt(document.getElementById('b_inv_account').value),
      from_account_id: parseInt(document.getElementById('b_from_account').value),
      ticker:          document.getElementById('b_ticker').value.trim().toUpperCase(),
      name:            document.getElementById('b_name').value.trim(),
      quantity:        evalAmount(document.getElementById('b_qty').value),
      price:           evalAmount(document.getElementById('b_price').value),
      date:            document.getElementById('b_date').value,
      notes:           document.getElementById('b_notes').value.trim() || null,
      country:         document.getElementById('b_country')?.value.trim() || null,
      commissions:     evalAmount(document.getElementById('b_comm')?.value) || 0,
      asset_type:      assetType,
      face_value:      1,
      maturity_date:   isBond ? (document.getElementById('b_maturity')?.value || null) : null,
      coupon_rate:     isBond ? (evalAmount(document.getElementById('b_coupon_rate')?.value) || 0) : 0,
      coupon_frequency:isBond ? (document.getElementById('b_coupon_freq')?.value || null) : null,
      // `?? 12.5` scatta perché evalAmount ritorna null (con parseFloat era NaN, che ?? non
      // intercetta: il default arrivava comunque, ma dal fallback di Database.buyStock).
      coupon_tax:      isBond ? (evalAmount(document.getElementById('b_coupon_tax')?.value) ?? 12.5) : 0,
      accrued_interest:isBond ? (evalAmount(document.getElementById('b_accrued')?.value) || 0) : 0,
    };
    // return fieldError(...): segnala il campo e TIENE APERTO il modale (vedi ui-shell.js).
    if (!data.account_id)      return fieldError('b_inv_account',  'Seleziona il conto investimento');
    if (!data.from_account_id) return fieldError('b_from_account', 'Seleziona il conto da cui pagare');
    if (!data.ticker)          return fieldError('b_ticker',       'Inserisci il ticker');
    if (!data.name)            return fieldError('b_name',         'Inserisci il nome del titolo');
    if (!data.date)            return fieldError('b_date',         'Inserisci la data');
    if (!data.quantity || data.quantity <= 0) return fieldError('b_qty',   'Inserisci una quantità valida');
    if (!data.price || data.price <= 0)       return fieldError('b_price', 'Inserisci un prezzo valido');
    try {
      await api.buyStock(data);
      closeModal();
      toast('Acquisto registrato');
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });

  // Toggle bond fields
  window._setBuyType = (type) => {
    const isBond = type === 'bond';
    document.getElementById('b_type_equity')?.classList.toggle('theme-btn-active', !isBond);
    document.getElementById('b_type_bond')?.classList.toggle('theme-btn-active', isBond);
    const bondFields = document.getElementById('b_bond_fields');
    if (bondFields) bondFields.style.display = isBond ? 'block' : 'none';
    const qtyLabel   = document.getElementById('b_qty_label');
    const priceLabel = document.getElementById('b_price_label');
    if (qtyLabel)   qtyLabel.textContent   = isBond ? 'Nominale (€) *'       : 'Quantità *';
    if (priceLabel) priceLabel.textContent = isBond ? 'Prezzo regolamento (%) *' : 'Prezzo unitario (€) *';
    const totalLabel = document.getElementById('b_total_label');
    if (totalLabel) totalLabel.textContent = isBond ? 'Totale (incl. comm. e rateo)' : 'Totale (incl. comm.)';
    calcTotal();
    refreshRateoHint();
  };

  // Suggerimento del rateo: ricalcolato a ogni modifica dei campi da cui dipende, applicato al
  // campo solo col click su "usa questo valore" (vedi il commento nel markup del riquadro).
  const refreshRateoHint = () => {
    const box = document.getElementById('b_accrued_hint');
    if (!box) return;
    const isBond = document.getElementById('b_type_bond')?.classList.contains('theme-btn-active');
    const calc = !isBond ? null : computeRateo({
      quantity:     evalAmount(document.getElementById('b_qty')?.value) || 0,
      couponRate:   evalAmount(document.getElementById('b_coupon_rate')?.value) || 0,
      couponTax:    evalAmount(document.getElementById('b_coupon_tax')?.value) ?? 12.5,
      maturityDate: document.getElementById('b_maturity')?.value || '',
      frequency:    document.getElementById('b_coupon_freq')?.value || 'annual',
      buyDate:      document.getElementById('b_date')?.value || '',
    });
    if (!calc || calc.giorni <= 0) { box.style.display = 'none'; return; }
    _rateoSuggerito = calc.netto;
    box.style.display = 'block';
    box.innerHTML = `
      Ultima cedola <b>${fmt.date(_dateStr(calc.start))}</b> → maturati <b>${calc.giorni}</b> giorni su ${calc.giorniPeriodo}.<br>
      Rateo lordo <b>${fmt.currency(calc.lordo)}</b> − storno tassazione ${fmt.currency(calc.storno)}
      = <b style="color:var(--txt)">rateo netto ${fmt.currency(calc.netto)}</b>
      <a href="#" onclick="event.preventDefault();_applyRateoCalc()" style="margin-left:4px">usa questo valore →</a>`;
  };

  window._applyRateoCalc = () => {
    const el = document.getElementById('b_accrued');
    if (!el || _rateoSuggerito == null) return;
    el.value = String(_rateoSuggerito).replace('.', ',');
    calcTotal();
  };

  // Live total calculation
  const calcTotal = () => {
    const q      = evalAmount(document.getElementById('b_qty')?.value)||0;
    const p      = evalAmount(document.getElementById('b_price')?.value)||0;
    const c      = evalAmount(document.getElementById('b_comm')?.value)||0;
    const isBond = document.getElementById('b_type_bond')?.classList.contains('theme-btn-active');
    // Il rateo esiste solo per i bond (il campo è dentro b_bond_fields, nascosto per le azioni):
    // sommarlo comunque leggerebbe un valore residuo lasciato in un campo invisibile.
    const r      = isBond ? (evalAmount(document.getElementById('b_accrued')?.value)||0) : 0;
    const total  = (isBond ? q * p / 100 : q * p) + c + r;
    const t = document.getElementById('b_total');
    if (t) t.value = q && p ? fmt.currency(total) : '—';
  };
  setTimeout(() => {
    document.getElementById('b_qty')?.addEventListener('input', calcTotal);
    document.getElementById('b_price')?.addEventListener('input', calcTotal);
    document.getElementById('b_accrued')?.addEventListener('input', calcTotal);
    document.getElementById('b_comm')?.addEventListener('input', calcTotal);
    // Il rateo dipende da nominale, cedola, tassazione, scadenza, frequenza e data d'acquisto:
    // ognuno di questi cambia il suggerimento, quindi lo si ricalcola su tutti.
    ['b_qty','b_coupon_rate','b_coupon_tax','b_maturity','b_date']
      .forEach(id => document.getElementById(id)?.addEventListener('input', refreshRateoHint));
    document.getElementById('b_coupon_freq')?.addEventListener('change', refreshRateoHint);
    refreshRateoHint();   // "Acquista altro": i campi del bond arrivano già compilati
  }, 50);
}

// Modale vendita: quantità, prezzo, commissione e conto destinazione del ricavato.
async function showSellModal(portfolioId) {
  const [items, accounts, cats] = await Promise.all([api.getPortfolio(), api.getAccounts(), api.getCategories()]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const regularAccounts = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const investAccName = pos.account_name || 'conto titoli';
  const today = _todayStr();
  const isBond = pos.asset_type === 'bond';
  const avgDisplay = isBond ? `${(pos.avg_price||0).toFixed(4)} %` : fmt.price(pos.avg_price);
  const qtyLabel   = isBond ? 'Nominale da vendere (€) *' : 'Quantità *';
  const priceLabel = isBond ? 'Prezzo di regolamento (%) *' : 'Prezzo vendita (€) *';
  const defaultSellPrice = pos.current_price || pos.avg_price;

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:10px 14px;margin-bottom:16px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}
      ${isBond?`<span class="badge" style="background:#d29922;color:#fff;font-size:10px;padding:1px 5px;border-radius:4px;margin-left:6px">OBB</span>`:''}
      <br>${isBond?'Nominale disponibile':'Quantità disponibile'}: <strong>${isBond?fmt.currency(pos.quantity):pos.quantity}</strong> &nbsp;|&nbsp; Prezzo medio: <strong>${avgDisplay}</strong>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Accredita su *</label>
        <select class="form-control" id="s_to_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Data *</label>
        <input type="date" class="form-control" id="s_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">${qtyLabel}</label>
        <input type="text" inputmode="decimal" class="form-control" id="s_qty" placeholder="Max ${isBond?fmt.currency(pos.quantity):pos.quantity}">
      </div>
      <div class="form-group">
        <label class="form-label">${priceLabel}</label>
        <input type="text" inputmode="decimal" class="form-control" id="s_price" value="${defaultSellPrice}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Commissioni (€)</label>
        <input type="text" inputmode="decimal" class="form-control" id="s_commission" placeholder="0,00">
      </div>
      <div class="form-group">
        <label class="form-label">Imposta sulla plusvalenza</label>
        <input type="text" class="form-control" value="si registra quando la banca la addebita" disabled
               title="È la tassa sul guadagno, non il guadagno: la banca la preleva settimane dopo, spesso cumulata su più vendite. Si registra quando arriva, dal menu della posizione o dalla tab Storico — funziona anche a titolo già venduto.">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Totale incasso lordo</label>
        <input type="text" class="form-control" id="s_total" readonly style="background:var(--bg3)">
      </div>
      <div class="form-group">
        <label class="form-label">Guadagno o perdita realizzata</label>
        <input type="text" class="form-control" id="s_pnl" readonly style="background:var(--bg3)"
               title="Incasso netto commissioni meno il prezzo medio di carico. Viene registrata subito, con la data della vendita.">
        <div class="settings-hint" style="margin-top:3px">registrata subito, alla data della vendita</div>
      </div>
    </div>
    <div class="form-group">
      <label class="form-label">Accreditato sul conto</label>
      <input type="text" class="form-control" id="s_credited" readonly style="background:var(--bg3);font-weight:700">
    </div>
    <div class="form-group">
      <label class="form-label">Note</label>
      <input class="form-control" id="s_notes" placeholder="Opzionale">
    </div>
    <!-- Riepilogo delle scritture: una vendita ne produce tre e nessuna è ovvia — il guadagno
         nasce sul conto titoli, sulla liquidità arriva solo l'incasso netto, l'imposta non c'è
         ancora. Dirlo PRIMA di confermare evita di doverlo ricostruire dopo dai saldi. -->
    <div id="s_recap" style="background:var(--bg3);border-radius:8px;padding:10px 12px;margin-top:6px;font-size:12.5px;line-height:1.5"></div>`;

  openModal('Vendita Titolo', body, async () => {
    const commission = evalAmount(document.getElementById('s_commission').value) || 0;
    const data = {
      portfolio_id:  portfolioId,
      to_account_id: parseInt(document.getElementById('s_to_account').value),
      quantity:      evalAmount(document.getElementById('s_qty').value),
      price:         evalAmount(document.getElementById('s_price').value),
      date:          document.getElementById('s_date').value,
      notes:         document.getElementById('s_notes').value.trim() || null,
      commission:    commission > 0 ? commission : null,
    };
    if (!data.to_account_id)                  return fieldError('s_to_account', 'Seleziona il conto di accredito');
    if (!data.date)                           return fieldError('s_date',       'Inserisci la data');
    if (!data.quantity || data.quantity <= 0) return fieldError('s_qty',        'Inserisci una quantità valida');
    if (data.quantity > pos.quantity)         return fieldError('s_qty',        'Quantità superiore alla disponibile');
    if (!data.price || data.price <= 0)       return fieldError('s_price',      'Inserisci un prezzo valido');
    try {
      await api.sellStock(data);
      closeModal();
      const msg = commission > 0 ? `Vendita registrata (comm. ${fmt.currency(commission)})` : 'Vendita registrata';
      toast(msg);
      renderPortfolio();
      if (currentPage === 'dashboard') renderDashboard();
    } catch(e) { toast(e.message,'error'); }
  });

  const calcSell = () => {
    const q    = evalAmount(document.getElementById('s_qty')?.value) || 0;
    const p    = evalAmount(document.getElementById('s_price')?.value) || 0;
    const comm = evalAmount(document.getElementById('s_commission')?.value) || 0;
    // Bond: q = nominale €, p = prezzo% → valore = q*p/100
    const totalVal = isBond ? q * p / 100 : q * p;
    const costVal  = isBond ? q * pos.avg_price / 100 : q * pos.avg_price;
    const pnl      = q && p ? totalVal - comm - costVal : null;

    const totalEl = document.getElementById('s_total');
    const pnlEl   = document.getElementById('s_pnl');
    const credEl  = document.getElementById('s_credited');
    if (totalEl) totalEl.value = q && p ? fmt.currency(totalVal) : '—';
    if (pnlEl) {
      pnlEl.value = pnl != null ? fmt.currency(pnl) : '—';
      pnlEl.style.color = pnl != null ? (pnl >= 0 ? 'var(--income)' : 'var(--expense)') : '';
    }
    // Quello che arriva davvero sul conto: lordo − commissione − imposta.
    if (credEl) credEl.value = q && p ? fmt.currency(totalVal - comm) : '—';

    // Riepilogo in parole: le tre scritture, con i nomi veri delle categorie e dei conti.
    const recap = document.getElementById('s_recap');
    if (recap) {
      const sel  = document.getElementById('s_to_account');
      const dest = regularAccounts.find(a => a.id === parseInt(sel?.value));
      const destName = dest ? `${dest.icon || ''} ${dest.name}`.trim() : 'il conto che scegli';
      if (!(q && p)) {
        recap.innerHTML = `<span style="color:var(--txt3)">Inserisci quantità e prezzo per vedere cosa registrerà l'app.</span>`;
        return;
      }
      const gainCat = sysCat(cats, pnl >= 0 ? 'plusvalenze' : 'minusvalenze');
      const gainLbl = pnl >= 0 ? 'Plusvalenza' : 'Minusvalenza';
      const gainCol = pnl >= 0 ? 'var(--income)' : 'var(--expense)';
      const budgetWarn = gainCat.excluded_from_budget ? '' :
        `<div style="margin-top:6px;color:var(--expense)">⚠️ <b>${esc(gainCat.name)}</b> non è esclusa da budget e report: questa
         ${gainLbl.toLowerCase()} entrerà in medie, previsioni e Salute Finanziaria.</div>`;
      recap.innerHTML = `
        <div style="font-weight:700;margin-bottom:5px">Cosa registra l'app</div>
        <div>• <b style="color:${gainCol}">${gainLbl} ${fmt.currency(Math.abs(pnl))}</b>
             in <b>${esc(gainCat.name)}</b>, sul conto <b>${esc(investAccName)}</b>
             <span style="color:var(--txt3)">— il guadagno nasce dove si è prodotto, così viene registrato anche se non prelevi</span></div>
        <div>• <b>${fmt.currency(totalVal - comm)}</b> da <b>${esc(investAccName)}</b> a <b>${esc(destName)}</b>
             <span style="color:var(--txt3)">— giroconto dell'incasso netto</span></div>
        <div>• <span style="color:var(--txt3)">Nessuna imposta: la registri col pulsante 🧾 quando la banca la addebita.</span></div>
        ${pos.quantity - q < 0.00001
          ? `<div style="margin-top:5px;color:var(--txt3)">Vendi tutto: dopo questa operazione il conto <b>${esc(investAccName)}</b> non conterrà più nulla di ${esc(pos.ticker)}.</div>`
          : ''}
        ${budgetWarn}`;
    }
  };
  setTimeout(() => {
    document.getElementById('s_qty')?.addEventListener('input', calcSell);
    document.getElementById('s_price')?.addEventListener('input', calcSell);
    document.getElementById('s_commission')?.addEventListener('input', calcSell);
    document.getElementById('s_to_account')?.addEventListener('change', calcSell);
    calcSell();
  }, 50);
}

// Modale registrazione cedola (bond): importo, data e conto di accredito.
async function showCouponModal(portfolioId) {
  const [items, accounts] = await Promise.all([api.getPortfolio(), api.getAccounts()]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const regularAccounts = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const today = _todayStr();
  // quantity = nominale totale €, coupon_rate = % annuo
  const freqDivisor = { annual:1, semiannual:2, quarterly:4, monthly:12 };
  const freqLabel   = { annual:'annuale', semiannual:'semestrale', quarterly:'trimestrale', monthly:'mensile' };
  const div       = freqDivisor[pos.coupon_frequency] || 1;
  const taxRate   = pos.coupon_tax != null ? pos.coupon_tax : 12.5;
  // Cedola lorda = nominale × tasso% / 100 / divisore_frequenza
  const grossCoupon = pos.quantity * (pos.coupon_rate / 100) / div;
  const taxAmount   = grossCoupon * taxRate / 100;
  const netCoupon   = grossCoupon - taxAmount;

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:10px 14px;margin-bottom:16px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}<br>
      Nominale: <strong>${fmt.currency(pos.quantity)}</strong> &nbsp;|&nbsp;
      Tasso: <strong>${pos.coupon_rate}%</strong> &nbsp;|&nbsp;
      Freq.: <strong>${freqLabel[pos.coupon_frequency]||'—'}</strong> &nbsp;|&nbsp;
      Tassazione: <strong>${taxRate}%</strong>
    </div>
    ${pos.coupon_rate ? `
    <div style="background:var(--bg3);border-radius:6px;padding:8px 14px;margin-bottom:14px;font-size:12px;display:flex;gap:24px">
      <div>Lordo: <strong>${fmt.currency(grossCoupon)}</strong></div>
      <div>Ritenuta (${taxRate}%): <strong style="color:var(--expense)">− ${fmt.currency(taxAmount)}</strong></div>
      <div>Netto: <strong style="color:var(--income)">${fmt.currency(netCoupon)}</strong></div>
    </div>` : ''}
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Accredita su *</label>
        <select class="form-control" id="c_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Data pagamento *</label>
        <input type="date" class="form-control" id="c_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Importo lordo (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="c_gross"
               value="${grossCoupon.toFixed(2)}" placeholder="${grossCoupon.toFixed(2)}">
      </div>
      <div class="form-group">
        <label class="form-label">Tassazione (%)</label>
        <input type="text" inputmode="decimal" class="form-control" id="c_tax_rate"
               value="${taxRate}" placeholder="12,5">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Ritenuta (€)</label>
        <input type="text" class="form-control" id="c_tax_amt" readonly style="background:var(--bg3)">
      </div>
      <div class="form-group">
        <label class="form-label">Importo netto accreditato (€)</label>
        <input type="text" class="form-control" id="c_net" readonly style="background:var(--bg3);font-weight:700;color:var(--income)">
      </div>
    </div>
    <div class="form-group">
      <label class="form-label">Note</label>
      <input class="form-control" id="c_notes" placeholder="Es. Cedola semestrale">
    </div>`;

  openModal('Registra Cedola', body, async () => {
    const gross  = parseFloat((document.getElementById('c_gross').value||'').replace(',','.'));
    const taxPct = parseFloat((document.getElementById('c_tax_rate').value||'').replace(',','.')) || 0;
    const net    = gross * (1 - taxPct / 100);
    const data = {
      portfolio_id: portfolioId,
      account_id:   parseInt(document.getElementById('c_account').value),
      amount:       net,   // registriamo il netto come income
      date:         document.getElementById('c_date').value,
      notes:        document.getElementById('c_notes').value.trim() ||
                    `Cedola ${pos.ticker} — lordo ${fmt.currency(gross)}, ritenuta ${taxPct}%`,
    };
    if (!data.account_id)     return fieldError('c_account', 'Seleziona il conto di accredito');
    if (!data.date)           return fieldError('c_date',    'Inserisci la data');
    if (!gross || gross <= 0) return fieldError('c_gross',   'Inserisci un importo lordo valido');
    try {
      await api.registerCoupon(data);
      closeModal();
      toast(`Cedola registrata — netto ${fmt.currency(net)}`);
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });

  // Calcolo live lordo/ritenuta/netto
  const calcCoupon = () => {
    const g  = parseFloat((document.getElementById('c_gross')?.value||'').replace(',','.')) || 0;
    const t  = parseFloat((document.getElementById('c_tax_rate')?.value||'').replace(',','.')) || 0;
    const ta = g * t / 100;
    const n  = g - ta;
    const taxEl = document.getElementById('c_tax_amt');
    const netEl = document.getElementById('c_net');
    if (taxEl) taxEl.value = g ? fmt.currency(ta) : '';
    if (netEl) netEl.value = g ? fmt.currency(n) : '';
  };
  setTimeout(() => {
    document.getElementById('c_gross')?.addEventListener('input', calcCoupon);
    document.getElementById('c_tax_rate')?.addEventListener('input', calcCoupon);
    calcCoupon();
  }, 50);
}

// Modale registrazione dividendo (azioni): importo netto, data e conto di accredito.
async function showDividendModal(portfolioId) {
  const [items, accounts] = await Promise.all([api.getPortfolio(), api.getAccounts()]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const regularAccounts = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const today = _todayStr();

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:10px 14px;margin-bottom:16px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}<br>
      Quantità posseduta: <strong>${pos.quantity}</strong>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Accredita su *</label>
        <select class="form-control" id="d_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Data pagamento *</label>
        <input type="date" class="form-control" id="d_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Dividendo per azione (€)</label>
        <input type="text" inputmode="decimal" class="form-control" id="d_per_share" placeholder="Es. 0,52">
      </div>
      <div class="form-group">
        <label class="form-label">Importo lordo totale (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="d_gross" placeholder="Calcolato da per azione × qtà">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Tassazione (%)</label>
        <input type="text" inputmode="decimal" class="form-control" id="d_tax_rate" value="26" placeholder="26">
      </div>
      <div class="form-group">
        <label class="form-label">Ritenuta (€)</label>
        <input type="text" class="form-control" id="d_tax_amt" readonly style="background:var(--bg3)">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Importo netto accreditato (€)</label>
        <input type="text" class="form-control" id="d_net" readonly style="background:var(--bg3);font-weight:700;color:var(--income)">
      </div>
      <div class="form-group"></div>
    </div>
    <div class="form-group">
      <label class="form-label">Note</label>
      <input class="form-control" id="d_notes" placeholder="Es. Dividendo Q3 2025">
    </div>`;

  openModal('Registra Dividendo', body, async () => {
    const gross  = parseFloat((document.getElementById('d_gross').value||'').replace(',','.'));
    const taxPct = parseFloat((document.getElementById('d_tax_rate').value||'').replace(',','.')) || 0;
    const net    = gross * (1 - taxPct / 100);
    const data = {
      portfolio_id: portfolioId,
      account_id:   parseInt(document.getElementById('d_account').value),
      amount:       net,
      date:         document.getElementById('d_date').value,
      notes:        document.getElementById('d_notes').value.trim() ||
                    `Dividendo ${pos.ticker} — lordo ${fmt.currency(gross)}, ritenuta ${taxPct}%`,
    };
    if (!data.account_id)     return fieldError('d_account', 'Seleziona il conto di accredito');
    if (!data.date)           return fieldError('d_date',    'Inserisci la data');
    if (!gross || gross <= 0) return fieldError('d_gross',   'Inserisci un importo lordo valido');
    try {
      await api.registerDividend(data);
      closeModal();
      toast(`Dividendo registrato — netto ${fmt.currency(net)}`);
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });

  const calcDiv = () => {
    const perShare = parseFloat((document.getElementById('d_per_share')?.value||'').replace(',','.')) || 0;
    const grossEl  = document.getElementById('d_gross');
    if (perShare > 0 && grossEl && !grossEl._userTouched) {
      grossEl.value = (perShare * pos.quantity).toFixed(2);
    }
    const g  = parseFloat((document.getElementById('d_gross')?.value||'').replace(',','.')) || 0;
    const t  = parseFloat((document.getElementById('d_tax_rate')?.value||'').replace(',','.')) || 0;
    const ta = g * t / 100;
    const n  = g - ta;
    const taxEl = document.getElementById('d_tax_amt');
    const netEl = document.getElementById('d_net');
    if (taxEl) taxEl.value = g ? fmt.currency(ta) : '';
    if (netEl) netEl.value = g ? fmt.currency(n) : '';
  };
  setTimeout(() => {
    const grossEl = document.getElementById('d_gross');
    if (grossEl) grossEl.addEventListener('input', () => { grossEl._userTouched = true; calcDiv(); });
    document.getElementById('d_per_share')?.addEventListener('input', calcDiv);
    document.getElementById('d_tax_rate')?.addEventListener('input', calcDiv);
    calcDiv();
  }, 50);
}
window.showDividendModal = showDividendModal;

// Modale spesa legata al titolo (es. bollo/tasse): importo, etichetta, data, conto e categoria.
async function showExpenseModal(portfolioId) {
  const [items, accounts, categories] = await Promise.all([api.getPortfolio(), api.getAccounts(), api.getCategories()]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const regularAccounts = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const expCats = categories.filter(c => c.type === 'expense');
  const today = _todayStr();

  const optLabel = c => `${c.parent_name ? esc(c.parent_name) + ' : ' : ''}${esc(c.icon || '')} ${esc(c.name)}`;
  const catOptions = expCats.map(c => `<option value="${c.id}">${optLabel(c)}</option>`).join('');

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:8px 14px;margin-bottom:14px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Tipo spesa *</label>
        <input class="form-control" id="ex_label" placeholder="es. Tobin Tax, Commissione, Ritenuta" value="Tobin Tax">
      </div>
      <div class="form-group">
        <label class="form-label">Data *</label>
        <input type="date" class="form-control" id="ex_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Addebita da *</label>
        <select class="form-control" id="ex_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Importo (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="ex_amount" placeholder="0,00">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Categoria</label>
        <select class="form-control" id="ex_cat">
          <option value="">— Nessuna —</option>
          ${catOptions}
        </select>
        <!-- Detto esplicitamente perché fino alla 1.25.9 non era vero: scegliendo "Nessuna"
             l'app cercava per nome una categoria che assomigliasse a "investimenti" e, non
             trovandola, usava la prima categoria di spesa qualsiasi. -->
        <div class="settings-hint" style="margin-top:3px">senza categoria resta fuori dai report per categoria</div>
      </div>
      <div class="form-group">
        <label class="form-label">Note</label>
        <input class="form-control" id="ex_notes" placeholder="Facoltativo">
      </div>
    </div>`;

  openModal('Registra Spesa', body, async () => {
    const label  = document.getElementById('ex_label').value.trim();
    const amount = parseFloat((document.getElementById('ex_amount').value||'').replace(',','.'));
    const catId  = parseInt(document.getElementById('ex_cat').value) || null;
    const data = {
      portfolio_id: portfolioId,
      account_id:   parseInt(document.getElementById('ex_account').value),
      amount,
      date:         document.getElementById('ex_date').value,
      label:        label || 'Spesa',
      notes:        document.getElementById('ex_notes').value.trim() || null,
      category_id:  catId,
    };
    if (!data.account_id)       return fieldError('ex_account', 'Seleziona il conto di addebito');
    if (!amount || amount <= 0) return fieldError('ex_amount',  'Inserisci un importo valido');
    if (!data.date)             return fieldError('ex_date',    'Inserisci la data');
    try {
      await api.registerPortfolioExpense(data);
      closeModal();
      toast(`Spesa registrata — ${fmt.currency(amount)}`);
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });
}

// Modale "Imposta capital gain": l'addebito che la banca fa settimane dopo la vendita.
// Volutamente separato dalla vendita — quando vendi quel numero non lo conosci ancora, e spesso
// la banca cumula più operazioni in un unico addebito.
// ⚠️ Deve funzionare anche su posizioni con quantità 0, che è poi il caso normale: l'imposta
// arriva quando il titolo è già stato venduto tutto. Nessun controllo sulla quantità, quindi.
async function showTaxModal(portfolioId) {
  const [items, accounts, txs, cats] = await Promise.all([
    api.getPortfolio(), api.getAccounts(), api.getPortfolioTransactions(portfolioId), api.getCategories()
  ]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const regularAccounts = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const today = _todayStr();
  const impCat = sysCat(cats, 'imposte_rendite');

  // Contesto utile per capire a quale vendita si riferisce l'addebito: le ultime realizzate,
  // con la plusvalenza già registrata accanto.
  const vendite = txs.filter(t => t.type === 'sell').sort((a,b) => b.date.localeCompare(a.date)).slice(0, 3);
  const gains   = txs.filter(t => t.type === 'gain');
  // L'abbinamento è per parent_pt_id, non per data: di vendite dello stesso titolo nello
  // stesso giorno ce ne possono essere due (ordini spezzati), e cercare per data mostrerebbe
  // la stessa plusvalenza su entrambe le righe.
  const gainDi  = v => {
    const g = gains.find(x => x.parent_pt_id === v.id);
    return g ? `<span style="color:${g.price >= 0 ? 'var(--income)' : 'var(--expense)'}">${g.price >= 0 ? '+' : '−'}${fmt.currency(Math.abs(g.price))}</span>` : '—';
  };
  const storico = vendite.length
    ? `<div style="margin-bottom:14px">
         <div class="settings-hint" style="margin-bottom:4px">Ultime vendite di questo titolo</div>
         ${vendite.map(v => `<div style="display:flex;gap:10px;font-size:12px;padding:2px 0">
             <span style="color:var(--txt3);width:82px">${fmt.date(v.date)}</span>
             <span style="width:120px">${pos.asset_type === 'bond' ? fmt.currency(v.quantity) + ' nom.' : v.quantity + ' qtà'}</span>
             <span>plus/minus ${gainDi(v)}</span>
           </div>`).join('')}
       </div>`
    : `<div class="settings-hint" style="margin-bottom:14px">Nessuna vendita registrata su questo titolo.</div>`;

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:8px 14px;margin-bottom:14px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}
      ${pos.quantity > 0 ? '' : `<span class="settings-hint" style="margin-left:8px">posizione chiusa</span>`}
    </div>
    ${storico}
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Addebita da *</label>
        <select class="form-control" id="tx_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Data addebito *</label>
        <input type="date" class="form-control" id="tx_date" value="${today}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Importo (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="tx_amount" placeholder="0,00">
      </div>
      <div class="form-group">
        <label class="form-label">Note</label>
        <input class="form-control" id="tx_notes" placeholder="Facoltativo">
      </div>
    </div>
    <p class="settings-hint" style="margin-top:10px">
      È la tassa <b>sul</b> guadagno, non il guadagno: viene registrata come uscita in
      <strong>${sysCatLabel(cats, 'imposte_rendite')}</strong>${impCat._missing ? ' (categoria che verrà creata ora)' : ''},
      ${impCat.excluded_from_budget
        ? 'esclusa da budget e report: muove il saldo del conto ma non entra nelle medie né nelle previsioni.'
        : '<span style="color:var(--expense)">che <b>non</b> è esclusa da budget e report: questo addebito entrerà in medie, previsioni e Salute Finanziaria. Puoi escluderla dalla pagina Categorie.</span>'}
    </p>`;

  openModal('Imposta capital gain', body, async () => {
    const amount = evalAmount(document.getElementById('tx_amount').value);
    const data = {
      portfolio_id: portfolioId,
      account_id:   parseInt(document.getElementById('tx_account').value),
      amount,
      date:         document.getElementById('tx_date').value,
      notes:        document.getElementById('tx_notes').value.trim() || null,
    };
    if (!data.account_id)       return fieldError('tx_account', 'Seleziona il conto di addebito');
    if (!amount || amount <= 0) return fieldError('tx_amount',  'Inserisci un importo valido');
    if (!data.date)             return fieldError('tx_date',    'Inserisci la data');
    try {
      await api.registerPortfolioTax(data);
      closeModal();
      toast(`Imposta registrata — ${fmt.currency(amount)}`);
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });
}

// Modale storico movimenti di una posizione (buy/sell/cedole/dividendi/spese) con possibilità di eliminarli.
async function showPortfolioHistory(portfolioId) {
  const [txs, items] = await Promise.all([
    api.getPortfolioTransactions(portfolioId),
    api.getPortfolio()
  ]);
  const pos = items.find(i => i.id === portfolioId);
  const isBond = pos?.asset_type === 'bond';
  const body = `
    <div style="font-weight:600;margin-bottom:12px">${esc(pos?.ticker)} — ${esc(pos?.name)}</div>
    <div class="table-wrap ph-scroll">
      <table style="font-size:12px"><thead><tr>
        <th>Data</th><th>Tipo</th><th>Quantità</th><th>Prezzo</th><th class="text-right">Totale</th><th style="width:36px"></th>
      </tr></thead><tbody>
      ${txs.length ? (() => {
        // Stesso ordine della scheda Storico: cronologico, con le figlie sotto la madre.
        // Ordinare per sola data non basta — vedi sortPortfolioTxsChrono.
        const sorted = sortPortfolioTxsChrono(txs);
        let grandTotal = 0;
        const rows = sorted.map(t=>{
          const isBuy      = t.type === 'buy';
          const isSell     = t.type === 'sell';
          const isCoupon   = t.type === 'coupon';
          const isDividend = t.type === 'dividend';
          const isExpense  = t.type === 'expense';
          const isTax      = t.type === 'tax';
          // ⚠️ 'gain' e 'tax' portano l'importo in `price` con quantità 0: senza includerli qui
          // il totale finiva calcolato come quantità × prezzo, cioè ZERO — una plusvalenza da
          // 76 € appariva "+ 0,00 €". Finché questo modale era in sola lettura passava
          // inosservato; da quando è il posto da cui si annulla, è una cifra che inganna.
          // Sul segno: 'gain' è l'unica riga che può essere negativa (minusvalenza), e il segno
          // sta dentro price — non nel tipo, come per tutte le altre.
          const isGain     = t.type === 'gain';
          const isCashOnly = isCoupon || isDividend || isExpense || isTax || isGain;
          const negGain    = isGain && t.price < 0;
          const color = isBuy || isExpense || isTax || negGain ? 'var(--expense)' : 'var(--income)';
          const label = isBuy ? 'Acquisto' : isSell ? 'Vendita'
            : isCoupon ? 'Cedola' : isDividend ? 'Dividendo'
            : isTax ? 'Imposta'
            : isGain ? (negGain ? 'Minusvalenza' : 'Plusvalenza')
            : (t.notes || 'Spesa');
          const sign  = isBuy || isExpense || isTax || negGain ? -1 : 1;
          // Bond cash = qty × price / 100 (convenzione percentuale)
          const principal = isBond ? t.quantity * t.price / 100 : t.quantity * t.price;
          const total = isCashOnly ? Math.abs(t.price) : principal;
          const priceDisp = isCashOnly ? '—' : (isBond ? `${t.price.toFixed(4)} %` : fmt.price(t.price));
          // La plus/minusvalenza NON entra nel totale: non è un movimento di cassa in più, è la
          // differenza fra carico e ricavo — già dentro le righe di acquisto e vendita. Stessa
          // scelta della scheda Storico, che dai suoi totali la esclude allo stesso modo.
          if (!isGain) grandTotal += sign * total;
          // Colonna azione: fino alla 1.25.15 questo modale era in sola lettura e le ✕ stavano
          // solo nella scheda Storico — per annullare bisognava sapere di andare lì. Stessa
          // regola della scheda: le righe figlie non si annullano da sole (il rifiuto vero è
          // comunque lato Java, qui è solo il suggerimento visivo).
          const azione = t.parent_pt_id
            ? `<span style="color:var(--txt3);font-size:11px" title="Generata dall'operazione qui sopra: si annulla insieme a quella">↳</span>`
            : `<button class="btn btn-ghost" style="padding:2px 6px;font-size:11px;color:var(--txt3)"
                  onclick="deletePortfolioTransactionConfirm(${t.id},'${t.type}',${portfolioId})"
                  title="Annulla operazione">✕</button>`;
          return `<tr>
            <td>${t.date}</td>
            <td><span style="color:${color};font-weight:600">${label}</span></td>
            <td>${(isCoupon || isExpense) ? '—' : t.quantity}</td>
            <td>${priceDisp}</td>
            <td class="text-right" style="color:${color}">${sign<0?'-':'+'} ${fmt.currency(total)}</td>
            <td style="text-align:center">${azione}</td>
          </tr>`;
        }).join('');
        const totColor = grandTotal <= 0 ? 'var(--expense)' : 'var(--income)';
        // Il totale sta in un <tfoot>: con la tabella che scorre (.ph-scroll) resta fermo in
        // fondo e si vede sempre, invece di finire sotto la piega insieme alle ultime righe.
        const totRow = `<tr>
          <td colspan="4" style="font-weight:700;padding-top:6px">Totale</td>
          <td class="text-right" style="font-weight:700;color:${totColor};padding-top:6px">${grandTotal<=0?'-':'+'} ${fmt.currency(Math.abs(grandTotal))}</td>
          <td></td>
        </tr>`;
        return rows + '</tbody><tfoot>' + totRow + '</tfoot><tbody>';
      })() : '<tr><td colspan="6" style="text-align:center;padding:20px;color:var(--txt3)">Nessuna operazione</td></tr>'}
      </tbody></table>
    </div>`;
  // modal-wide: con la barra di scorrimento della tabella, a 560px data e tipo andavano a capo.
  openModal('Storico operazioni', body, null, 'Salva', 'btn-primary', 'modal-wide');
}

// Modale modifica posizione: corregge i dati anagrafici/quantità/prezzo medio e i campi bond.
async function showEditPositionModal(portfolioId) {
  const [items, accounts] = await Promise.all([api.getPortfolio(), api.getAccounts()]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;
  const investAccounts = accounts.filter(a => a.type === 'investment' && !a.is_closed);
  const isBond = pos.asset_type === 'bond';

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:8px 14px;margin-bottom:14px;font-size:13px">
      Ticker: <strong>${esc(pos.ticker)}</strong> &nbsp;·&nbsp;
      <span class="badge" style="background:${isBond?'#d29922':'#7c6cff'};color:#fff;font-size:10px;padding:1px 5px;border-radius:4px">${isBond?'OBB':'AZI'}</span>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Nome *</label>
        <input class="form-control" id="e_name" value="${esc(pos.name)}">
      </div>
      <div class="form-group">
        <label class="form-label">Conto investimento *</label>
        <select class="form-control" id="e_account">
          ${investAccounts.map(a=>`<option value="${a.id}" ${a.id==pos.account_id?'selected':''}>${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">${isBond?'Nominale (€)':'Quantità'} *</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_qty" value="${pos.quantity}">
      </div>
      <div class="form-group">
        <label class="form-label">${isBond?'Prezzo medio (%)':'Prezzo medio (€)'} *</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_avg" value="${pos.avg_price}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">${isBond?'Prezzo attuale (%)':'Prezzo attuale (€)'}</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_cur" value="${pos.current_price||''}">
      </div>
      <div class="form-group">
        <label class="form-label">Commissioni totali (€)</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_comm" value="${pos.total_commissions||0}">
      </div>
    </div>
    ${isBond ? `
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Data scadenza</label>
        <input type="date" class="form-control" id="e_maturity" value="${pos.maturity_date||''}">
      </div>
      <div class="form-group">
        <label class="form-label">Tasso cedola (%/anno)</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_coupon_rate" value="${pos.coupon_rate||''}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Frequenza cedola</label>
        <select class="form-control" id="e_coupon_freq">
          <option value="annual"     ${pos.coupon_frequency==='annual'?'selected':''}>Annuale</option>
          <option value="semiannual" ${pos.coupon_frequency==='semiannual'||!pos.coupon_frequency?'selected':''}>Semestrale</option>
          <option value="quarterly"  ${pos.coupon_frequency==='quarterly'?'selected':''}>Trimestrale</option>
          <option value="monthly"    ${pos.coupon_frequency==='monthly'?'selected':''}>Mensile</option>
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Tassazione cedola (%)</label>
        <input type="text" inputmode="decimal" class="form-control" id="e_coupon_tax" value="${pos.coupon_tax??12.5}">
      </div>
    </div>` : ''}
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Paese / Emittente</label>
        <input class="form-control" id="e_country" value="${esc(pos.country||'')}" placeholder="Es. Italia, Germania…">
      </div>
      <div class="form-group">
        <label class="form-label">Note</label>
        <input class="form-control" id="e_notes" value="${esc(pos.notes||'')}" placeholder="Opzionale">
      </div>
    </div>`;

  openModal('Modifica Posizione', body, async () => {
    const n = (id) => document.getElementById(id)?.value || '';
    const data = {
      id:               portfolioId,
      name:             document.getElementById('e_name').value.trim(),
      account_id:       parseInt(document.getElementById('e_account').value),
      quantity:         evalAmount(n('e_qty')),
      avg_price:        evalAmount(n('e_avg')),
      current_price:    evalAmount(n('e_cur')) || null,
      total_commissions:evalAmount(n('e_comm')) || 0,
      asset_type:       pos.asset_type,
      maturity_date:    isBond ? (document.getElementById('e_maturity')?.value || null) : null,
      coupon_rate:      isBond ? (evalAmount(n('e_coupon_rate')) || 0) : 0,
      coupon_frequency: isBond ? (document.getElementById('e_coupon_freq')?.value || null) : null,
      // evalAmount e non parseFloat: il campo è type="text" inputmode="decimal", quindi
      // su tastiera italiana si digita "12,5" e parseFloat si fermerebbe alla virgola
      // salvando 12. Come già fa il campo gemello in showBuyModal.
      coupon_tax:       isBond ? (evalAmount(n('e_coupon_tax')) ?? 12.5) : 0,
      country:          document.getElementById('e_country').value.trim() || null,
      notes:            document.getElementById('e_notes').value.trim() || null,
    };
    // Quantità 0 ammessa solo se la posizione è GIÀ a 0 (titolo venduto per intero): prima
    // era sempre rifiutata, e un titolo chiuso non si poteva più modificare in nessun campo —
    // nome, note, commissioni. Per le posizioni aperte la regola resta quella di prima: si
    // chiudono con una vendita, che registra l'incasso.
    const qtyOk = data.quantity > 0 || (data.quantity === 0 && !(pos.quantity > 0));
    if (!data.name)                         return fieldError('e_name', 'Inserisci il nome');
    if (!qtyOk)                             return fieldError('e_qty',  'Inserisci una quantità valida');
    if (isNaN(data.avg_price))              return fieldError('e_avg',  'Inserisci un prezzo medio valido');
    try {
      await api.updatePortfolioItem(data);
      closeModal();
      toast('Posizione aggiornata');
      renderPortfolio();
    } catch(e) { toast(e.message,'error'); }
  });
}
window.showEditPositionModal = showEditPositionModal;

// ── Portfolio context menu ──────────────────────────────────────────────────

// Calcola la prossima data cedola futura a ritroso dalla scadenza, secondo la frequenza.
function nextCouponDate(maturityDateStr, frequency) {
  const mat = new Date(maturityDateStr + 'T00:00:00');
  const day = mat.getDate();
  const matMonth = mat.getMonth() + 1; // 1-12
  const today = new Date(); today.setHours(0,0,0,0);
  const intervalMonths = { annual:12, semiannual:6, quarterly:3, monthly:1 }[frequency] || 12;

  const candidates = [];
  for (let year = today.getFullYear(); year <= today.getFullYear() + 2; year++) {
    for (let month = 1; month <= 12; month++) {
      const diff = ((month - matMonth) % 12 + 12) % 12;
      if (diff % intervalMonths === 0) {
        // Il giorno va limitato all'ultimo del mese: Date non satura ma trabocca, quindi
        // per una scadenza al 31 il candidato di febbraio diventerebbe il 3 marzo e quello
        // di novembre il 1° dicembre. La data sbagliata verrebbe poi proposta come prima
        // cedola e salvata come start_date della pianificata ricorrente, propagandosi a
        // tutte le occorrenze future. Stessa regola già applicata in _schedOccurrences
        // (scheduled.js) e in LocalDate.plusMonths lato Java, che clampa da sé.
        const lastDom = new Date(year, month, 0).getDate();  // giorno 0 = ultimo del mese prec.
        const d = new Date(year, month - 1, Math.min(day, lastDom));
        if (d <= mat && d >= today) candidates.push(d);
      }
    }
  }
  if (!candidates.length) return null;
  candidates.sort((a, b) => a - b);
  return _dateStr(candidates[0]);
}

// Estremi [inizio, fine) del periodo cedola che contiene refDate. Si cammina all'INDIETRO dalla
// scadenza a passi di frequenza: è la scadenza a dettare il giorno di stacco (la data di
// emissione non la registriamo), stessa premessa di nextCouponDate — e stesso clamp di fine mese,
// per lo stesso motivo. Torna null se refDate cade prima della prima cedola raggiungibile.
function couponPeriodBounds(maturityDateStr, frequency, refDateStr) {
  const intervalMonths = { annual:12, semiannual:6, quarterly:3, monthly:1 }[frequency] || 12;
  const mat = new Date(maturityDateStr + 'T00:00:00');
  const ref = new Date(refDateStr + 'T00:00:00');
  if (isNaN(mat) || isNaN(ref) || ref >= mat) return null;
  const day = mat.getDate();
  const stepBack = d => {
    const stepped = new Date(d.getFullYear(), d.getMonth() - intervalMonths, 1);
    const lastDom = new Date(stepped.getFullYear(), stepped.getMonth() + 1, 0).getDate();
    return new Date(stepped.getFullYear(), stepped.getMonth(), Math.min(day, lastDom));
  };
  let end = mat;
  // 600 passi = 50 anni anche a cedola mensile: oltre, è un dato sbagliato, non un titolo lungo.
  for (let i = 0; i < 600; i++) {
    const start = stepBack(end);
    if (start <= ref) return { start, end };
    end = start;
  }
  return null;
}

// Rateo maturato alla data d'acquisto, con il suo storno d'imposta.
//
// Comprando fra una cedola e l'altra si paga al venditore l'interesse già maturato (rateo
// LORDO), ma alla cedola successiva la banca tratterrà l'imposta sull'INTERO importo, compresa
// la parte che è solo la restituzione di quel rateo: per compensare, all'acquisto viene
// accreditato lo "storno tassazione rateo" (rateo lordo × aliquota). Quello che esce davvero
// dal conto è quindi il rateo NETTO — ed è quel numero che va in accrued_interest, altrimenti
// il giro non torna a zero e ogni acquisto lascia una perdita secca pari allo storno.
//
// Convenzione giorni: effettivi/effettivi sul periodo cedola (quella dei titoli di Stato in
// euro). Chi usa 30/360 troverà scarti di pochi centesimi: il campo resta modificabile a mano.
function computeRateo({ quantity, couponRate, couponTax, maturityDate, frequency, buyDate }) {
  if (!(quantity > 0) || !(couponRate > 0) || !maturityDate || !buyDate) return null;
  const bounds = couponPeriodBounds(maturityDate, frequency, buyDate);
  if (!bounds) return null;
  const giorniPeriodo = Math.round((bounds.end - bounds.start) / 86400000);
  const giorni        = Math.round((new Date(buyDate + 'T00:00:00') - bounds.start) / 86400000);
  if (!(giorniPeriodo > 0) || giorni < 0) return null;
  const perAnno     = { annual:1, semiannual:2, quarterly:4, monthly:12 }[frequency] || 1;
  const cedolaLorda = quantity * (couponRate / 100) / perAnno;
  const r2 = n => Math.round(n * 100) / 100;
  const lordo  = r2(cedolaLorda * giorni / giorniPeriodo);
  const storno = r2(lordo * ((couponTax != null ? couponTax : 12.5) / 100));
  // netto dai due arrotondati, così i tre numeri mostrati tornano fra loro
  return { ...bounds, giorni, giorniPeriodo, lordo, storno, netto: r2(lordo - storno) };
}

// Chiude il menu contestuale del portafoglio.
function closePortfolioContextMenu() {
  document.getElementById('portfolio-ctx-menu')?.remove();
  document.removeEventListener('click', closePortfolioContextMenu);
  document.removeEventListener('contextmenu', closePortfolioContextMenu);
  document.removeEventListener('keydown', _portfolioCtxEsc);
}

// Handler Esc del menu contestuale: nominato (non anonimo) perche'
// closePortfolioContextMenu deve poterlo rimuovere con removeEventListener.
function _portfolioCtxEsc(e) {
  if (e.key === 'Escape') closePortfolioContextMenu();
}

// Menu contestuale (tasto destro) di una posizione: compra/vendi, cedola/dividendo, spesa,
// aggiorna prezzo, storico, modifica, elimina; posizionato al cursore.
window._showPortfolioCtx = (portfolioId, evt) => {
  evt.preventDefault();
  closePortfolioContextMenu();

  const pos    = _portfolioItems.find(i => i.id === portfolioId);
  const isBond = pos?.asset_type === 'bond';
  const hasCoupon = isBond && pos?.coupon_rate > 0 && pos?.maturity_date;

  const menu = document.createElement('div');
  menu.id = 'portfolio-ctx-menu';
  // Nessuna posizione qui: la si calcola dopo l'inserimento, quando il menu ha una dimensione
  // vera (vedi in fondo). max-height serve al caso limite in cui il menu sia più alto della
  // finestra — con lo zoom spinto o una finestra bassa succede — così scorre invece di uscire.
  menu.style.cssText = `position:fixed;z-index:9999;background:var(--bg2);border:1px solid var(--border);
    border-radius:8px;padding:4px 0;min-width:220px;box-shadow:0 4px 16px rgba(0,0,0,.3);
    max-height:calc(100vh - 16px);overflow-y:auto;visibility:hidden;left:0;top:0`;

  const mkItem = (icon, label, cb, danger = false) => {
    const el = document.createElement('div');
    el.style.cssText = `padding:8px 14px;cursor:pointer;font-size:13px;display:flex;align-items:center;gap:8px;${danger?'color:var(--expense)':''}`;
    el.innerHTML = `${icon} ${label}`;
    el.onmouseenter = () => el.style.background = 'var(--bg3)';
    el.onmouseleave = () => el.style.background = '';
    el.onclick = () => { closePortfolioContextMenu(); cb(); };
    return el;
  };

  const mkSep = () => {
    const s = document.createElement('div');
    s.style.cssText = 'border-top:1px solid var(--border);margin:4px 0';
    return s;
  };

  menu.appendChild(mkItem('➕', 'Acquista altro', () => showBuyModal(portfolioId)));
  menu.appendChild(mkItem('➖', 'Vendi',          () => showSellModal(portfolioId)));
  if (hasCoupon) {
    menu.appendChild(mkItem('💰', 'Registra cedola',               () => showCouponModal(portfolioId)));
    menu.appendChild(mkItem('📅', 'Aggiungi cedola a pianificate', () => showAddCouponToScheduled(portfolioId)));
  }
  if (!isBond) {
    menu.appendChild(mkItem('💵', 'Registra dividendo', () => showDividendModal(portfolioId)));
    menu.appendChild(mkItem('💸', 'Registra spesa',     () => showExpenseModal(portfolioId)));
  }
  menu.appendChild(mkItem('🧾', 'Imposta capital gain', () => showTaxModal(portfolioId)));
  menu.appendChild(mkSep());
  menu.appendChild(mkItem('✏️', 'Modifica',  () => showEditPositionModal(portfolioId)));
  menu.appendChild(mkItem('📋', 'Storico',   () => showPortfolioHistory(portfolioId)));
  menu.appendChild(mkSep());
  menu.appendChild(mkItem('🗑️', 'Elimina',  () => deleteStock(portfolioId), true));

  document.body.appendChild(menu);

  // ⚠️ La posizione si calcola SOLO ORA, misurando il menu appena inserito.
  // Prima si usavano due margini fissi (240 di larghezza, 260 di altezza) sottratti alla
  // finestra: ma l'altezza dipende da quante voci ha il menu — un'obbligazione con cedola ne
  // mostra quattro più di un'azione e supera i 300px — quindi facendo tasto destro sulle ultime
  // righe della lista le voci finali (Modifica, Storico, Elimina) restavano fuori schermo,
  // irraggiungibili. Un numero fisso qui è destinato a scadere a ogni voce aggiunta: la misura
  // vera no. `visibility:hidden` fino a qui evita che il menu appaia per un istante in alto a
  // sinistra prima di saltare al suo posto.
  const M = 8;                                   // respiro dal bordo della finestra
  const r = menu.getBoundingClientRect();
  menu.style.left = Math.max(M, Math.min(evt.clientX, window.innerWidth  - r.width  - M)) + 'px';
  menu.style.top  = Math.max(M, Math.min(evt.clientY, window.innerHeight - r.height - M)) + 'px';
  menu.style.visibility = 'visible';

  setTimeout(() => {
    document.addEventListener('click', closePortfolioContextMenu, { once: true });
    document.addEventListener('contextmenu', closePortfolioContextMenu, { once: true });
    // Esc chiude, come nel menu delle transazioni.
    document.addEventListener('keydown', _portfolioCtxEsc);
  }, 0);
};

// Crea una transazione pianificata ricorrente per le cedole di un bond (in base a frequenza/scadenza).
async function showAddCouponToScheduled(portfolioId) {
  const [items, accounts, categories] = await Promise.all([
    api.getPortfolio(), api.getAccounts(), api.getCategories()
  ]);
  const pos = items.find(i => i.id === portfolioId);
  if (!pos) return;

  if (!pos.coupon_rate || !pos.maturity_date) {
    toast('Questo titolo non ha cedola o scadenza configurata', 'error'); return;
  }

  // Mappa frequenza bond → frequenza pianificate
  const freqMap = { annual:'yearly', semiannual:'semiannual', quarterly:'quarterly', monthly:'monthly' };
  const schedFreq = freqMap[pos.coupon_frequency] || 'yearly';

  const regularAccounts  = accounts.filter(a => a.type !== 'investment' && !a.is_closed);
  const incomeCategories = categories.filter(c => c.type === 'income');
  const freqDivisor = { annual:1, semiannual:2, quarterly:4, monthly:12 };
  const div     = freqDivisor[pos.coupon_frequency] || 1;
  const taxRate = pos.coupon_tax ?? 12.5;
  const grossAmt = pos.quantity * (pos.coupon_rate / 100) / div;
  const netAmt   = grossAmt * (1 - taxRate / 100);
  const nextDate = nextCouponDate(pos.maturity_date, pos.coupon_frequency);

  if (!nextDate) {
    toast('Nessuna data cedola futura trovata (titolo già scaduto?)', 'error'); return;
  }

  const body = `
    <div style="background:var(--bg3);border-radius:6px;padding:8px 14px;margin-bottom:14px;font-size:13px">
      <strong>${esc(pos.ticker)}</strong> — ${esc(pos.name)}<br>
      Tasso ${pos.coupon_rate}% · tax ${taxRate}% · ${FREQ_LABELS[schedFreq]||schedFreq}<br>
      <span style="color:var(--txt3);font-size:11px">Lordo ${fmt.currency(grossAmt)} → Netto <strong style="color:var(--income)">${fmt.currency(netAmt)}</strong> per periodo</span>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Prima data pagamento *</label>
        <input type="date" class="form-control" id="cs_start" value="${nextDate}">
      </div>
      <div class="form-group">
        <label class="form-label">Ultima data (scadenza) *</label>
        <input type="date" class="form-control" id="cs_end" value="${pos.maturity_date}">
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Importo netto (€) *</label>
        <input type="text" inputmode="decimal" class="form-control" id="cs_amount" value="${netAmt.toFixed(2)}">
      </div>
      <div class="form-group">
        <label class="form-label">Frequenza *</label>
        <select class="form-control" id="cs_freq">
          ${Object.entries(FREQ_LABELS).map(([v,l])=>`<option value="${v}" ${v===schedFreq?'selected':''}>${l}</option>`).join('')}
        </select>
      </div>
    </div>
    <div class="form-row">
      <div class="form-group">
        <label class="form-label">Accredita su *</label>
        <select class="form-control" id="cs_account">
          <option value="">— Seleziona conto —</option>
          ${regularAccounts.map(a=>`<option value="${a.id}">${esc(a.icon)} ${esc(a.name)}</option>`).join('')}
        </select>
      </div>
      <div class="form-group">
        <label class="form-label">Categoria</label>
        <select class="form-control" id="cs_cat">
          <option value="">— Nessuna —</option>
          ${incomeCategories.map(c=>`<option value="${c.id}">${esc(c.icon||'')} ${esc(c.name)}</option>`).join('')}
        </select>
      </div>
    </div>
    <div class="form-group">
      <label class="form-label">Descrizione</label>
      <input class="form-control" id="cs_desc" value="Cedola ${esc(pos.ticker)}">
    </div>`;

  openModal('Aggiungi cedola a Pianificate', body, async () => {
    const amount    = parseFloat((document.getElementById('cs_amount').value||'').replace(',','.'));
    const accountId = parseInt(document.getElementById('cs_account').value);
    const startDate = document.getElementById('cs_start').value;
    const endDate   = document.getElementById('cs_end').value;
    const catId     = parseInt(document.getElementById('cs_cat').value) || null;
    if (!accountId)           return fieldError('cs_account', 'Seleziona il conto');
    if (!amount || amount<=0) return fieldError('cs_amount',  'Importo non valido');
    if (!startDate)           return fieldError('cs_start',   'Data inizio mancante');
    const data = {
      description:   document.getElementById('cs_desc').value.trim() || `Cedola ${pos.ticker}`,
      amount,
      type:          'income',
      category_id:   catId,
      account_id:    accountId,
      to_account_id: null,
      frequency:     document.getElementById('cs_freq').value,
      start_date:    startDate,
      end_date:      endDate || null,
      is_active:     1,
      color:         null,
      reconciled:    1,
      portfolio_id:  portfolioId,
    };
    try {
      await api.addScheduled(data);
      closeModal();
      toast(`Cedola ${esc(pos.ticker)} aggiunta alle pianificate`);
      // Fa sparire subito sia il badge ⏰ in tabella sia l'eventuale notice di avvio
      // "obbligazioni senza cedola pianificata" (init.js), senza aspettare un refresh completo.
      renderPortfolio();
      _resolveBondNoCoupon(portfolioId);
    } catch(e) { toast(e.message,'error'); }
  });
}
window.showAddCouponToScheduled = showAddCouponToScheduled;

window._setPortfolioTab = _setPortfolioTab;
// Filtra le posizioni per stato (attive/chiuse/tutte) e salva la preferenza.
window._setPortfolioFilter = async (val) => {
  _portfolioActiveOnly = val;
  await api.setSetting('portfolio.active_only', val);
  renderPortfolio();
};
// Filtra le posizioni per tipo (tutte/azioni/obbligazioni).
window._setPortfolioTypeFilter = type => {
  _portfolioTypeFilter = type;
  renderPortfolio();
};
// Cambia colonna/direzione di ordinamento della tabella portafoglio.
window._portfolioSortBy = col => {
  if (_portfolioSort.col === col) _portfolioSort.dir *= -1;
  else _portfolioSort = { col, dir: 1 };
  renderPortfolio();
};
// Annulla un movimento di portafoglio previa conferma (ripristina quantità/prezzo medio lato server).
// Il ticker si ricava da portfolioId: passarlo dall'onclick inline significherebbe
// interpolare testo utente dentro un attributo HTML.
async function deletePortfolioTransactionConfirm(ptId, type, portfolioId) {
  const items  = await api.getPortfolio();
  const ticker = esc(items.find(i => i.id === portfolioId)?.ticker ?? '');
  // Tutti i tipi che possono comparire con la ✕ accanto. 'gain' non ci finisce mai (le righe
  // figlie non si annullano da sole) ma resta per non far apparire la parola inglese se un
  // domani cambiasse; 'dividend' e 'tax' invece capitano davvero.
  const TYPE_IT = { buy: 'acquisto', sell: 'vendita', coupon: 'cedola', dividend: 'dividendo',
                    expense: 'commissione/spesa', tax: 'imposta', gain: 'plusvalenza' };
  const label = TYPE_IT[type] || type;
  const warn = (type === 'buy' || type === 'sell')
    ? `<p style="margin:8px 0 0;font-size:12px;color:var(--txt2)">La quantità di ${ticker} verrà ripristinata.</p>`
    : '';
  openModal(
    'Annulla operazione',
    `<p style="margin:0">Annullare la registrazione di <b>${label}</b> per <b>${ticker}</b>?${warn}</p>`,
    async () => {
      try {
        await api.deletePortfolioTransaction(ptId);
        closeModal();
        toast('Operazione annullata');
        renderPortfolio();
        if (currentPage === 'dashboard') renderDashboard();
      } catch(e) { toast(e.message, 'error'); }
    },
    'Annulla operazione', 'btn-danger'
  );
}
window.deletePortfolioTransactionConfirm = deletePortfolioTransactionConfirm;

// ── Guida "Come funziona" ───────────────────────────────────────────────────
// Il portafoglio è l'unico punto dell'app in cui il denaro non si limita a spostarsi: una
// vendita in utile ne CREA. Da fuori il risultato è controintuitivo — il conto titoli scende
// del solo carico, il guadagno compare come entrata su un conto su cui non è arrivato un
// bonifico — e senza una spiegazione sembra un errore di conti. Questa guida la dà, con i nomi
// veri delle categorie: dopo un rinomina o uno "sposta ed elimina" un testo fisso mentirebbe.
async function showPortfolioHelp() {
  const cats  = await api.getCategories();
  const plus  = sysCat(cats, 'plusvalenze');
  const minus = sysCat(cats, 'minusvalenze');
  const imp   = sysCat(cats, 'imposte_rendite');
  const ced   = sysCat(cats, 'cedole_dividendi');
  const nome  = c => `<b>${c.icon ? esc(c.icon) + ' ' : ''}${esc(c.name)}</b>${c._missing ? ' <span style="color:var(--txt3);font-weight:400">(non ancora creata: nascerà alla prima operazione)</span>' : ''}`;
  // Stato rispetto a budget e report. In rosso solo quando NON è quello consigliato: per le tre
  // categorie di capitale è "fuori", per cedole e dividendi è "dentro" — lì il rosso su "dentro"
  // farebbe sembrare un problema la situazione giusta.
  const budge = (c, fuori = true) => {
    const ok = fuori ? !!c.excluded_from_budget : !c.excluded_from_budget;
    const txt = c.excluded_from_budget ? 'fuori da budget e report' : 'dentro budget e report';
    return `<span style="color:${ok ? 'var(--txt3)' : 'var(--expense)'}">${txt}</span>`;
  };

  const riga = (q, a, b) => `<tr><td style="padding:4px 10px 4px 0;color:var(--txt3);white-space:nowrap">${q}</td>
      <td style="padding:4px 10px 4px 0">${a}</td><td style="padding:4px 0;text-align:right;white-space:nowrap">${b}</td></tr>`;

  const body = `
    <div style="font-size:13px;line-height:1.55">

      <div style="background:var(--bg3);border-radius:8px;padding:12px 14px;margin-bottom:14px">
        <b>Il conto investimenti non è un salvadanaio: è un contenitore.</b><br>
        Quando compri, i soldi non spariscono e non sono una spesa — si spostano dal conto di
        liquidità al conto titoli, come un giroconto fra due tuoi conti. Il saldo del conto
        titoli dice <b>quanto hai pagato</b> per i titoli che hai adesso, commissioni comprese.
        Non dice quanto valgono oggi: quello è il <b>Valore Attuale</b> qui in pagina.
      </div>

      <div style="font-weight:700;margin:16px 0 6px">Un esempio dall'inizio alla fine</div>
      <div style="color:var(--txt2);margin-bottom:8px">Compri 100 quote a 10 € con 10 € di commissione, e le rivendi a 12 € con 5 € di commissione.</div>
      <table style="width:100%;border-collapse:collapse;font-size:12.5px">
        <thead><tr style="background:var(--bg3)">
          <th style="text-align:left;padding:5px 8px">Quando</th>
          <th style="text-align:left;padding:5px 8px">Cosa scrive l'app</th>
          <th style="text-align:right;padding:5px 8px">Importo</th>
        </tr></thead>
        <tbody>
          <tr><td style="padding:5px 8px;border-top:1px solid var(--border)">Acquisto</td>
              <td style="padding:5px 8px;border-top:1px solid var(--border)">giroconto: liquidità → conto titoli <span style="color:var(--txt3)">(commissione compresa)</span></td>
              <td style="padding:5px 8px;border-top:1px solid var(--border);text-align:right">1.010,00 €</td></tr>
          <tr><td style="padding:5px 8px;border-top:1px solid var(--border)">Vendita</td>
              <td style="padding:5px 8px;border-top:1px solid var(--border)">entrata in ${nome(plus)} <b>sul conto titoli</b></td>
              <td style="padding:5px 8px;border-top:1px solid var(--border);text-align:right;color:var(--income)">+185,00 €</td></tr>
          <tr><td style="padding:5px 8px;border-top:1px solid var(--border)">Vendita</td>
              <td style="padding:5px 8px;border-top:1px solid var(--border)">giroconto: conto titoli → liquidità <span style="color:var(--txt3)">(incasso meno commissione)</span></td>
              <td style="padding:5px 8px;border-top:1px solid var(--border);text-align:right">1.195,00 €</td></tr>
          <tr><td style="padding:5px 8px;border-top:1px solid var(--border)">Settimane dopo</td>
              <td style="padding:5px 8px;border-top:1px solid var(--border)">uscita in ${nome(imp)}, sul conto che scegli tu</td>
              <td style="padding:5px 8px;border-top:1px solid var(--border);text-align:right;color:var(--expense)">−48,10 €</td></tr>
        </tbody>
      </table>
      <div class="settings-hint" style="margin-top:8px">
        Sul conto titoli: 1.010 entrati, 185 di plusvalenza, 1.195 usciti → <b>torna esattamente a zero</b>.
        È la prova che i conti tornano: se dopo aver venduto tutto quel conto non è a zero, qualcosa manca.
      </div>

      <div style="font-weight:700;margin:18px 0 6px">Le parole</div>
      <table style="width:100%;border-collapse:collapse">
        ${riga('Plusvalenza', `Il guadagno vero della vendita: quello che incassi <b>meno</b> la commissione, <b>meno</b> quello che avevi pagato. Finisce in ${nome(plus)}.`, budge(plus))}
        ${riga('Minusvalenza', `La stessa cosa quando la vendita è in perdita. Finisce in ${nome(minus)}.`, budge(minus))}
        ${riga('Imposta', `La tassa <b>sul</b> guadagno, non il guadagno: la banca la preleva settimane dopo, spesso cumulata su più vendite. La registri tu quando arriva, col pulsante 🧾 — funziona anche a titolo già venduto. Finisce in ${nome(imp)}.`, budge(imp))}
        ${riga('Cedole e dividendi', `Le rendite periodiche. Finiscono in ${nome(ced)} e restano <b>dentro</b> budget e previsioni: sono ricorrenti, quindi si possono pianificare.`, budge(ced, false))}
        ${riga('Commissione', `Non è una spesa a parte: all'acquisto è dentro il prezzo di carico, alla vendita è già scalata dall'incasso. Registrarla anche come uscita la conterebbe due volte.`, '')}
        ${riga('Rateo<br>(solo obbligazioni)', `L'interesse già maturato che paghi al venditore comprando fra una cedola e l'altra. Esce dal conto ma <b>non</b> entra nel prezzo di carico: se ci entrasse, ogni plusvalenza futura risulterebbe sottostimata di quell'importo. Torna con la prima cedola che incassi, tassata per intero.`, '')}
        ${riga('Storno<br>tassazione rateo', `Alla cedola successiva la banca trattiene l'imposta su <b>tutto</b> l'importo, compresa la parte che ti sta solo restituendo il rateo: per compensare, all'acquisto ti accredita lo storno (rateo lordo × aliquota). Quello che paghi davvero è quindi il <b>rateo netto</b>, ed è il numero da mettere nel campo — l'app te lo calcola.`, '')}
      </table>
      <div class="settings-hint" style="margin-top:8px">
        Plusvalenze, minusvalenze e imposte stanno fuori da budget, medie e Salute Finanziaria di proposito:
        sono eventi di capitale, grossi e imprevedibili, e dentro una media falserebbero tutto il resto.
      </div>

      <div style="font-weight:700;margin:18px 0 6px">Se tocchi queste categorie non rompi niente</div>
      <div style="color:var(--txt2);margin-bottom:8px">
        L'app non le riconosce dal nome ma da un contrassegno invisibile che sta sulla riga: <b>il contrassegno segue i movimenti</b>.
      </div>
      <table style="width:100%;border-collapse:collapse">
        ${riga('Rinomini,<br>cambi icona o colore', 'Non succede niente: l\'app continua a scrivere lì.', '')}
        ${riga('Elimini una<br>categoria vuota', 'Sparisce, e la prossima operazione su titoli la ricrea da zero.', '')}
        ${riga('«Sposta ed elimina»<br>su un\'altra categoria', 'I movimenti si spostano <b>e con loro il ruolo</b>: da lì in poi l\'app scriverà nella categoria che hai scelto, accanto allo storico. Non ne nasce una nuova.', '')}
        ${riga('Elimini la categoria<br>principale che la contiene', 'Stessa cosa: l\'app ti obbliga comunque a dire dove spostare tutto.', '')}
      </table>
      <div class="settings-hint" style="margin-top:8px">
        ⚠️ L'unica conseguenza da guardare è il budget: se sposti le plusvalenze su una categoria
        <b>non</b> esclusa, da quel momento entrano in medie, previsioni e Salute Finanziaria.
        Il modale di eliminazione te lo dice al momento della scelta.
      </div>

      <div style="font-weight:700;margin:18px 0 6px">La sola cosa che l'app non ti lascia fare</div>
      <div style="color:var(--txt2)">
        Cancellare o cambiare l'importo di acquisti, vendite e plusvalenze <b>dalla pagina Transazioni</b>.
        Da lì si toglierebbe una sola delle scritture di un'operazione che ne ha tre, e i conti non
        tornerebbero più — senza nessun segnale. Si annulla l'operazione intera dalla scheda del
        titolo (tasto destro → Storico, oppure la ✕ nella scheda Storico): quella rimette a posto
        quantità, prezzo medio, saldi e categorie tutti insieme.
      </div>
    </div>`;

  openModal('Come funziona il portafoglio', body, null, '', '', 'modal-wide');
}
window.showPortfolioHelp = showPortfolioHelp;

window.showBuyModal         = showBuyModal;
window.showSellModal        = showSellModal;
window.showCouponModal      = showCouponModal;
window.showExpenseModal     = showExpenseModal;
window.showTaxModal         = showTaxModal;
window.showPortfolioHistory = showPortfolioHistory;
// Aggiorna i prezzi correnti di tutte le posizioni con ISIN/ticker via scraping online (Borsa Italiana),
// segnando per ciascuna l'esito (ok/fail) nello stato dei prezzi.
async function refreshPortfolioPrices() {
  const btn = document.getElementById('btnRefreshPrices');
  const items = (_portfolioItems || [])
    .filter(i => _portfolioActiveOnly === 'active' ? i.quantity > 0 : _portfolioActiveOnly === 'closed' ? i.quantity === 0 : true)
    .filter(i => _portfolioTypeFilter === 'all' ? true : (i.asset_type || 'equity') === _portfolioTypeFilter);
  if (!items.length) { toast('Nessun titolo da aggiornare', 'info'); return; }

  if (btn) {
    btn.style.minWidth = btn.offsetWidth + 'px';
    btn.disabled = true;
  }
  let updated = 0, failed = 0;

  for (const item of items) {
    if (btn) btn.textContent = `⏳ ${updated + failed + 1}/${items.length}`;
    try {
      const res = await api.fetchOnlinePrice(item.ticker);
      await api.updateStockPrice(item.id, res.price);
      _portfolioPriceStatus[item.id] = 'ok';
      updated++;
    } catch(e) {
      _portfolioPriceStatus[item.id] = 'fail';
      failed++;
      console.warn('Prezzo non aggiornato per', item.ticker, ':', e.message);
    }
  }

  await renderPortfolio();
  const msg = failed === 0
    ? `Aggiornati ${updated} titoli`
    : `Aggiornati ${updated}, non trovati ${failed}`;
  toast(msg, failed > 0 ? 'warning' : 'success');
}

// Aggiorna manualmente il prezzo corrente di una posizione (input inline).
window.updateStockPrice = async (id, val) => {
  const normalized = String(val).trim().replace(',', '.');
  const price = parseFloat(normalized);
  if (isNaN(price) || price < 0) return;
  try {
    await api.updateStockPrice(id, price);
    await renderPortfolio();
  }
  catch(e) { toast(e.message,'error'); }
};
// Elimina un titolo e TUTTO ciò che ha prodotto, mostrando prima cosa sparirà.
//
// ⚠️ Fino alla 1.25.15 cancellava la sola scheda e le transazioni restavano — con la
// motivazione, giusta, che sono movimenti di denaro veri. Il guaio stava altrove: insieme alla
// scheda spariva `portfolio_transactions`, cioè l'UNICO legame fra quelle transazioni e il
// titolo, e nessuno poteva più dire a cosa si riferissero. Ora l'app annulla le operazioni una
// per una (stessa logica dell'annullamento singolo) e i saldi tornano dov'erano prima del primo
// acquisto: proprio perché i conti si muovono, il modale dice PRIMA di quanto e su quali.
window.deleteStock = async id => {
  let prev;
  try { prev = await api.getPortfolioDeletionPreview(id); }
  catch (e) { toast('Anteprima non disponibile: ' + (e?.message || e), 'error'); return; }

  const txs = prev.transactions || [];
  const eff = prev.effects || [];
  const qty = Number(prev.quantity) || 0;

  const rows = txs.map(t => `<tr>
      <td style="white-space:nowrap">${fmt.date(t.date)}</td>
      <td>${esc(t.description || '')}</td>
      <td class="text-right" style="white-space:nowrap">${fmt.currency(Math.abs(Number(t.amount) || 0))}</td>
    </tr>`).join('');

  // Il conto investimenti non ha un "delta": il suo saldo è il valore di mercato delle posizioni
  // (vedi getAccounts lato Java), quindi non si sposta di un importo — sparisce col titolo.
  const effRows = eff.map(e => {
    const d = Number(e.delta) || 0;
    const isInv = e.tipo === 'investment';
    const col = isInv ? 'var(--txt2)' : (d >= 0 ? 'var(--income)' : 'var(--expense)');
    const val = isInv ? 'si azzera con la posizione' : `${d >= 0 ? '+' : '−'} ${fmt.currency(Math.abs(d))}`;
    return `<tr><td>${esc(e.nome)}</td>
      <td class="text-right" style="white-space:nowrap;color:${col}">${val}</td></tr>`;
  }).join('');

  const body = `
    <p style="margin:0 0 10px">Verranno eliminati <b>${esc(prev.ticker || '')}</b> ${esc(prev.name || '')},
      le sue <b>${prev.operations}</b> operazioni e le <b>${txs.length}</b> transazioni che hanno generato.</p>
    ${qty > 0 ? `<div style="background:var(--bg3);border-left:3px solid var(--expense);padding:8px 12px;margin-bottom:10px;font-size:12px">
      ⚠️ Possiedi ancora <b>${qty}</b> di questo titolo. Eliminandolo annulli anche gli acquisti,
      quindi il denaro speso torna sul conto da cui era uscito.</div>` : ''}
    ${txs.length ? `<div class="table-wrap" style="max-height:220px;overflow:auto;margin-bottom:12px">
      <table style="font-size:12px"><thead><tr>
        <th>Data</th><th>Descrizione</th><th class="text-right">Importo</th>
      </tr></thead><tbody>${rows}</tbody></table></div>` : ''}
    ${effRows ? `<div style="font-size:12px;font-weight:600;margin-bottom:4px">Come si muovono i conti</div>
      <div class="table-wrap" style="margin-bottom:12px"><table style="font-size:12px"><tbody>${effRows}</tbody></table></div>` : ''}
    <p style="margin:0;font-size:12px;color:var(--txt2)">Non è annullabile dall'app: si recupera solo da un backup.</p>`;

  openModal('Elimina definitivamente', body, async () => {
    const res = await api.deletePortfolioItem(id);
    toast(`Titolo eliminato — ${res?.operations_undone ?? 0} operazioni annullate, `
        + `${res?.transactions_deleted ?? 0} transazioni rimosse`);
    renderPortfolio();
  }, 'Elimina tutto', 'btn-danger');
};
