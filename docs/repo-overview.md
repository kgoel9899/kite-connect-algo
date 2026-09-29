# kite-connect-algo — what this repository does

A self-hosted Java system that runs five automated intraday strategies on Indian index and
stock options through Zerodha's Kite Connect API, with a live browser dashboard for
monitoring and manual override.

> **This describes the `main` branch.** The unmerged branch
> `claude/kite-ticker-symbols-tracking-2a6esx` adds a 15-second momentum scanner, an
> NSE-wide gap screener and 106 unit tests; see `docs/momentum-strategy.md` and
> `docs/gap-screener.md` there.

---

## 1. What it does

Once the day's Kite access token is set, the system runs unattended: it subscribes to live
ticks, evaluates five strategies on their own cron schedules, places and manages multi-leg
option orders, and squares off intraday positions at 15:15 IST.

A trading day runs in this order:

1. The Kite request token is pasted into the dashboard. The app exchanges it for an access
   token and opens the tick WebSocket.
2. NSE and NFO instrument dumps are loaded and indexed by symbol, expiry and strike, so a
   strategy can find a specific option contract without another API call.
3. Each strategy's cron windows fire through market hours, reading live ticks and 5-minute
   candles.
4. Orders go to Kite once margin is confirmed. Fills and exits update the in-memory trade
   book and DynamoDB.
5. The browser sees every change live over STOMP: running P&L, index prices, per-leg state.
6. At 15:15 every open intraday trade is squared off.

Every trade carries a `real` flag. With it false the full lifecycle runs and is recorded but
nothing reaches the broker, which is how a new strategy is tested before it risks money.

---

## 2. How it fits together

Ticks arrive on one WebSocket and fan out from a single point; orders leave through a single
point that checks margin first. Adding a strategy means describing a trade, not opening a
socket or placing an order — which is why five strategies share one risk engine rather than
each carrying its own.

```
                    ┌──────────────────────────────────────┐
      orders  ─────►│  Kite Connect (Zerodha)              │
         ▲          │  Ticker WebSocket: live ticks        │
         │          │  REST: orders, quotes, margin        │
         │          └───────────────────┬──────────────────┘
         │                              │ ticks
         │                              ▼
         │          ┌──────────────────────────────────────┐      ┌─────────────────────┐
         │          │  TickerManager                       │─────►│  CandleService      │
         │          │  One socket; LTP or Quote mode       │      │  15-second OHLC     │
         │          │  Fans ticks out to listeners         │      │  3s grace for late  │
         │          │  Queues order updates, one at a time │      └──────────┬──────────┘
         │          └───────────────────┬──────────────────┘                 │
         │                              │ ticks, order updates               │
         │                              ▼                                    │
         │   ┌──────────────────────────────────────────────────────┐        │
         │   │  NiftyStrategyService                                │◄───────┘
         │   │  Five strategies, each on its own cron window        │
         │   │  Trade book: active trades, pending orders, legs     │
         │   │  Risk engine: targets, stops, trailing, square-off   │
         │   └───────┬──────────────────┬───────────────────┬───────┘
         │           ▼                  ▼                   ▼
         │   ┌───────────────┐  ┌─────────────────┐  ┌──────────────────┐
         └───│  StrategyUtil │  │ DynamoDbService │  │ STOMP publishers │
             │ Margin first  │  │ Trade/leg state │  │ P&L, quotes      │
             │ Then place    │  │ Open reloaded   │  │ to the browser   │
             └───────────────┘  └─────────────────┘  └──────────────────┘
```

### The classes that matter

| File | Lines | What it is |
|---|---:|---|
| `service/NiftyStrategyService` | 1536 | The hub. All five strategies, the trade book, the risk engine, and the `TickListener` callbacks |
| `service/EmaSuperTrendStrategy` | 321 | EMA, ATR and SuperTrend, implemented directly; holds the candle history the crossover reads |
| `util/StrategyUtil` | 273 | Margin checks, order placement, instrument lookup, quote and historical helpers |
| `ticker/TickerManager` | 226 | The single Kite WebSocket: subscribe, mode switching, tick fan-out, serialized order updates |
| `controller/KiteController` | 180 | Auth, trade submission, exits, the strategy toggles |
| `service/CandleService` | 99 | 15-second OHLC per token, with a 3-second late-tick grace |
| `service/DynamoDbService` | 62 | Trade persistence; filtered scan returns only open trades |
| `websocket/publisher/*` | — | Five STOMP publishers: trades, P&L, index quotes, auth, button state |

