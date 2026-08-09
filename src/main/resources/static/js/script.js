const lotSizes = {
  NIFTY: 65,
  SENSEX: 20,
  BANKEX: 30,
  BANKNIFTY: 30,
  MIDCPNIFTY: 120
};

const strikeSteps = {
  NIFTY: 50,
  BANKNIFTY: 100,
  MIDCPNIFTY: 25,
  SENSEX: 100,
  BANKEX: 100
};

function onIndexChange() {
  const index = document.getElementById('indexSelect').value;
  const lotSize = lotSizes[index];

  // Update quantity fields in all legs to match the new lot size
  document.querySelectorAll('.qtyInput').forEach(input => {
    let currentQty = parseInt(input.value);
    let multiplier = Math.max(1, Math.round(currentQty / lotSize)); // Avoid < 1
    input.value = lotSize * multiplier;
  });
}

function addLeg() {
  const index = document.getElementById('indexSelect').value;
  const lotSize = lotSizes[index];
  const strikeStep = strikeSteps[index];

  const legRow = document.createElement("div");
  legRow.className = "leg-row";

  legRow.innerHTML = `
    <select class="expiryTypeSelect">
      <option value="" selected>Select Expiry</option>
      <option value="Today">Today</option>
      <option value="Weekly">Weekly</option>
      <option value="Monthly">Monthly</option>
    </select>
    <select class="optionType">
      <option value="CE">CE</option>
      <option value="PE">PE</option>
    </select>
    <select class="positionType">
      <option value="SELL">SELL</option>
      <option value="BUY">BUY</option>
    </select>
    <input type="number" class="spotPriceInput width-100" placeholder="Spot Price" />
    <input type="number" class="slInput width-100" placeholder="SL ₹ (optional)" />
    <div>
      <button type="button" onclick="adjustQty(this, -1)">-</button>
      <input type="number" class="qtyInput" value="${lotSize}" readonly />
      <button type="button" onclick="adjustQty(this, 1)">+</button>
    </div>
    <span class="remove-leg" onclick="this.parentElement.remove()">🗑️</span>
  `;
  document.getElementById("legsContainer").appendChild(legRow);
}

function adjustQty(button, delta) {
  const index = document.getElementById('indexSelect').value;
  const lotSize = lotSizes[index];
  const input = button.parentElement.querySelector(".qtyInput");
  let value = parseInt(input.value) + delta * lotSize;
  if (value < lotSize) value = lotSize;
  input.value = value;
}

