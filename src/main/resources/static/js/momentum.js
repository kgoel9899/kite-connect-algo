// Momentum buy and sell trade tables: read /api/momentum/status and /api/momentum/positions every 5 seconds.

function momentumCell(text, className) {
  const td = document.createElement('td');
  td.textContent = text;
  if (className) td.className = className;
  return td;
}

function momentumPnlClass(pnl) {
  if (pnl > 0) return 'pnl-cell pnl-positive';
  if (pnl < 0) return 'pnl-cell pnl-negative';
  return 'pnl-cell pnl-neutral';
}

function momentumTime(ms) {
  if (!ms) return '';
  return new Date(ms).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false });
}

function momentumNum(x) {
  return (x === null || x === undefined || x === 0) ? '' : Number(x).toFixed(2);
}

// Fills one side's table (buy or sell) and its summary: trade count, wins and losses, PnL.
function fillMomentumTable(tableId, summaryId, positions, label) {
  const tbody = document.querySelector(`#${tableId} tbody`);
  const summary = document.getElementById(summaryId);
  if (!tbody) return;
  let pnl = 0, open = 0, wins = 0, losses = 0, tightPnl = 0;
  positions.forEach(p => {
    pnl += p.pnl || 0;
    tightPnl += p.tightPnl || 0;
    if (p.status === 'CLOSED') {
      if ((p.pnl || 0) > 0) wins++;
      else if ((p.pnl || 0) < 0) losses++;
    } else {
      open++;
    }
  });
  if (summary) {
    summary.textContent = `· ${positions.length} trades, ${open} open, ${wins} won, ${losses} lost · PnL ${pnl.toFixed(2)}`
        + ` · tight-stop PnL ${tightPnl.toFixed(2)}`;
    summary.className = momentumPnlClass(pnl).replace('pnl-cell ', '');
  }
  tbody.replaceChildren();
  positions.forEach(p => {
    const tr = document.createElement('tr');
    const closed = p.status === 'CLOSED';
    tr.appendChild(momentumCell(momentumTime(p.openedAtMillis)));
    tr.appendChild(momentumCell(p.symbol));
    tr.appendChild(momentumCell(p.qty));
    tr.appendChild(momentumCell(momentumNum(p.entryPrice)));
    tr.appendChild(momentumCell(p.stopTrigger ? `${momentumNum(p.stopTrigger)} (${p.stopPct}%)` : ''));
    tr.appendChild(momentumCell(momentumNum(closed ? p.exitPrice : p.lastPrice)));
    tr.appendChild(momentumCell((closed && p.exitReason ? `CLOSED: ${p.exitReason}` : p.status)
        + (p.afterLossLimit ? ' · after loss limit' : '')));
    tr.appendChild(momentumCell(Number(p.pnl || 0).toFixed(2), momentumPnlClass(p.pnl || 0)));
    // the paper-only companion trade with the tighter stop
    tr.appendChild(momentumCell(!p.tightUsed ? ''
        : p.tightOpen ? `${momentumNum(p.tightStopTrigger)} (${p.tightStopPct}%)`
        : `CLOSED at ${momentumNum(p.tightExitPrice)}: ${p.tightExitReason || ''}`));
    tr.appendChild(momentumCell(p.tightUsed ? Number(p.tightPnl || 0).toFixed(2) : '',
        p.tightUsed ? momentumPnlClass(p.tightPnl || 0) : ''));
    tbody.appendChild(tr);
  });
  if (positions.length === 0) {
    const tr = document.createElement('tr');
    const td = momentumCell(`No ${label} trades yet today`);
    td.colSpan = 10;
    tr.appendChild(td);
    tbody.appendChild(tr);
  }
}

async function loadMomentumTrades() {
  const summary = document.getElementById('momentumSummary');
  if (!summary) return;
  try {
    const [statusRes, posRes] = await Promise.all([fetch('/api/momentum/status'), fetch('/api/momentum/positions')]);
    const status = await statusRes.json();
    setMomentumLiveButton(status.mode === 'live');
    const positions = await posRes.json();

    let total = 0, tightTotal = 0;
    positions.forEach(p => { total += p.pnl || 0; tightTotal += p.tightPnl || 0; });
    summary.textContent = `${String(status.mode).toUpperCase()} mode · watching ${status.universe} stocks · `
        + `${status.open} open · ${status.tradesToday} trades today · PnL ${total.toFixed(2)}`
        + (status.tightInitialStopPct > 0 ? ` · ${status.tightInitialStopPct}% tight-stop PnL ${tightTotal.toFixed(2)}` : '')
        + (status.paperLossLimitHitAt
            ? ` · loss limit of ${status.maxDailyLoss} reached at ${momentumTime(status.paperLossLimitHitAt)}:`
              + ` PnL ${Number(status.pnlBeforeLossLimit).toFixed(2)} up to then,`
              + ` ${Number(status.pnlAfterLossLimit).toFixed(2)} from ${status.tradesAfterLossLimit} trades after`
            : '')
        + (status.paused ? ` · PAUSED: ${status.pauseReason}` : '')
        + (status.squaredOff ? ' · squared off for the day' : '');

    positions.sort((a, b) => (b.openedAtMillis || 0) - (a.openedAtMillis || 0));
    const isSell = p => String(p.side).toUpperCase().startsWith('S');
    fillMomentumTable('momentumBuyLog', 'momentumBuySummary', positions.filter(p => !isSell(p)), 'buy');
    fillMomentumTable('momentumSellLog', 'momentumSellSummary', positions.filter(isSell), 'sell');
  } catch (err) {
    summary.textContent = 'Could not load momentum trades: ' + err;
  }
}

loadMomentumTrades();
setInterval(loadMomentumTrades, 5000);

// "Enable momentum trading in real life" button. Momentum starts in paper mode after every restart.
function setMomentumLiveButton(live) {
  const btn = document.getElementById('momentumLive');
  if (!btn) return;
  btn.dataset.live = live ? 'true' : 'false';
  btn.textContent = live ? 'Switch momentum back to paper trading' : 'Enable momentum trading in real life';
}

// The ❌ next to "Momentum Trades": closes every open momentum trade and drops waiting entries.
// New signals keep trading; the API's exit-all with no parameter also stops new trades.
function closeAllMomentumTrades() {
  if (!confirm('Close ALL open momentum trades and cancel waiting entries? New signals will still be traded.')) return;
  fetch('/api/momentum/exit-all?stopNewTrades=false', { method: 'POST' })
    .then(res => {
      if (!res.ok) return res.text().then(msg => { throw new Error(msg || res.status); });
      alert('Closing all momentum trades.');
      loadMomentumTrades();
    })
    .catch(err => alert('Failed to close momentum trades: ' + err.message));
}

function toggleMomentumLive() {
  const btn = document.getElementById('momentumLive');
  const goLive = btn.dataset.live !== 'true';
  if (goLive && !confirm('New momentum trades will place REAL orders in your Kite account. Enable it?')) return;
  btn.disabled = true;
  fetch('/api/momentum/live?enabled=' + goLive, { method: 'POST' })
    .then(res => {
      if (!res.ok) return res.text().then(msg => { throw new Error(msg || res.status); });
      return res.json();
    })
    .then(status => {
      setMomentumLiveButton(status.mode === 'live');
      alert(status.mode === 'live' ? 'Momentum is now trading for real.' : 'Momentum is back to paper trading.');
    })
    .catch(err => alert('Error: ' + err.message))
    .finally(() => { btn.disabled = false; });
}
