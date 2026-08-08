# 15-Second Momentum Scanner

Streams up to ~1000 NSE equities, builds 15-second candles from the tick feed, and takes a
breakout trade when a completed window moves more than 2% on at least double the previous
window's volume.

**It runs in paper mode by default and sends nothing to Kite until you click a button.**

---

## Contents

1. [How it decides to trade](#1-how-it-decides-to-trade)
2. [Daily timeline](#2-daily-timeline)
3. [Paper vs real](#3-paper-vs-real)
4. [Files and what each one does](#4-files-and-what-each-one-does)
5. [Not losing ticks](#5-not-losing-ticks)
6. [Threading](#6-threading)
7. [Configuration reference](#7-configuration-reference)
8. [Logging](#8-logging)
9. [REST endpoints](#9-rest-endpoints)
10. [Running it](#10-running-it)
11. [Known limitations](#11-known-limitations)

---

## 1. How it decides to trade

### The universe

Screened once a day against the live order book:

- NSE cash equities (`instrument_type=EQ`, `segment=NSE`)
- Last price between ₹300 and ₹10,000
- Bid/ask spread ≤ 0.2% of the mid price

If more names qualify than `max-symbols`, the survivors are ranked by traded value so far
today and the top N kept. Expect roughly 400–700 to pass — 0.2% is a tight spread.

### The signal

Evaluated on every completed 15-second window, in this order. Any failure ends it:

| # | Check | Why |
|---|---|---|
| 1 | Instrument not retired today | one trade per stock per session |
| 2 | This window's volume is trustworthy | see below |
| 3 | Previous window exists and is trustworthy | need a baseline |
| 4 | Previous window is the *immediately* preceding one | a gap means no meaningful comparison |
| 5 | Previous volume ≥ `min-previous-volume` | |
| 6 | This volume ≥ `volume-multiple` × previous volume | the 2× rule |
| 7 | \|move\| ≥ `min-move-percent` | the 2% rule |
| 8 | Direction allowed by `trade-direction` | |

**Volume is a delta, not a total.** Kite sends `volumeTradedToday` — the day's running
count — so a window's volume is the difference between consecutive ticks. A window is
flagged untrustworthy and can never trade or serve as a baseline when:

- it is the first window for that instrument (no baseline to subtract from)
- the counter went backwards (day rollover, reconnect)
- **the delta spans a gap** — after a disconnect the first tick back carries the whole
  gap's volume, which would look like a huge spike

**Move** is `(close − open) / open` by default (`CLOSE_OPEN`). `EXTREME_FROM_OPEN` uses the
furthest excursion instead, so it also fires on a spike that round-tripped.

### The trade

Long shown; short is the exact mirror.

```
                    ┌─ entry limit      = trigger × 1.003
   window high ──── ┤
                    └─ entry trigger    = high × 1.0005   BUY stop, rests here
   ░░░ signal window ░░░
                       stop trigger     = high × 0.98     SELL stop, once filled
                       stop limit       = trigger × 0.995
```

- **Entry is a stop order, not a market order.** The position is only taken if price
  actually trades through the level. A move that stalls or reverses never fills.
- **It is `ORDER_TYPE_SL`, not `LIMIT`.** A buy limit placed above the market is
  marketable and fills instantly — the opposite of pending.
- **Triggers are rounded away from the market** to the instrument's tick size, so rounding
  can never place the trigger inside the level being broken.
- **Sizing:** `capital-per-trade × leverage / trigger`. At the defaults that is
  ₹20,000 × 5 = a ₹1,00,000 position.
- **Skipped if price is already through the trigger** when the window seals. Kite would
  reject the stop anyway, and converting to market is the chase this design avoids. Expect
  this to be common.
- **Stop trails on every completed window**, recomputed from that window's high and applied
  by *modifying* the existing order, so the position is never briefly unprotected. It only
  ratchets towards profit — a window with a lower high never widens it.
- **Untriggered entries are cancelled after 60s.** A 15-second burst is stale almost
  immediately, and a stop order left resting can fire hours later on an unrelated move.
- **Retirement:** the instrument is retired the moment an entry is placed, and
  unsubscribed once the trade closes. See [§2](#2-daily-timeline).

---

## 2. Daily timeline

All times IST.

```
app start ──► websocket connects ──► 09:45 ──► 09:50 ──────────► 15:12 ──► 15:30
                (needs access token)   │         │                  │
                                       │         │                  └─ square-off
                                       │         └─ signals go live
                                       └─ screen universe, subscribe, start building candles
```

| Stage | Trigger | What happens |
|---|---|---|
| Arm | app start | 15-second poller begins checking preconditions |
| Screen | `universe-build-time` (09:45), or immediately if the app started later | ~5 `/quote` calls, ~6 seconds; subscribe survivors in full mode |
| Warm-up | screen + `signal-delay-seconds` (300) | candles building, **signals suppressed and dropped** |
| Live | 09:50 | signals acted on |
| Trading window | `trade-from-time`–`trade-to-time` | hard bounds on order placement |
| Square-off | `square-off-time` (15:12) | cancel resting entries, exit open positions at market |

**Why the warm-up isn't wasted time.** Every instrument's first window is untrustworthy (no
volume baseline) and the second has no contiguous predecessor. Without the delay the first
minutes would be a mix of discards and thin comparisons. Signals during warm-up are dropped
rather than queued — replaying a five-minute-old breakout is precisely what the delay is
for.

**If the screen finds nothing** (market not quoting yet — you started the app at 06:00) it
retries every `universe-retry-seconds` until it does, and gives up once `trade-to-time`
passes. So an 06:00 start, an 09:14 start and a 14:00 start all converge on a live universe.

### One trade per instrument per day

Retirement happens in **two stages**, and the split matters:

```
signal fires → entry placed → RETIRED   (no more signals; feed still on)
                                  ↓
              trade closes / aborts / is rejected
                                  ↓
                            RELEASED    (unsubscribed, dropped from universe,
                                         candle state freed)
```

The feed **cannot** be dropped when the signal fires — the trade that just started still
needs ticks to fill the entry, trail the stop and detect the exit. So retirement only
withdraws the right to signal. A useful side effect: the universe shrinks through the
session, so bandwidth and CPU fall as the day goes on.

---

## 3. Paper vs real

`momentum.real-orders-enabled` is the boot value; the UI button toggles it at runtime.
**Nothing else in the codebase flips it.**

All six Kite call sites — margin check, entry, stop, trail-modify, cancel, square-off —
return before the call when in paper mode.

### What paper actually does

Paper is **not** "log the signal and stop". It replays the identical lifecycle against
completed windows, so the trade log contains real fills, stops, trails, exits and P&L:

| Event | Condition (long; short mirrors) | Fill price |
|---|---|---|
| Entry fills | window `high ≥ entryTrigger` | trigger × (1 + slippage) |
| Stop hit | window `low ≤ stopTrigger` | trigger × (1 − slippage) |
| Trail | neither, and the new stop is better | — |

Entry is checked **before** the stop within the same window, so a window that spikes through
the entry and collapses through the stop records both. Within a window only the high and low
are known, not the path between them — assuming both fired is the pessimistic reading.

Trailing uses the *same* `stopTriggerFor` / `stopImproves` helpers as real mode, not a
parallel implementation, so the levels cannot drift between the two.

### Differences

| | Paper | Real |
|---|---|---|
| Orders sent to Kite | none | yes |
| Order ids | `PAPER-ENTRY-1` | Kite ids |
| Fill detection | 15s window extremes | exchange order updates |
| Fill price | trigger ± `paper-slippage-percent` | actual `averagePrice` |
| Margin check | skipped | `StrategyUtil.isMarginEnough` before every order |
| Trail applied by | in-memory update | `modifyOrder` (can fail) |
| Trail input | every window, in order | latest window (coalesced) |
| `max-orders-per-day` | **not applied** | applied |
| One trade per instrument/day | applied | applied |
| Trading hours | applied | applied |

**Why the daily cap doesn't apply to paper.** It rations capital, margin and Kite's request
budget — none of which a simulated order consumes. Capping paper would truncate the dataset
exactly where the strategy is busiest. Uncapped logging is a superset: the CSV has
timestamps, so any cap can be re-imposed in analysis, but a trade never logged cannot be
recovered.

**A trade opened in paper stays in paper** even if you flip the switch mid-session — checked
per trade via the `PAPER-` id prefix, so a simulated order id is never sent to Kite. Both
switch directions log at WARN and are written into the trade log itself.

> Turning the switch **off does not close anything**. Real positions stay live at the
> exchange; it only stops new orders.

---

## 4. Files and what each one does

### `src/main/java/.../momentum/`

| File | Lines | Purpose |
|---|---|---|
| `MomentumProperties` | 336 | Every tunable, bound from `momentum.*`. No recompile needed to change behaviour |
| `TickEvent` | 29 | Flat immutable copy of the fields needed off a tick. What the reader thread allocates |
| `MomentumCandle` | 128 | One 15s window of one instrument: OHLC, volume, tick count, reliability flag |
| `MomentumSignal` | 34 | A sealed window that passed every filter |
| `MomentumTrade` | 201 | Full lifecycle of one trade — signal context, entry, stop, trail, exit, P&L |
| `MomentumAggregator` | 662 | Ticks → candles → signals. Owns the candle state and the clock |
| `MomentumOrderExecutor` | 1150 | Orders, stops, trailing, exits, the paper simulator, the real/paper switch |
| `MomentumUniverseBuilder` | 196 | The price + spread screen, with rejections tallied by reason |
| `MomentumStreamService` | 408 | Wiring and lifecycle: when to screen, when to arm, releasing instruments |
| `MomentumCharges` | 70 | Zerodha's equity-intraday charges on a round trip |
| `LatencyHistogram` | 179 | Millisecond latency distribution with percentiles, and the bucket export `PutMetricData` needs |
| `MomentumTradeLog` | 221 | The two log streams and the CSV schema |
| `MomentumMetricsPublisher` | 207 | Metrics as one CloudWatch EMF line per minute. `metrics-mode=EMF` |
| `MomentumCloudWatchPublisher` | 241 | The same metrics via `PutMetricData`, latency as distributions. `metrics-mode=CLOUDWATCH` |
| `MomentumAlerter` | 138 | Immediate SNS alert for an unprotected position. Always logs, never throws |
| `MomentumController` | 147 | Read-only observability endpoints |

### Touched outside the package

| File | Change |
|---|---|
| `ticker/TickerManager` | Websocket **pool**; reader thread does nothing but queue; `subscribeTokenFull`; `isConnected()` |
| `ticker/TickListener` | Methods defaulted, so the executor implements only `onOrderUpdate` |
| `util/StrategyUtil` | Added `placeRealStopOrder`, `modifyStopOrder`, `placeRealMarketExitOrder` |
| `controller/KiteController` | The real-orders toggle endpoints |
| `websocket/.../ButtonStatusWebSocketPublisher` | Publishes the momentum switch state |
| `static/index.html`, `static/js/script.js` | The toggle button |
| `resources/logback-spring.xml` | The two rolling file appenders |
| `service/NiftyStrategyService` | `onLtpUpdate()` early-returns when there is nothing to check |

### Tests (87 tests, 1569 lines)

| File | Covers |
|---|---|
| `MomentumAggregatorTest` | Window closing, late ticks, feed gaps, direction, retirement, **a 100k-tick burst** |
| `MomentumShortSideTest` | Every long/short rule asserted as a pair, so a sign error fails visibly |
| `MomentumOrderExecutorTest` | Tick rounding, fill/reject/cancel/partial handling, signed P&L |
| `MomentumPaperModeTest` | Defaults off, switch behaviour, slippage direction, simulated lifecycle |
| `MomentumUniverseBuilderTest` | Price band, spread boundary, one-sided depth, crossed book |
| `MomentumChargesTest` | Brokerage, STT, stamp duty and GST against worked examples |
| `LatencyHistogramTest` | Percentiles, overflow, clamping, reset, concurrent writers, distribution export |
| `MomentumMetricsPublisherTest` | The EMF envelope against the spec — a malformed line creates no metric and says nothing |
| `MomentumAlerterTest` | Never throws, always logs, safe under concurrent callers |

---

## 5. Not losing ticks

Three things cause tick loss with Kite. Each is addressed:

**1. Blocking the reader thread.** Kite closes the connection on a slow consumer. The tick
callback only reads a few primitives and does a non-blocking `offer` onto a 200,000-entry
queue — about three minutes of slack at the expected ~1000 ticks/sec. No I/O, no locks held
by strategy code, no user callbacks.

**2. Overwriting.** Every tick becomes a queued `TickEvent` processed in arrival order.
Nothing is coalesced. (`latestTicks`, used by the *other* strategies, is last-value-wins —
the momentum path deliberately does not use it.)

**3. Connection limits.** Kite allows 3000 instruments per connection and 3 connections per
API key. `TickerManager` pools connections and spreads tokens across them.

Verified by `processesEveryTickUnderABurstWithoutDroppingOrOverwriting`: 100,000 ticks over
500 instruments from two producer threads, asserting every tick lands in the sealed candles.

```
ticks=100000  droppedQueueFull=0  maxQueueDepth=23334 (of 200000)
```

**Full mode is required** — it is the only mode carrying an exchange timestamp alongside
volume (184 bytes/tick, vs 44 for quote and 8 for LTP).

### Window closing and late ticks

Windows are bucketed on the **exchange** timestamp but closed on the **local** clock, at
`bucket end + grace` (default 1000ms, so a 15s window executes at 16s).

```
      window N              window N+1
├──────────────────┤├──────────────────┤
0s                15s  16s
                   └────┤ grace: N is still open and accepting its own late ticks
                        └─ N sealed and evaluated; later ticks for N are DROPPED
```

A tick stamped inside window N that arrives during the grace period lands in N, not in the
live window. Once N is sealed, a straggler for it is discarded rather than corrupting N+1's
open and volume. Both halves are tested.

> **The local clock must be NTP-synced** — window closing depends on it. Skew shows up as
> `syntheticTimestamps` and `maxObservedLatencyMs` in `/stats`.

---

## 6. Threading

```
Kite reader thread ──ingest()──► queue ──► aggregator thread ──► executor thread
                                               │
                                               └─ candle sink (trailing)

ticker order-update thread ──► executor's maps (records fills, enqueues work)
```

| Thread | Rule |
|---|---|
| **Reader** | Allocates and offers. Never blocks, never does I/O |
| **Aggregator** | *Sole* owner of the candle state — a plain `HashMap` on purpose, so stray access from another thread is a bug rather than a silently tolerated race. Also owns the clock: consuming ticks and closing windows happen in the same loop, so a tick can never be applied while its window is being sealed |
| **Executor** | Owns *every* Kite call. All of it is blocking I/O |
| **Order-update** | Records state and enqueues follow-up work. Never calls Kite |

Startup uses a private scheduled thread rather than `@Scheduled`: Spring's shared scheduler
is single-threaded by default in this app, and the ~10-second universe screen would stall
`CandleService.flushCandles` and every `NiftyStrategyService` cron. Raising the pool size
would fix the stall but let those crons run concurrently for the first time — and they share
a plain `HashSet`.

---

## 7. Configuration reference

All in `application.properties`.

### Master switches

| Property | Default | Meaning |
|---|---|---|
| `momentum.enabled` | `false` | Nothing runs when false |
| `momentum.real-orders-enabled` | `false` | Boot value for the paper/real switch |
| `momentum.paper-slippage-percent` | `0.05` | Slippage on every simulated fill, always against you |

### Timing

| Property | Default | Meaning |
|---|---|---|
| `momentum.universe-build-time` | `09:45` | Clock time to screen and subscribe; later start ⇒ immediate |
| `momentum.signal-delay-seconds` | `300` | Warm-up after subscribing before signals are acted on |
| `momentum.trade-from-time` | `09:20` | Hard lower bound on order placement |
| `momentum.trade-to-time` | `15:10` | Hard upper bound |
| `momentum.square-off-time` | `15:12` | Exit everything at market. Blank disables |

### Candles

| Property | Default | Meaning |
|---|---|---|
| `momentum.bucket-millis` | `15000` | Window width |
| `momentum.grace-millis` | `1000` | Late-tick window after a bucket ends. Raise to `2000` for 2s stragglers |
| `momentum.sweep-interval-millis` | `50` | How often deadlines are checked |
| `momentum.queue-capacity` | `200000` | Inbound tick buffer |
| `momentum.max-clock-skew-millis` | `60000` | Beyond this, arrival time replaces the exchange timestamp |
| `momentum.history-per-token` | `20` | Sealed candles retained for the debug endpoint |

### Signal

| Property | Default | Meaning |
|---|---|---|
| `momentum.min-move-percent` | `2.0` | Minimum absolute move |
| `momentum.volume-multiple` | `2.0` | Multiple of the previous window's volume |
| `momentum.move-basis` | `CLOSE_OPEN` | or `EXTREME_FROM_OPEN` |
| `momentum.trade-direction` | `BOTH` | `UP_ONLY` \| `DOWN_ONLY` \| `BOTH` |
| `momentum.min-previous-volume` | `1` | Baseline floor — **see limitations** |
| `momentum.require-contiguous-previous-candle` | `true` | Previous window must be immediately preceding |

### Sizing and orders

| Property | Default | Meaning |
|---|---|---|
| `momentum.capital-per-trade` | `20000` | Own capital per entry |
| `momentum.leverage` | `5` | Sizing assumption; real requirement is checked with Kite |
| `momentum.intraday` | `true` | MIS vs CNC |
| `momentum.trigger-buffer-percent` | `0.05` | Entry trigger beyond the window's extreme |
| `momentum.limit-buffer-percent` | `0.30` | Entry limit beyond the trigger |
| `momentum.stop-loss-percent` | `2.0` | Stop below the window high that set it |
| `momentum.stop-limit-buffer-percent` | `0.50` | Stop limit beyond the stop trigger |
| `momentum.trail-stop` | `true` | Trail on every completed window |
| `momentum.stop-placement-max-attempts` | `3` | Before giving up and logging UNPROTECTED |
| `momentum.pending-order-ttl-seconds` | `60` | Cancel untriggered entries. `0` = leave resting |
| `momentum.pending-sweep-interval-seconds` | `5` | TTL check cadence |
| `momentum.orders-per-second` | `2` | Rate limit. Each entry ≈ 3 REST calls |
| `momentum.max-orders-per-day` | `50` | **Real only** |
| `momentum.max-signal-age-millis` | `3000` | Drop rather than chase a stale signal |
| `momentum.signal-queue-capacity` | `2000` | Pending signal buffer |

### Universe

| Property | Default | Meaning |
|---|---|---|
| `momentum.exchange` | `NSE` | |
| `momentum.allowed-segments` | `NSE` | Excludes indices |
| `momentum.max-symbols` | `1000` | Cap; survivors ranked by traded value |
| `momentum.min-price` / `max-price` | `300` / `10000` | Inclusive |
| `momentum.max-spread-percent` | `0.2` | Against the mid price |
| `momentum.symbols` | *(empty)* | Fixed list; **bypasses the screen** |
| `momentum.quote-batch-size` | `500` | Kite's hard limit |
| `momentum.quote-batch-delay-millis` | `1100` | Kite allows 1 `/quote` per second |
| `momentum.universe-retry-seconds` | `300` | Retry cadence. `0` = try once |
| `momentum.universe-min-instruments` | `20` | Below this ⇒ "book not open yet", retry |
| `momentum.subscribe-batch-size` | `250` | Tokens per subscribe call |

### Websocket pool

| Property | Default | Meaning |
|---|---|---|
| `ticker.max-tokens-per-connection` | `1500` | Kite's hard limit is 3000 |
| `ticker.max-connections` | `3` | Kite's hard limit per API key |

### Metrics and alerting

| Property | Default | Meaning |
|---|---|---|
| `momentum.metrics-mode` | `OFF` | `OFF` \| `EMF` (file + agent) \| `CLOUDWATCH` (`PutMetricData`) |
| `momentum.metrics-namespace` | `MomentumScanner` | CloudWatch namespace |
| `momentum.metrics-environment` | `prod` | The `Environment` dimension. Use `paper` to keep the two apart |
| `momentum.aws-region` | *(empty)* | Blank uses the SDK default chain — on EC2, the instance's own region |
| `momentum.alert-topic-arn` | *(empty)* | SNS topic for immediate alerts. Blank ⇒ log only |
| `momentum.alert-cooldown-seconds` | `900` | Per-key suppression, so a stuck fault cannot flood you |

---

## 8. Logging

**Trade logging is local files only — no AWS call anywhere in the order path.** Putting an
SDK call per event there adds a network round trip to a latency-sensitive path, costs per GB
ingested, and makes ad-hoc analysis harder than reading a local CSV.

| Destination | Contents | Rotation |
|---|---|---|
| `${LOG_DIR}/momentum-trades.csv` | One row per closed trade — the analysis dataset | daily, 90 days |
| `${LOG_DIR}/momentum-events.log` | Full lifecycle per trade | daily, 90 days |
| `${LOG_DIR}/momentum-metrics.json` | One CloudWatch EMF line per minute | daily, 14 days |
| stdout | Everything, including events | — |

> `LOG_DIR` defaults to `logs/` **relative to the working directory**. On a server set it
> explicitly: `-DLOG_DIR=/var/log/kite`.

All three use dedicated logger names (`MOMENTUM_TRADES`, `MOMENTUM_EVENTS`,
`MOMENTUM_METRICS`) with `additivity="false"`, so the CSV and the EMF lines never get
interleaved into stdout where neither would be parseable.

### Metrics to CloudWatch — off by default

`momentum.metrics-mode` selects one of three, and it ships as `OFF`:

| Mode | What happens | Cost |
|---|---|---|
| `OFF` | nothing emitted, nothing called | nil |
| `EMF` | writes `momentum-metrics.json`; the CloudWatch agent ships it and CloudWatch turns it into metrics on ingestion. Still no AWS call from this process. | ~₹245/mo |
| `CLOUDWATCH` | `MomentumCloudWatchPublisher` calls `PutMetricData` directly. No agent needed, and latency goes as a full distribution so CloudWatch computes percentiles at query time. | ~₹220/mo |

The AWS SDK is present either way — DynamoDB already depends on it — so `CLOUDWATCH` costs
nothing in dependencies, only in AWS charges. Its call is handed to a dedicated thread with a
two-deep queue that discards rather than blocks, so a slow CloudWatch can never stall the
60-second heartbeat, and a client that cannot be built disables metrics for the run rather
than logging the same failure every minute.

**Everything needed to judge the system is already free**: `GET /api/momentum/health` for
latency percentiles and drop counts, the 60-second heartbeat in the application log, and the
two files above. CloudWatch buys *alerting* — being told rather than having to look. Not
worth it in paper mode; likely worth it running live, where one unprotected position costs
more than a year of it. See [docs/aws-monitoring.md](aws-monitoring.md), which opens with
that decision and a ₹105 cut-down alternative.

`momentum.alert-topic-arn` is separate and also blank by default. When set, `MomentumAlerter`
publishes to SNS the moment a filled position is left without a working stop — the one
failure where waiting a minute for an alarm to evaluate is too long. It always logs at ERROR
whether or not SNS is configured, never throws (it runs on the order-update thread), and
applies a 15-minute per-key cooldown so a persistent fault cannot become a flood.

### Event log

```
[RELIANCE_a3f9] SIGNAL   LONG RELIANCE window=10:42:15 move=2.47% vol=48200 prevVol=19100 ratio=2.52x high=1430.00 low=1395.20
[RELIANCE_a3f9] ENTRY    resting BUY x69 on RELIANCE trigger=1430.75 limit=1435.05 notional=98722 order=PAPER-ENTRY-3
[RELIANCE_a3f9] FILL     RELIANCE x69 at 1431.45 (trigger=1430.75 slip=0.70 / 0.049%) value=98770 at 2026-08-07 10:42:31.000
[RELIANCE_a3f9] STOP     placed at 1401.40 (2.10% below entry 1431.45) order=PAPER-STOP-3
[RELIANCE_a3f9] TRAIL    RELIANCE stop 1401.40 -> 1408.25 (window extreme 1437.00), trail #1, now -1.62% from entry 1431.45
[RELIANCE_a3f9] EXIT     [PAPER] RELIANCE x69 at 1407.55 (STOP_LOSS) | entry 1431.45 at 10:42:31 | held 47s | gross -1649.10 (-1.67%) charges 82.44 net -1731.54
```

Also: `ABORT` (entry never filled), `RETIRE`, `MODE` (switch flipped), and
`STOP FAILED ... POSITION IS UNPROTECTED` — **grep for that one every day.**

### Trade CSV — 35 columns

```
tradeId,symbol,token,side,
signalTime,signalWindowStart,signalMovePct,signalVolume,prevVolume,volumeRatio,
entryOrderId,entryTrigger,entryPlacedTime,entryFillTime,entryPrice,
qtyRequested,qtyFilled,entryValue,
initialStop,finalStop,trailCount,initialRiskPct,
exitOrderId,exitTime,exitPrice,qtyExited,exitValue,exitReason,
holdingSeconds,grossPnl,pnlPct,charges,netPnl,state,mode
```

`charges` is an estimate of Zerodha's equity-intraday costs (brokerage capped at ₹20/leg,
STT on the sell, exchange + SEBI fees, stamp duty on the buy, GST) — about **₹82 on a ₹1L
round trip, ≈0.08%**. Gross P&L on a 15-second scalp is close to meaningless without it.
`mode` is `PAPER` or `REAL`, so a mixed file splits cleanly.

```python
import pandas as pd
df = pd.read_csv("logs/momentum-trades.csv")
df.groupby("side").agg(n=("netPnl","size"), win_rate=("netPnl", lambda s: (s>0).mean()),
                       avg=("netPnl","mean"), total=("netPnl","sum"))
```

---

## 9. REST endpoints

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/momentum/health` | **Is the pipeline keeping up** — latency percentiles with a verdict per metric |
| `GET` | `/api/momentum/stats` | Ticker, aggregator and executor counters |
| `GET` | `/api/momentum/universe` | Instruments the screen selected |
| `GET` | `/api/momentum/trades` | Live trade book: pending, open, closed |
| `GET` | `/api/momentum/candles/{token}` | Recent sealed windows for one instrument |
| `POST` | `/api/momentum/start` | Manual start |
| `GET` | `/api/strategy/momentum-real-orders` | Current mode |
| `POST` | `/api/strategy/momentum-real-orders?enabled=true\|false` | **The switch** (also the UI button) |

### Performance metrics

`GET /api/momentum/health`. Three different things get called "lag", so they are measured
separately — conflating them makes it impossible to tell whose problem it is:

| Metric | Measures | Whose problem |
|---|---|---|
| `feedLatency` | exchange timestamp → tick arrives here | Kite + the network. **Nothing here can improve it** |
| `processingLag` | tick arrives → aggregator applies it | queue wait. **This is whether this code is keeping up** |
| `sealDelay` | window deadline → window actually sealed | whether the strategy fires on time |

Each reports `count / meanMs / p50Ms / p90Ms / p99Ms / maxMs / overSecond`, in two windows:
`rolling` (since the last 60s heartbeat — how it is behaving *now*) and `session` (all day).

Percentiles rather than a bare maximum, because one stall at the open otherwise poisons the
number for the rest of the day: a p50 of 1ms with a p99 of 400ms is a very different system
from a p50 of 200ms, and both report the same max. 1ms buckets to 1023ms, then an
`overSecond` overflow — anything past a second is uniformly bad and needs no precision.

Rough thresholds, applied automatically as an `OK` / `WARN` / `CRITICAL` verdict:

| | OK | WARN | CRITICAL |
|---|---|---|---|
| `processingLag` p99 | < 50ms | ≥ 50ms | ≥ 250ms |
| `sealDelay` p99 | < 4× sweep interval | ≥ 200ms | ≥ 1000ms |
| `feedLatency` p99 | < 1s | ≥ 1s | ≥ 3s |
| queue peak | < 40% capacity | ≥ 40% | ≥ 80% |
| `ticksDropped` | 0 | — | anything above 0 |

Also reported: `ticksPerSecond` (expect roughly one per tracked instrument per second, since
Kite throttles), queue depth distribution and peak utilisation, and a `dataQuality` block
(`syntheticTimestamps` climbing means the local clock is off or timestamps are missing).

The same figures appear on the 60-second heartbeat:

```
Momentum aggregator: ticks=412300 droppedQueueFull=0 lateAccepted=118 lateDropped=3
  candles=27400 signals=9 maxQueueDepth=812 processing[p50=0 p90=1 p99=4 max=61]
  feed[p50=180 p90=340 p99=690 max=1400] sealDelay[p50=12 p90=28 p99=44 max=90] rate=487/s
```

The rolling histograms reset **after** each heartbeat logs, so every line describes the
minute just ended rather than the whole session.

### Counters worth watching

| Counter | Should be | If not |
|---|---|---|
| `ticksDroppedQueueFull` | `0` | Aggregation is wedged. Raise `queue-capacity` or investigate |
| `unprotectedPositions` | `0` | A filled position has no stop. **Act immediately** |
| `lateTicksDroppedAfterSeal` | low | Raise `grace-millis` |
| `overdueSeals` | `0` | Aggregator falling behind the feed |
| `maxQueueDepth` | ≪ capacity | Headroom check |
| `processingLag` p99 | < 50ms | The aggregator is falling behind the feed |
| `sealDelay` p99 | < 200ms | Windows closing late ⇒ the strategy acts late |
| `skippedAlreadyThroughTrigger` | *(expect it)* | Price ran past before the window sealed |
| `skippedNoMargin` | `0` | Kite gives less than 5× on those stocks — lower `leverage` |

---

## 10. Running it

```properties
momentum.enabled=true
momentum.real-orders-enabled=false    # leave this
```

Start the app, log in to Kite. At 09:45 the screen runs, at 09:50 signals go live, and
`logs/momentum-trades.csv` fills with simulated round trips. Leave the button alone and it
never touches your account.

**Before switching to real**, at minimum:

1. Check `initialRiskPct`. ~2.05% of a ₹1L position is **~₹2,050, about 10% of your ₹20,000
   capital, per trade.**
2. Compare `entryTrigger` vs `entryPrice` to set `paper-slippage-percent` from measured
   reality — 0.05% is almost certainly too kind here.
3. Judge on **per-trade** numbers (win rate, average net), not the daily total — paper is
   uncapped and real is not.
4. Decide whether `max-orders-per-day=50` at ₹20,000 margin each is what you intend.

Build and test:

```bash
./mvnw test
./mvnw -DskipTests package
```

**Deploying to AWS:** [docs/aws-setup.md](aws-setup.md) is a from-zero runbook — instance,
IAM, getting the API secret out of the repository, reaching the UI without exposing it,
the daily Kite token, and starting/stopping around market hours.

---

## 11. Known limitations

**Where paper flatters the strategy.** It assumes an order always fills if price touched the
level — a real stop-limit can trigger and go unfilled if price runs past the limit. There is
no liquidity or queue modelling, so a ₹1L order at the touch assumes the size was there; on a
stock that just moved 2% in 15 seconds, often it is not. Expect real fills to be **fewer and
worse**. Net: the fill *rate* is optimistic, the fill *price* pessimistic by the slippage
constant.

**`min-previous-volume=1` is weak.** One share counts as a valid baseline, so 1 share → 2
shares passes the "double volume" test. Set it from the `prevVolume` distribution once you
have a session of data.

**Kite's feed is a throttled snapshot, not a full tape.** Trades between snapshots are not
delivered. Volume is still exact (cumulative counter), but candle high/low are *sampled* — a
spike between two snapshots is invisible. This is why `move-basis` defaults to `CLOSE_OPEN`.

**5× leverage is an assumption.** Kite's actual MIS multiplier varies by stock and is often
lower. The margin API is checked before every real order, so an over-sized trade is skipped
rather than rejected — watch `skippedNoMargin`.

**Shorting is asymmetric.** Loss is unbounded, and if a stock hits its upper circuit the
covering buy stop cannot fill — there are no sellers. A long's stop always has a bid on the
other side. Same 2%, genuinely different tail. Trade-to-trade (BE series) stocks cannot be
shorted at all and come back rejected; the instrument dump does not expose series, so they
are only caught by the spread screen.

**The spread screen is a 09:45 snapshot.** It is a proxy for "this name is liquid", not the
spread you will pay — by definition you are entering a stock that just moved 2% in 15
seconds, and its book will be far wider at that moment.

**Real-mode trailing coalesces.** Only the newest window per instrument is used, so a
favourable intermediate level could in principle be skipped. In practice the executor loop
runs every 250ms against 15-second windows, so there is never a backlog.

**Universe is built once per process.** There is no intraday rebuild and no re-subscription
of released instruments. The app is expected to restart daily anyway (the access token
requires it).