function submitTrade(isReal) {
  const legs = [];
  const rows = document.querySelectorAll('.leg-row');
  let qtySet = new Set();
  let expirySet = new Set();
  let optionTypeSet = new Set();

  for (const row of rows) {
    const expiryType = row.querySelector('.expiryTypeSelect').value;
    if (!expiryType) {
      alert("Please select expiry for all legs.");
      return; // exits the whole function
    }
    expirySet.add(expiryType);

    const type = row.querySelector('.optionType').value;
    optionTypeSet.add(type);

    const position = row.querySelector('.positionType').value;
    const spotPrice = parseInt(row.querySelector('.spotPriceInput').value);
    const quantity = parseInt(row.querySelector('.qtyInput').value);
    qtySet.add(quantity);

    const sl = row.querySelector('.slInput').value.trim();

    if (isNaN(spotPrice)) {
      alert("Please enter spot price for all legs.");
      return;
    }

    const leg = { expiryType, type, position, spotPrice, quantity };
    if (sl !== "") {
      const slValue = parseFloat(sl);
      if (isNaN(slValue) || slValue < 0) {
        alert("Invalid Leg SL value.");
        return;
      }
      leg.stopLossRupees = slValue;
    }
    legs.push(leg);
  }

  if (legs.length === 0) {
    alert("Add at least one leg");
    return;
  }

  // Check if expiries differ
  if (expirySet.size > 1) {
    const proceed = confirm("Expiry selections are not the same across all legs. Do you want to continue?");
    if (!proceed) {
      alert("Please select same expiry for all legs.");
      return;
    }
  }

  // Check if quantities differ
  if (qtySet.size > 1) {
    const proceed = confirm("Quantities are not the same across all legs. Do you want to continue?");
    if (!proceed) {
      alert("Please select same qty for all legs.");
      return; // Stop if user says No
    }
  }

  // Check if option types are the same
  if (rows.length > 1 && optionTypeSet.size === 1) {
    const proceed = confirm("Option types (CE/PE) are the same across all legs. Do you want to continue?");
    if (!proceed) {
      alert("Please select different option types.");
      return;
    }
  }

  const index = document.getElementById('indexSelect').value;
  const isIntraday = document.getElementById('intradayCheckbox').checked;
  const isStraddle = document.getElementById('straddleCheckbox').checked;
  const isStrangle = document.getElementById('strangleCheckbox').checked;
  const tradeTpValue = document.getElementById('tradeTP').value.trim();
  let tradeTakeProfitRupees = null;
  if (tradeTpValue !== "") {
    const value = parseFloat(tradeTpValue);
    if (isNaN(value) || value < 0) {
      alert("Invalid Target Profit value.");
      return;
    }
    tradeTakeProfitRupees = value;
  }
  const tradeSlValue = document.getElementById('tradeSL').value.trim();
  let tradeStopLossRupees = null;
  if (tradeSlValue !== "") {
    const value = parseFloat(tradeSlValue);
    if (isNaN(value) || value < 0) {
      alert("Invalid SL value.");
      return;
    }
    tradeStopLossRupees = value;
  }

  const tradeTrailProfitValue = document.getElementById('tradeTrailProfit').value.trim();
  let tradeTrailProfitRupees = null;
  if (tradeTrailProfitValue !== "") {
    const value = parseFloat(tradeTrailProfitValue);
    if (isNaN(value) || value < 0) {
      alert("Invalid Trail Profit value.");
      return;
    }
    tradeTrailProfitRupees = value;
  }

  const tradeTrailSlValue = document.getElementById('tradeTrailSl').value.trim();
  let tradeTrailSlRupees = null;
  if (tradeTrailSlValue !== "") {
    const value = parseFloat(tradeTrailSlValue);
    if (isNaN(value) || value < 0) {
      alert("Invalid Trail SL value.");
      return;
    }
    tradeTrailSlRupees = value;
  }

  const requestPayload = {
    index: index,
    legs: legs,
    real: isReal,
    intraday: isIntraday,
    straddle: isStraddle,
    strangle: isStrangle,
    takeProfitRupees: tradeTakeProfitRupees,
    stopLossRupees: tradeStopLossRupees,
    trailProfitRupees: tradeTrailProfitRupees,
    trailSlRupees: tradeTrailSlRupees
  };

  fetch('/api/strategy/execute', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(requestPayload)
  })
    .then(response => {
      return response.text().then(msg => {
        if (response.ok) {
          alert("Success: " + msg);
//          // Force UI refresh immediately
//          await updateData();
        } else {
          alert("Error: " + msg);
        }
      });
    })
    .catch(error => {
      alert("Error submitting trade.");
    });
}

function stopBnfStraddle() {
  const btn = document.getElementById("stopBnfStraddle");
  btn.disabled = true; // disable immediately

  fetch('/api/strategy/stop-bnf-straddle', {
    method: 'POST'
  })
    .then(res => {
      if (!res.ok) {
        return res.text().then(msg => {
          alert("Failed to stop it: " + msg);
          btn.disabled = false; // re-enable if failure
        });
      }
      return res.text();
    })
    .then(msg => {
      if (msg) {
        alert("Stopped it: " + msg);
      }
    })
    .catch(err => {
      alert("Error: " + err);
      btn.disabled = false; // re-enable if error
    });
}