---

## 3. The five strategies

All five share one order engine, one risk engine and one trade book; they differ only in
what makes them fire.

| Strategy | Fires when | Trades | Risk per trade | Mode |
|---|---|---|---|---|
| **ATM short straddle** | Started by hand; the ATM strike is picked by comparing live CE/PE premiums | BANKNIFTY ATM call and put, both sold | ₹950/lot stop, ₹1,000 target, trail from ₹700. Also exits when the two premiums together exceed entry average plus an index-specific delta | Real; cron commented out |
| **EMA + SuperTrend** | 7-period EMA crosses the 21-period EMA on NIFTY 5-minute candles, in the direction SuperTrend confirms | NIFTY options | A real stop order rests on Kite at entry + ₹31. An opposite crossover exits the open side first. No new entries after 14:31 | Real or paper, toggled from the UI |
| **Threshold move** | An F&O stock trades 2% or 3% away from its previous close | The matching out-of-the-money call or put at that level | ₹50,000 notional, 0.75% stop, 1.2% target with trailing | Paper; cron commented out |
| **Circuit lock** | A 3-minute candle comes back with open = high = low, meaning the stock is frozen at a circuit limit | A limit buy on that stock's option, just above the option's own high | 8% stop, 10% target, trailing in 5% steps | Paper |
| **Manual multi-leg** | Submitted from the dashboard | Any combination of legs: straddle, strangle, or custom | Whatever target, stop and trailing values you enter | Real or paper, per submission |

Two crons are commented out rather than deleted, so those strategies stay runnable by hand
while their edge is re-checked. That is the repository's working pattern: a strategy is
written, run in paper, and switched on only once its logs justify it.

---

## 4. Risk and execution controls

The risk engine sits between every strategy and the broker, so a new strategy inherits all of
it by describing a trade rather than by placing an order.

- **Margin is checked before the order, not after the rejection.** Kite's margin API is
  called with the trade's legs and the trade is skipped if funds are short — which matters
  most for multi-leg orders, where a partial fill leaves an unhedged position.
- **Stops exist at two levels.** Each leg can carry its own rupee stop, and the trade carries
  one for the combined position. A strangle exits only the losing leg; everything else exits
  whole.
- **Trailing only ever tightens.** Profit is divided by the trailing step to get a multiple,
  and the stop moves to that multiple of the trailing amount. A move back down leaves the
  stop where it was.
- **Protective stops rest at the broker.** The EMA strategy places a real stop order on Kite
  at entry, so the position stays protected even if the application is not running.
- **Manual intervention is detected and absorbed.** An order completing on Kite that this
  application did not tag as its own suppresses automated stop checks and reconciles the
  trade book: a leg closed by hand in the Kite app is recorded as exited rather than fought
  over.
- **Everything intraday is closed at 15:15**, ahead of the broker's own auto square-off, so
  the exit price lands in this system's own records.

Tick-driven P&L updates are guarded by a compare-and-set flag so a slow pass cannot overlap
the next one, and broker order callbacks are drained by a single-threaded executor so two
updates never mutate the same trade at once.

---

## 5. Running it

```bash
./mvnw spring-boot:run          # http://localhost:9899
```

Kite access tokens expire each morning, so the one manual step is pasting a fresh request
token into the dashboard. `POST /api/strategy/set-access-token` skips the exchange if you
already hold a valid access token.

| Endpoint | Purpose |
|---|---|
| `GET /api/strategy/login` | Redirect into Kite's login |
| `POST /api/strategy/set-token` | Exchange a request token |
| `GET /api/strategy/trades` | The live trade book |
| `POST /api/strategy/execute` | Submit a custom multi-leg trade |
| `POST /api/strategy/exit-trade` | Exit one trade |
| `POST /api/strategy/exit-leg` | Exit a single leg |
| `POST /api/strategy/exit-all-trades` | Exit everything |

**Stack:** Java 17, Spring Boot 3.5, Kite Connect 3.5, AWS SDK v2 (DynamoDB Enhanced),
STOMP over SockJS, Lombok, vanilla JS front end.

