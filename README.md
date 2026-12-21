# kite-connect-algo

A self-hosted algorithmic trading system for Indian markets, built on Zerodha's
[Kite Connect](https://kite.trade) API. It runs five automated intraday strategies on index
and stock options, manages their risk, and streams live state to a browser dashboard.

Java 17 · Spring Boot 3.5 · Kite Connect 3.5 · DynamoDB · STOMP over SockJS

> **This software places real orders with real money.** Every trade carries a `real` flag;
> with it false the full lifecycle is simulated and recorded but nothing reaches the broker.
> Read [Risk controls](#risk-controls) before switching anything to live, and see the
> [disclaimer](#disclaimer).

---

## What it does

Once the day's Kite access token is set, the system runs unattended:

1. Subscribes to a live tick WebSocket and indexes the NSE and NFO instrument dumps.
2. Evaluates five strategies on their own cron schedules through market hours.
3. Places multi-leg option orders once margin is confirmed, and manages targets, stops and
   trailing from live ticks.
4. Persists every trade and leg to DynamoDB, and pushes P&L and state to the browser.
5. Squares off all intraday positions at 15:15 IST.

---

## Strategies

All five share one order engine, one risk engine and one trade book. They differ only in what
makes them fire.

| Strategy | Fires when | Trades |
|---|---|---|
| **ATM short straddle** | Started by hand; the ATM strike is chosen by comparing live CE/PE premiums | BANKNIFTY ATM call and put, both sold |
| **EMA + SuperTrend** | 7-period EMA crosses the 21-period EMA on NIFTY 5-minute candles, in the direction SuperTrend confirms | NIFTY options |
| **Threshold move** | An F&O stock trades 2% or 3% away from its previous close | The matching out-of-the-money call or put |
| **Circuit lock** | A 3-minute candle returns open = high = low, meaning the stock is frozen at a circuit limit | A limit buy on that stock's option, just above its own high |
| **Manual multi-leg** | Submitted from the dashboard | Any legs: straddle, strangle, or custom |

Some crons are commented out rather than deleted, so those strategies stay runnable by hand
while their edge is re-checked. The working pattern is: write it, run it in paper, switch it
on only once the logs justify it.

---

## 15-second momentum strategy

Package `momentum`. At 09:55 it picks the NSE stocks whose previous close is between ₹200 and
₹6,000 and that have traded at least ₹3 crore so far that day (`momentum.min-traded-value`,
volume times average price), and watches only those for the rest of the day. The log also says how
many stocks in the price band traded at least 1, 3, 5 and 10 crore, to tune that bar. ETFs and liquid
or gilt funds are left out (`momentum.exclude-funds`), and so is any stock whose best buy and
best sell price are more than 0.25% apart at 09:55 (`momentum.max-spread-pct`). The app's page
shows momentum's trades under Trade History, in a Buy trades table and a Sell trades table, each with its
count of trades, wins, losses and P&L, so the two sides can be judged apart. A stock that sends no tick
for a minute is treated as illiquid: any trade open in it is closed and it is dropped for the
day (`momentum.drop-silent-stocks`). A stock that listed today, such as a new IPO, is left out
too: after 09:55 each picked stock's daily history is checked a few a second, and a stock with no
daily candle before today is dropped (`momentum.exclude-listing-day`; a stock that signals before
its turn is checked on the spot). At 09:55 a stock whose open, high, low and last price are all the
same has only traded in a call auction, as an IPO does before 10:00 on its first day, and is left
out at once (`momentum.exclude-auction-only`). Each stock's ticks are cut into
30-second candles (10:00:00-10:00:30, 10:00:30-10:01:00...; `momentum.window-seconds`). When a candle ends (checked one second
later, at 10:00:31), a close at least 1% above its open buys and 1% below sells short, intraday
(MIS; `momentum.move-pct`), from 10:30 (`momentum.entry-start`; a candle that started earlier is not used); the candle's high and low are not used (`momentum.signal-on-candle-close`; false brings back
the older rolling window). The candle must also trade at least 3 times the volume of every
one of the 8 candles (4 minutes) before it (so 3 times the biggest), a 30-second stretch with no trades counting as zero; a stock watched for
under 8 candles cannot signal yet (`momentum.volume-multiple`, 0 turns this off;
`momentum.volume-lookback-candles`). The trade is not entered at once: it waits for the price to go
above that candle's high (below its low for a sell) and is cancelled if that has not happened within
2 minutes or by 15:15 (`momentum.entry-on-breakout`, `momentum.breakout-wait-seconds`). At the signal,
the order book from the stock's latest full-mode tick must take the trade: best buy and sell at most
0.1% apart (`momentum.signal-max-spread-pct`), and the top 5 levels the entry trades against (sell
orders for a buy, buy orders for a short) holding at least 3 times the trade's quantity
(`momentum.signal-depth-multiple`); otherwise the signal is skipped with the reason. 0 turns either off. Live, this is an
SL entry order with the trigger at the high; if the price is already past the high when the candle
is checked, it enters at once. For real trades, a waiting entry takes one of the open-trade slots. Each stock trades at most once a day. It stays
watched after its trade so its candles cover the whole day; `momentum.unsubscribe-after-trade=true`
unsubscribes it once its trade closes or its waiting entry is dropped, unless another strategy was already watching it. The stop starts 1% away and stays there until the trade is up 2%; from then it sits 2% below
the best whole percent reached: cost at +2%, +1% at +3%, +2% at +4%, and so on (`momentum.initial-stop-pct`,
`momentum.trail-step-pct`, `momentum.trail-lag-pct`). Alongside every momentum trade, a paper-only companion
at the same entry and quantity tries a tighter start: it starts 0.75% away and then trails exactly like the main trade,
and closes with the main trade if that goes first (`momentum.tight-initial-stop-pct`, 0 turns it off). It never
reaches Kite; it shows in the Tight stop and Tight PnL columns and in `momentum-trades-tight-stop-<date>.csv`. New momentum trades stop at 15:15 and everything is
squared off at 15:20, before Zerodha's 15:25 MIS auto square-off. The other strategies keep
their own timings.

**It starts in paper mode** (`momentum.live=false`): signals, sizing and trailing all run and
are written to `logs/momentum-*.csv`, but no order is sent. Set `momentum.live=true` only after
checking the paper results and the settings in `application.properties`. The page's
**Enable momentum trading in real life** button does the same for the running app: new trades
place real orders until you press it again or the app restarts. Trades already open keep their
mode.

Real orders go through the same `StrategyUtil.placeRealLimitOrder` and `placeRealSLOrder` as the
other strategies, tagged `momentum`. Entry and exit are limit orders and the stop is an SL-limit;
trailing a stop and re-pricing an exit modify those orders in `KiteMomentumBroker`.

How ticks flow:

```
Kite WebSocket thread ──► LMAX Disruptor ring buffer (65,536 preallocated slots)
                              │ each stock is pinned to one shard
                 ┌────────────┼────────────┐
              shard 0      shard 1  ...  shard N-1     one thread per CPU core
         15-second window per stock, trailing for open trades
                 └──────── signals and stop moves ─┘
                              ▼
          OrderDispatcher: priority queue (stop > exit > entry), 8 orders/s limit
                              ▼
                       Kite REST, 4 worker threads
```

- The WebSocket thread only copies token, price and time into the ring and returns.
- No tick is dropped: if the ring is ever full the WebSocket thread waits for a free slot.
  A test pushes 300,000 ticks for 1,000 stocks through a deliberately tiny ring and checks
  every one is handled (about 900,000 ticks a second on a 4-core machine, against roughly
  1,000 a second from Kite for 1,000 stocks).
- Live orders are LIMIT and SL (stop-limit) only, never MARKET, priced through the spread and
  clamped to the circuit limits. Entries that do not fill in 5 seconds are cancelled.
- Before any exit the resting stop is cancelled and its state confirmed, so a stop that filled
  at the same moment can never be followed by a second exit order.
- A trade closed by hand in Kite is recorded as closed and its stop is cancelled.
- Real trades stop for the day after `momentum.max-daily-loss` of realised loss on real trades, and
  are limited to `momentum.max-open-positions` at once and `momentum.max-trades-per-day`. Paper
  trades take every signal and ignore all three (`momentum.paper-ignores-trade-limits`). Paper trades
  taken after paper losses reach `momentum.max-daily-loss` are kept apart: they go to
  `momentum-trades-after-loss-limit-*.csv` (and the matching signals and events files), are marked
  "after loss limit" in the app, and the status line and the end-of-day `day summary` log give the
  P&L up to the limit and after it separately.

Endpoints: `GET /api/momentum/status`, `GET /api/momentum/positions`, `POST /api/momentum/pause`,
`POST /api/momentum/resume`, `POST /api/momentum/exit/{id}`, `POST /api/momentum/exit-all` (also stops
new trades; `?stopNewTrades=false` only closes). The ❌ next to "Momentum Trades" on the page closes all
open momentum trades and cancels waiting entries, and keeps taking new signals.

Kite limits that matter here: one API key gives 3 WebSocket connections of 3,000 instruments
each, so one key is enough. Orders are limited to 10 a second, 400 a minute and 5,000 a day
per account, shared with the other strategies. Since 1 April 2026 API orders must come from a
static IP registered with Kite, so the EC2 instance needs an Elastic IP.

### Momentum logs

Everything the momentum strategy logs goes to `logs/momentum.log` (DEBUG and up, rolled daily and at 200 MB),
and its INFO and up also goes to the console, so it lands in `app.log` on EC2. The start Lambda already
uploads the `logs/` folder to S3 at shutdown. Search the file for these prefixes:

| Look for | What it tells you |
|---|---|
| `Momentum heartbeat` | Every 10 s: WebSocket up or down, ticks and frames received, ticks handled, ring backlog, worst queue lag, worst exchange delay, late ticks, price jumps, silent stocks, orders queued, open trades, P&L. A WARN heartbeat means no ticks arrived in market hours or the socket is down. |
| `Ticker connected / disconnected / reconnected` | Socket drops and how long the gap was. Ticks in that gap are never sent again. |
| `Momentum universe` | How many NSE stocks were kept and why the rest were left out, quote batch timings, shard sizes. |
| `late tick` (DEBUG) | A tick that arrived more than `late-tick-millis` after its exchange time (once a minute per stock). Needs `tick-mode=full`. |
| `out-of-order tick` (DEBUG) | A tick older than the last one seen for that stock. |
| `Momentum jump` | A move of `jump-pct` or more between two ticks of one stock, the usual sign of ticks that never arrived (Kite has no sequence numbers). |
| `sent no tick for` / `ticking again` | Stocks silent for `silent-symbol-seconds` in market hours, and when they come back. |
| `waited ... ms in the ring` | A shard fell behind by more than `queue-lag-warn-millis`. |
| `Momentum SIGNAL` | A 15-second candle that closed 0.8% or more from its open: its start time, open, close, high, low, tick count, volume and how many times the biggest of the last 15 candles that is, and the price now. |
| `waiting to BUY/SELL` | A signal whose entry waits for the price to pass the candle's high or low, and until when. `price did not go above ... by` is one that gave up. |
| `losses reached the daily loss limit` / `day summary` | When paper losses reached `max-daily-loss` (real trading would stop there), and at square-off the P&L up to that point and after it, then the buy and sell trades apart. |
| `done for the day` | A stock unsubscribed because its trade closed or its entry was dropped, and how many are still watched. |
| `near miss` (DEBUG) | A candle whose open-to-close move reached `near-miss-fraction` of the threshold but did not signal, for tuning. |
| `listed today` / `listing check` | A stock dropped because it has no daily candle before today, and the summary of the background check. |
| `traded only in a call auction` | A stock left out at 09:55 because its open, high, low and last price were all the same. |
| `signal skipped` | Why a signal did not become a trade (hours, limits, already traded, paused). |
| `PAPER: would place` | What paper mode would have sent. |
| `Kite place / modify / cancel` | Each Kite call with its result and how long it took (WARN over 1 s). |
| `Order request ... waited` | Time an order spent in the queue and in the rate limiter. |
| `order update` | Every Kite update for a momentum order: status, fill, average, rejection reason. |
| `stop moved` / `asking to move the stop` | Trailing steps. |
| `closed at` | Exit price, reason, best profit, time held, trade P&L and day P&L. |
| `TRACE <symbol>` | Every tick, window and candle for the stocks in `momentum.trace-symbols`. |

Next to the log, under `logs/` (copied to S3 at shutdown), the CSVs for later analysis:

- `momentum-candles-<date>.csv`: one row per watched stock per 15-second (`candle-seconds`) candle
  all day, traded stocks included (open, high, low, close, volume, tick count, and the best bid, best
  ask and top-5 quantity of each side at the candle's last tick), about 100 MB a day, so other signal
  and stop settings can be replayed on the same day.
- `momentum-universe-<date>.csv`: every stock in the price band at 09:55, with its traded value in
  crore, buy-sell gap and whether it was watched or why not.
- `momentum-signals-<date>.csv`: every signal, taken or skipped and why, with its candle (start,
  move, volume, volume over the biggest before it) and the order book at the signal. Signals before
  `entry-start` are recorded too, with what would have happened.
- `momentum-trades-<date>.csv` and `momentum-trades-tight-stop-<date>.csv`: each closed trade with
  signal, entry and exit times, seconds held, the same candle and order-book columns, and traded value
  in crore at the 09:55 pick and at the signal. `momentum-events-<date>.csv` has each entry and trail step.
`GET /api/momentum/status` returns the same counters for the whole day.

## Architecture

Ticks arrive on one WebSocket and fan out from a single point; orders leave through a single
point that checks margin first. Adding a strategy means describing a trade, not opening a
socket or placing an order.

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

### Layout

```
src/main/java/com/example/kite_connect_test/
├── config/          KiteConnect bean, DynamoDB client, lot sizes
├── controller/      REST endpoints: auth, trade submission, exits
├── dto/             Client and server trade payloads
├── model/           TradeItem, LegItem, CandleOHLC, SuperTrendResult
├── service/
│   ├── NiftyStrategyService     The hub: strategies, trade book, risk engine
│   ├── EmaSuperTrendStrategy    EMA, ATR and SuperTrend
│   ├── CandleService            15-second OHLC from ticks
│   └── DynamoDbService          Trade persistence
├── ticker/          TickerManager: the Kite WebSocket and tick fan-out
├── util/            StrategyUtil: margin checks, order placement, lookups
└── websocket/       STOMP publishers for the dashboard
```

---

## Getting started

### Prerequisites

- JDK 17+
- A [Kite Connect](https://kite.trade) subscription and an app with an API key and secret
- AWS credentials with DynamoDB access, and a `TradeItem` table in `ap-south-1`

### Configuration

Credentials are read from the environment. Spring's relaxed binding maps them, and
environment variables take precedence over `application.properties`:

```bash
export KITE_API_KEY=your_api_key
export KITE_API_SECRET=your_api_secret
```

**Never commit real credentials.** `application.properties` is tracked, so anything placed
there ends up in git history permanently.

### Page login and https

The dashboard and every API call need a login. There is one user: the username comes from
`KITE_UI_USERNAME` (default `kg`) and the password from `KITE_UI_PASSWORD`. With no password set
the app still starts and trades, but nobody can log in. Five wrong passwords from one IP lock that
IP out for 15 minutes. Sessions last 8 hours; **Log out** is at the top right of the page.
API calls without a session get `401`; page visits, including `/api/strategy/login` and the Kite
callback, go to the login page and carry on to where you were once you sign in.

Tick **Remember me on this computer** on the login page to keep that one browser logged in for
30 days, across the new EC2 instance each day. The browser gets a signed cookie (HttpOnly,
SameSite=Lax, https-only when https is on); other browsers and devices still need the password.
The cookie is signed with a key derived from `KITE_API_SECRET` and a fingerprint of the page
password, so changing either one logs out every remembered browser. **Log out** removes it from
that browser.

https is switched on with Spring Boot's own settings, which the start script sets only when it
finds the certificate:

```bash
export SERVER_SSL_ENABLED=true
export SERVER_SSL_KEY_STORE=/home/ec2-user/kite-ui.p12
export SERVER_SSL_KEY_STORE_TYPE=PKCS12
export SERVER_SSL_KEY_STORE_PASSWORD=...
```

With https on, the session cookie is `Secure`, `HttpOnly` and `SameSite=Lax`, and plain http on
9899 is refused. The certificate is self-signed (made once with `keytool`), so the browser warns
the first time.

### Run

```bash
./mvnw spring-boot:run
```

The dashboard is at <http://localhost:9899>.

### Daily login

Kite access tokens expire each morning, so this is a manual step regardless of setup:

1. Open `https://kite.zerodha.com/connect/login?v=3&api_key=YOUR_API_KEY`.
2. Log in. Copy `request_token=...` out of the address bar after the redirect.
3. Paste it into the dashboard, which posts to `/api/strategy/set-token`.

The app exchanges it for an access token, opens the WebSocket, and the strategies take over.
`POST /api/strategy/set-access-token` skips the exchange if you already hold a valid token.

---

## Deployment

There is no permanent server. A fresh EC2 instance is launched each morning and **terminated**
after the close, so nothing is billed or left running between sessions and every day starts
from a clean AMI. Three Lambdas drive that cycle, each in its own repository:

| Repository | Role |
|---|---|
| [start-ec2-lambda-kite](https://github.com/kgoel9899/start-ec2-lambda-kite) | Launches the instance and boots the app |
| [stop-ec2-lambda-kite](https://github.com/kgoel9899/stop-ec2-lambda-kite) | Terminates it after the close |
| [delete-dynamo-s3-items-lambda-kite](https://github.com/kgoel9899/delete-dynamo-s3-items-lambda-kite) | Clears the previous session's data |

```
 morning   ──►  start-ec2-lambda-kite
                  RunInstances from AMI_ID, tagged CreatedFor=Kite
                  user-data installs Java 17, pulls app.jar from S3,
                  reads the Kite key and secret and the page login from SSM
                  Parameter Store (/kite/api-key, /kite/api-secret,
                  /kite/ui-username, /kite/ui-password) into the environment,
                  and, if S3_KEYSTORE_PATH is set, pulls the https certificate
                  and reads its password from /kite/tls-keystore-password,
                  runs it with --spring.profiles.active=prod
                  registers a systemd unit that ships logs to S3 on shutdown
                  tries SUBNET_ID_A → B → C, so one full AZ doesn't lose the day
                                    │
                                    ▼
                            the trading session
                                    │
 after close ──►  stop-ec2-lambda-kite
                   finds everything tagged CreatedFor=Kite and terminates it
                   the shutdown unit uploads app.log and logs/ to S3 first
                                    │
                                    ▼
 housekeeping ──►  delete-dynamo-s3-items-lambda-kite
                    empties the TradeItem table and the bucket's working
                    folders, leaving top-level objects and cost reports alone
```

Two consequences worth knowing. **Instances are terminated, not stopped**, so there is no EBS
bill between sessions and no state carried over — which is why the shutdown unit exists:
`app.log` and everything under `logs/` (the momentum trade CSV and event log) are copied to S3
before the instance dies, because nothing on its disk survives. And **the app jar is deployed
by uploading it to S3**, not by copying it to a host; the next morning's launch picks up
whatever is there.

The start Lambda takes all of its configuration from environment variables — `AMI_ID`,
`INSTANCE_TYPE`, `S3_JAR_PATH`, `S3_KEYSTORE_PATH`, `S3_PATH`, `KEY_NAME`, `SECURITY_GROUP_ID`, `SUBNET_ID_A/B/C`
and `IAM_INSTANCE_PROFILE_ARN` — so no account-specific values live in that repository.

---

## API

| Endpoint | Purpose |
|---|---|
| `GET /api/strategy/login` | Redirect into Kite's login |
| `POST /api/strategy/set-token` | Exchange a request token for an access token |
| `POST /api/strategy/set-access-token` | Set an access token directly |
| `GET /api/strategy/trades` | The live trade book |
| `GET /api/strategy/trade/{tradeId}` | One trade with its P&L |
| `POST /api/strategy/execute` | Submit a custom multi-leg trade |
| `POST /api/strategy/exit-leg` | Exit a single leg |
| `POST /api/strategy/exit-trade` | Exit one trade |
| `POST /api/strategy/exit-all-trades` | Exit everything |
| `DELETE /api/strategy/delete-trade/{tradeId}` | Remove a trade record |

---

## Risk controls

The risk engine sits between every strategy and the broker, so a new strategy inherits all of
it by describing a trade rather than by placing an order.

- **Margin is checked before the order, not after the rejection.** Kite's margin API is
  called with the trade's legs and the trade is skipped if funds are short. This matters most
  for multi-leg orders, where a partial fill leaves an unhedged position.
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
  trade book, so a leg closed by hand in the Kite app is recorded rather than fought over.
- **Everything intraday is closed at 15:15**, ahead of the broker's own auto square-off, so
  the exit price lands in this system's own records.

Tick-driven P&L updates are guarded by a compare-and-set flag so a slow pass cannot overlap
the next one, and broker order callbacks are drained by a single-threaded executor so two
updates never mutate the same trade at once.

---

## Disclaimer

This is personal software, published as a portfolio piece. It is not investment advice, not a
product, and carries no warranty of any kind.

Trading leveraged intraday options can lose money faster than it makes it, and automation
removes the pause where a human would have reconsidered. If you run this, run it in paper
mode first, understand every strategy before enabling it, and accept that any losses are
yours alone.