// Reflects the momentum switch. Real mode is styled loudly on purpose: it is the one
// button on this page that can move actual money.
function renderMomentumButton(enabled) {
  const btn = document.getElementById("momentumRealOrders");
  if (!btn) return;
  btn.dataset.enabled = enabled ? "true" : "false";
  btn.textContent = enabled
    ? "Momentum: REAL ORDERS LIVE (click to stop)"
    : "Momentum: PAPER (click to enable REAL orders)";
  btn.style.backgroundColor = enabled ? "#c0392b" : "";
  btn.style.color = enabled ? "#fff" : "";
}

function toggleMomentumRealOrders() {
  const btn = document.getElementById("momentumRealOrders");
  const enabling = btn.dataset.enabled !== "true";

  if (enabling && !confirm(
      "Enable REAL momentum orders?\n\n" +
      "Orders will be sent to Kite from the next signal. " +
      "Positions already simulated will NOT be converted to real ones.")) {
    return;
  }

  btn.disabled = true;
  fetch('/api/strategy/momentum-real-orders?enabled=' + enabling, { method: 'POST' })
    .then(res => {
      if (!res.ok) {
        return res.text().then(msg => { alert("Failed to switch momentum mode: " + msg); });
      }
      return res.text().then(msg => {
        renderMomentumButton(enabling);
        alert(msg);
      });
    })
    .catch(err => alert("Error: " + err))
    .finally(() => { btn.disabled = false; });
}

function paperEmaSell() {
  const btn = document.getElementById("paperEmaSell");
  btn.disabled = true; // disable immediately

  fetch('/api/strategy/paper-ema-sell', {
    method: 'POST'
  })
    .then(res => {
      if (!res.ok) {
        return res.text().then(msg => {
          alert("Failed to set paper ema sell: " + msg);
          btn.disabled = false; // re-enable if failure
        });
      }
      return res.text();
    })
    .then(msg => {
      if (msg) {
        alert("Done: " + msg);
      }
    })
    .catch(err => {
      alert("Error: " + err);
      btn.disabled = false; // re-enable if error
    });
}

function login() {
  window.location.href = '/api/strategy/login';
}

function checkAuth() {
  const urlParams = new URLSearchParams(window.location.search);
  if (urlParams.has('login')) {
    document.getElementById('authStatus').textContent =
      urlParams.get('login') === 'success' ? 'Authenticated successfully!' : 'Authentication failed';
  }
}

let stompClient = null;

function connectWebSocket() {
  const socket = new SockJS('/ws');
  stompClient = Stomp.over(socket);

<!--      to disable verbose debugging -->
  stompClient.debug = () => {};

  stompClient.connect({}, () => {
    stompClient.subscribe(`/topic/auth-status`, (message) => {
      const status = JSON.parse(message.body);
      if (status.authenticated) {
        document.getElementById('authStatus').textContent = 'Authenticated via WebSocket!';
        document.querySelectorAll(".btn-requires-auth").forEach(btn => btn.disabled = false);
        updateData();
      }
    });

    stompClient.subscribe(`/topic/btn-status`, (message) => {
      const status = JSON.parse(message.body);
      if (status.stopBnfStraddle) {
        document.getElementById("stopBnfStraddle").disabled = true;
      }
      if (status.paperEmaSell) {
        document.getElementById("paperEmaSell").disabled = true;
      }
      if (status.momentumRealOrders !== undefined) {
        renderMomentumButton(status.momentumRealOrders);
      }
    });

    stompClient.subscribe('/topic/trades', (message) => {
      const trade = JSON.parse(message.body);
      updateTradeTable(trade);
    });

    stompClient.subscribe('/topic/trade-pnl', (message) => {
      const trade = JSON.parse(message.body);
      updateTradePnl(trade);
    });

    stompClient.subscribe('/topic/live-index-quotes', (message) => {
      const quotes = JSON.parse(message.body);
      for (const [symbol, ltp] of Object.entries(quotes)) {
        if (symbol === "NIFTY 50") {
          document.getElementById("niftyPrice").textContent = ltp;
        }
        if (symbol === "SENSEX") {
          document.getElementById("sensexPrice").textContent = ltp;
        }
        if (symbol === "BANKNIFTY") {
          document.getElementById("bankNiftyPrice").textContent = ltp;
        }
        if (symbol === "MIDCPNIFTY") {
          document.getElementById("midcpNiftyPrice").textContent = ltp;
        }
        if (symbol === "BANKEX") {
          document.getElementById("bankexPrice").textContent = ltp;
        }
      }
    });

    stompClient.send("/app/client-ready", {}, {});
  });
}