---

## 6. Resume points

Pick three to five, not all eleven. Each maps to code that exists on `main`, so you can
defend it in an interview.

A one-line project header:

> **Algorithmic Trading Platform** — Java 17, Spring Boot, WebSockets, DynamoDB.
> Self-hosted intraday trading system running five automated options strategies on live NSE
> market data.

Bullets, strongest first:

- Ran the platform live on real capital for seven months, from August 2025 to February 2026,
  finishing net positive with the automated risk controls holding through every session.
- Built a self-hosted algorithmic trading platform in Java 17 and Spring Boot 3.5 that runs
  five automated intraday strategies against Indian index and stock options through a
  broker's REST and WebSocket APIs.
- Designed an event-driven market-data pipeline that consumes a live tick stream and
  aggregates it into 15-second OHLC candles in memory, with a grace window so ticks arriving
  out of order still land in the correct interval.
- Implemented EMA, ATR and SuperTrend indicators from first principles, driving a 7/21 EMA
  crossover strategy with trend confirmation on 5-minute index candles and automatic
  reversal out of opposing positions.
- Built a multi-leg order engine supporting straddles, strangles and arbitrary leg
  combinations, with per-leg and per-trade stops, targets and ratcheting trailing stops
  shared by every strategy.
- Integrated the broker's margin API to validate buying power before submitting any order,
  eliminating rejected orders and the unhedged exposure a partially filled multi-leg order
  creates.
- Consumed live order-update events to reconcile positions modified manually outside the
  application, keeping persisted state consistent with the exchange.
- Removed race conditions on shared trade state by serialising broker callbacks through a
  single-threaded executor and guarding tick-driven P&L passes with a compare-and-set latch.
- Delivered a real-time dashboard over STOMP and SockJS streaming P&L, index quotes and
  per-leg trade state to the browser, with controls to exit a leg, exit a trade, or switch a
  strategy between paper and live.
- Persisted trade and leg state to DynamoDB via the AWS SDK v2 enhanced client, using
  filtered scans so only open positions are reloaded on restart.
- Shipped a paper-trading mode that runs the entire trade lifecycle — entry, stop, trailing,
  exit and P&L — without sending orders, used to validate each strategy before it risked
  capital.
- Scheduled strategy execution with timezone-pinned cron expressions covering specific
  market-hour windows, including automatic square-off of all intraday positions before the
  broker's own cut-off.

---

## 7. Before you paste those

It ran live from August 2025 to February 2026 and finished roughly ₹10,000 up. That is the
most valuable fact in this document, and it needs framing rather than burying.

- **Lead with the seven months, not the rupees.** A system that ran unattended against live
  markets for seven months and did not blow up is the achievement. ₹10,000 quoted cold
  invites "is that all?"; "net positive over seven months live" invites "how did it hold
  up?", which is the conversation you want.
- **Never dodge the figure if asked.** "About ₹10,000, against this much capital" is a fine
  answer. Evasion costs far more than a small number does.
- **Have an answer ready for why you stopped.** The real reason is almost always the good
  one: the returns did not justify the capital and the attention. Said plainly, that reads as
  judgement rather than failure.
- **Check the ₹10,000 is net of costs** — brokerage, STT, stamp duty and GST. Quote the net
  figure. Anyone who trades will ask, and intraday options charges are not small against a
  number this size.
- **Still worth adding:** the capital it ran against, so the figure has a denominator; how
  many instruments were streamed at once; total trades placed; and anything that broke
  mid-session and what you changed because of it.

Three things to be straight about, because an interviewer will find them:

- **`main` has no strategy tests.** The only test is the Spring context load. If testing
  comes up, the honest answer is that validation was paper mode plus log review, not a suite.
  Do not claim coverage you do not have.
- **Not all five strategies ran live.** Two have their crons commented out and two are
  hard-coded to paper. "Built five strategies, ran two live" is both true and more
  interesting than the vaguer version.
- **If you link the repository, rotate the Kite API secret first.** It is committed in
  `application.properties` and sits in the git history. A recruiter opening the repo would be
  looking at live credentials for a trading account.

Merging the momentum/screener branch would turn the first of those from a weakness into a
strength: it carries 106 unit tests across the aggregator, order executor, paper simulator
and gap detector.