function renderTradeActions(trade) {
  const row = document.getElementById(`trade-${trade.tradeId}`);
  if (!row) return;
  const actionsCell = row.querySelector('td:last-child');
  if (!actionsCell) return;

  actionsCell.innerHTML = '';

  function makeField(labelText, value) {
    const row = document.createElement('div');
    row.className = 'action-field';

    const label = document.createElement('label');
    label.className = 'action-label';
    label.textContent = labelText;

    const input = document.createElement('input');
    input.type = 'number';
    input.className = 'action-input';
    // keep empty string for null/undefined, otherwise show the actual value (so 0 is visible)
    input.value = (value === null || value === undefined) ? '' : String(value);

    row.appendChild(label);
    row.appendChild(input);
    return { row, input };
  }

  function makeCheckbox(labelText, checked, shouldDisable) {
    const row = document.createElement('div');
    row.className = 'action-field';

    const label = document.createElement('label');
    label.className = 'action-label';

    const input = document.createElement('input');
    input.type = 'checkbox';

    // true -> checked, everything else -> unchecked
    input.checked = checked === true;

    // disable if shouldDisable is true
    input.disabled = shouldDisable === true;

    label.appendChild(input);
    label.appendChild(document.createTextNode(' ' + labelText));
    row.appendChild(label);

    return { row, input };
  }

  const quickActions = document.createElement('div');
  quickActions.className = 'quick-actions';

  const exitBtn = document.createElement('button');
  exitBtn.textContent = "❌";
  exitBtn.addEventListener('click', () => {
    exitTrade(trade.tradeId);
  });

  const deleteBtn = document.createElement('button');
  deleteBtn.textContent = "🗑️";
  deleteBtn.addEventListener('click', () => {
    deleteTrade(trade.tradeId);
  });

  quickActions.appendChild(exitBtn);
  quickActions.appendChild(deleteBtn);

  // append quick actions first
  actionsCell.appendChild(quickActions);

  // if this is NOT a real trade, stop here (only exit/delete visible)
  if (!trade.real) {
    return;
  }

  // Otherwise render the full editor
  const takeProfit = makeField('TP ₹', trade.takeProfitRupees);
  const stopLoss   = makeField('SL ₹', trade.stopLossRupees);
  const trailProfit= makeField('Trail Every ₹', trade.trailProfitRupees);
  const trailSl    = makeField('Trail SL ₹', trade.trailSlRupees);
  const straddleChk= makeCheckbox('Is Straddle Trade', trade.straddle, true);
  const strangleChk= makeCheckbox('Is Strangle Trade', trade.strangle);

  const wrapper = document.createElement('div');
  wrapper.className = 'actions-editor';
  wrapper.appendChild(takeProfit.row);
  wrapper.appendChild(stopLoss.row);
  wrapper.appendChild(trailProfit.row);
  wrapper.appendChild(trailSl.row);
  wrapper.appendChild(straddleChk.row);
  wrapper.appendChild(strangleChk.row);

  // Save + Cancel buttons
  const btnRow = document.createElement('div');
  btnRow.className = 'btn-row';

  const saveBtn = document.createElement('button');
  saveBtn.className = 'save-trade-btn';
  saveBtn.textContent = 'Save';

  const cancelBtn = document.createElement('button');
  cancelBtn.className = 'cancel-trade-btn';
  cancelBtn.textContent = 'Cancel';

  const statusSpan = document.createElement('span');
  statusSpan.className = 'trade-save-status';

  btnRow.appendChild(saveBtn);
  btnRow.appendChild(cancelBtn);
  btnRow.appendChild(statusSpan);
  wrapper.appendChild(btnRow);

  actionsCell.appendChild(wrapper);

  function readNum(inp) {
    return parseFloat(inp.value);
  }

  // Save handler
  saveBtn.addEventListener('click', async () => {
    saveBtn.disabled = true;
    statusSpan.textContent = '';

    const requestPayload = {
      takeProfitRupees:  readNum(takeProfit.input),
      stopLossRupees:    readNum(stopLoss.input),
      trailProfitRupees: readNum(trailProfit.input),
      trailSlRupees:     readNum(trailSl.input),
      straddle:          straddleChk.input.checked,
      strangle:          strangleChk.input.checked
    };

    try {
      const resp = await fetch(`/api/strategy/update-trade/${encodeURIComponent(trade.tradeId)}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(requestPayload)
      });

      if (!resp.ok) {
        const txt = await resp.text().catch(() => resp.statusText || 'Unknown error');
        throw new Error(txt || `HTTP ${resp.status}`);
      }

      statusSpan.textContent = "Saved";
      setTimeout(() => statusSpan.textContent = "", 2000);
      refreshTrade(trade.tradeId);
    } catch (err) {
      statusSpan.textContent = 'Error';
    } finally {
      saveBtn.disabled = false;
    }
  });

  // Cancel handler -> re-fetch trade and re-render
  cancelBtn.addEventListener('click', () => {
    refreshTrade(trade.tradeId);
  });
}

function updateTradePnl(trade) {
  const rowId = `trade-${trade.tradeId}`;
  const row = document.getElementById(rowId);
  if (!row) return; // Row not yet created

  const pnlCell = row.querySelector(".pnl-cell");
  if (!pnlCell) return;

  const pnlClass =
    trade.pnl > 0 ? "pnl-positive" :
    trade.pnl < 0 ? "pnl-negative" :
    "pnl-neutral";

  pnlCell.classList.remove("pnl-positive", "pnl-negative", "pnl-neutral");
  pnlCell.classList.add(pnlClass);
  const refreshIcon = pnlCell.querySelector(".refresh-icon");
  pnlCell.innerHTML = `
    ₹ ${trade.pnl?.toFixed(2) ?? '0.00'}
  `;
  if (refreshIcon) {
    pnlCell.appendChild(refreshIcon);
  }
}

function updateTradeTable(trade) {
  const rowId = `trade-${trade.tradeId}`;
  let row = document.getElementById(rowId);

  const legsHtml = trade.legs.map((leg, index) => {
    const isExited = leg.exitPrice !== null && leg.exitPrice !== 0;
    return `
      <div class="leg-line ${isExited ? 'exited-leg' : ''}">
        <span class="leg-text">${leg.buysell} ${leg.symbol} @ ${leg.entryPrice}${isExited ? ' → ' + leg.exitPrice : ''} Qty: ${leg.qty}</span>
        ${!isExited ? `<span class="exit-icon" onclick="closeLeg('${trade.tradeId}', ${index})">❌</span>` : ''}
      </div>`;
  }).join('');

  const pnlClass =
    trade.pnl > 0 ? "pnl-positive" :
    trade.pnl < 0 ? "pnl-negative" :
    "pnl-neutral";

  const newRowContent = `
    <td>${trade.entryTimestamp}</td>
    <td>${trade.tradeId}</td>
    <td class="leg-cell">${legsHtml}</td>
    <td class="pnl-cell ${pnlClass}">
      ₹ ${trade.pnl?.toFixed(2) ?? '0.00'}
      <span class="refresh-icon" onclick="refreshTrade('${trade.tradeId}')" title="Refresh PnL">🔄</span>
    </td>
    <td></td>
  `;

  if (row) {
    row.innerHTML = newRowContent;
  } else {
    row = document.createElement("tr");
    row.id = rowId;
    row.innerHTML = newRowContent;
    document.querySelector("#tradeLog tbody").prepend(row);
  }
  renderTradeActions(trade);
}

function refreshTrade(tradeId) {
  fetch(`/api/strategy/trade/${tradeId}`)
    .then(res => {
      if (!res.ok) {
        alert("Trade not found");
        throw new Error(`HTTP ${res.status}`);
      }
      return res.json();
    })
    .then(trade => {
      updateTradeTable(trade);
    })
    .catch(err => {
    });
}

function closeLeg(tradeId, legIndex) {
  if (!confirm("Are you sure you want to close this leg?")) return;

  fetch(`/api/strategy/exit-leg?tradeId=${tradeId}&legIndex=${legIndex}`, {
    method: 'POST'
  })
    .then(res => {
      if (res.ok) {
        alert("Leg exited");
      } else {
        alert("Failed to exit leg");
      }
    })
    .catch(err => {
      alert("Error exiting leg");
    });
}

function exitTrade(tradeId) {
  if (!confirm("Are you sure you want to exit the entire trade?")) return;

  fetch(`/api/strategy/exit-trade?tradeId=${tradeId}`, {
    method: 'POST'
  })
    .then(res => {
      if (res.ok) {
        alert("Trade exited successfully.");
      } else {
        return res.text().then(msg => alert("Failed to exit trade: " + msg));
      }
    })
    .catch(err => {
      alert("Error exiting trade.");
    });
}

function deleteTrade(tradeId) {
  if (!confirm(`Are you sure you want to permanently delete Trade ${tradeId}?`)) return;

  fetch(`/api/strategy/delete-trade/${tradeId}`, {
    method: 'DELETE'
  })
  .then(res => {
    if (res.ok) {
      alert(`Trade ${tradeId} deleted successfully.`);
      // Remove from UI table
      const row = document.getElementById(`trade-${tradeId}`);
      if (row) row.remove();
    } else {
      return res.text().then(msg => alert(`Failed to delete: ${msg}`));
    }
  })
  .catch(err => {
    alert("Error deleting trade: " + err);
  });
}

async function updateData() {
  try {
    const res = await fetch('/api/strategy/trades');
    const trades = await res.json();
    trades.forEach(updateTradeTable);
  } catch (err) {
  }
}

function closeAllTrades() {
  if (!confirm("Are you sure you want to close ALL trades?")) return;

  fetch('/api/strategy/exit-all-trades', {
    method: 'POST'
  })
    .then(res => {
      if (res.ok) {
        alert("All trades exited successfully.");
      } else {
        return res.text().then(msg => alert("Failed to exit all trades: " + msg));
      }
    })
    .catch(err => {
      alert("Error while exiting all trades.");
    });
}


function setRequestToken() {
  const token = document.getElementById("manualToken").value;
  if (!token) {
    alert("Please enter a token");
    return;
  }

  fetch('/api/strategy/set-token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ requestToken: token })
  })
    .then(res => {
      if (res.ok) {
        if (stompClient && stompClient.connected) {
          stompClient.send("/app/client-ready", {}, {});
        }
      } else {
        return res.text().then(msg => alert(`Failed to set token: ${msg}`));
      }
    })
    .catch(err => {
      alert("Error setting token");
    });
}

function setAccessToken() {
  const token = document.getElementById("manualAccessToken").value;
  if (!token) {
    alert("Please enter a token");
    return;
  }

  fetch('/api/strategy/set-access-token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ accessToken: token })
  })
    .then(res => {
      if (res.ok) {
        if (stompClient && stompClient.connected) {
          stompClient.send("/app/client-ready", {}, {});
        }
      } else {
        return res.text().then(msg => alert(`Failed to set token: ${msg}`));
      }
    })
    .catch(err => {
      alert("Error setting token");
    });
}

// Initial setup
checkAuth();
onIndexChange();
connectWebSocket();
// ---------------------------------------------------------------------------
// Gap screener
//
// A full NSE scan is ~2000 sequential Kite historical calls at 3/second, so it
// runs in the background on the server and this polls it. Results are held
// client-side after each poll so the status filter re-renders without refetching.
// ---------------------------------------------------------------------------

let gapPollTimer = null;
let gapRows = [];

function startGapScan() {
  const btn = document.getElementById("gapScanBtn");
  btn.disabled = true;

  fetch('/api/screener/gaps/scan', { method: 'POST' })
    .then(res => res.json().then(body => {
      if (!res.ok) {
        // 409 means one is already running, which is worth watching rather than erroring.
        if (res.status !== 409) alert("Could not start scan: " + (body.status?.message || ''));
      }
      pollGapScan();
    }))
    .catch(err => {
      alert("Error starting scan: " + err);
      btn.disabled = false;
    });
}

function cancelGapScan() {
  fetch('/api/screener/gaps/cancel', { method: 'POST' })
    .then(() => pollGapScan())
    .catch(err => alert("Error cancelling: " + err));
}

function pollGapScan() {
  if (gapPollTimer) clearTimeout(gapPollTimer);

  fetch('/api/screener/gaps/status')
    .then(res => res.json())
    .then(s => {
      renderGapStatus(s);
      if (s.state === 'RUNNING') {
        gapPollTimer = setTimeout(pollGapScan, 2000);
      } else {
        loadGapResults();
      }
    })
    .catch(() => {
      document.getElementById("gapScanStatus").textContent = "Status unavailable";
      document.getElementById("gapScanBtn").disabled = false;
    });
}

function renderGapStatus(s) {
  const running = s.state === 'RUNNING';
  document.getElementById("gapScanBtn").disabled = running;
  document.getElementById("gapCancelBtn").disabled = !running;

  const pct = s.progressPercent || 0;
  document.getElementById("gapProgressBar").style.width = pct + "%";

  let text;
  if (running) {
    text = `Scanning ${s.scanned}/${s.total} (${pct}%)`;
    if (s.lastSymbol) text += ` — ${s.lastSymbol}`;
    if (s.etaSeconds != null) text += ` — about ${Math.ceil(s.etaSeconds / 60)} min left`;
  } else {
    text = `${s.state}: ${s.message || ''}`;
    if (s.finishedAt) text += ` (${s.finishedAt})`;
  }
  if (s.failed > 0) text += ` — ${s.failed} without history`;

  const el = document.getElementById("gapScanStatus");
  el.textContent = text;
  el.className = "hint" + (s.state === 'FAILED' ? " status-bad" : "");
}

function loadGapResults() {
  fetch('/api/screener/gaps')
    .then(res => res.json())
    .then(body => {
      gapRows = body.results || [];
      renderGapResults();
    })
    .catch(() => { gapRows = []; renderGapResults(); });
}

function renderGapResults() {
  const filter = document.getElementById("gapFilter").value;
  const tbody = document.querySelector("#gapResults tbody");
  tbody.innerHTML = "";

  const rows = filter ? gapRows.filter(r => r.status === filter) : gapRows;

  if (rows.length === 0) {
    const tr = document.createElement("tr");
    const td = document.createElement("td");
    td.colSpan = 11;
    td.className = "hint";
    td.textContent = gapRows.length === 0
      ? "No results. Run a scan — it takes around 12 minutes for the full NSE list."
      : "Nothing matches this filter.";
    tr.appendChild(td);
    tbody.appendChild(tr);
    return;
  }

  rows.forEach(r => {
    const tr = document.createElement("tr");
    tr.innerHTML = `
      <td><b>${r.symbol}</b></td>
      <td><span class="tag ${r.status === 'FILLING' ? 'tag-filling' : 'tag-approaching'}">${r.status}</span></td>
      <td class="${r.direction === 'UP' ? 'dir-up' : 'dir-down'}">${r.direction}</td>
      <td>${r.gapDate}</td>
      <td>${r.ageDays}d</td>
      <td>${r.gapBottom} – ${r.gapTop}</td>
      <td>${r.gapPercent}%</td>
      <td>${r.lastClose}</td>
      <td>${r.distancePercent > 0 ? '+' : ''}${r.distancePercent}%</td>
      <td>${r.fillPercent}%</td>
      <td>${r.openGapCount}</td>`;
    tbody.appendChild(tr);
  });
}

// Pick up a scan already running on the server, and any results from an earlier one.
pollGapScan();
