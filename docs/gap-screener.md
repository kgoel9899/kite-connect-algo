# Gap Screener

Finds NSE stocks that left an **unfilled gap** in the last year and have now come back to it.

> **This needs Kite's historical data add-on**, which is billed separately from Connect
> (~₹2000/month). Without it every call is rejected. The scan notices and gives up after 25
> consecutive failures rather than spending twelve minutes collecting the same error two
> thousand times — but it will not produce results. See [section 6](#6-cost-and-rate-limits).

---

## 1. What counts as a gap

Two consecutive sessions whose **ranges do not overlap**, leaving a band of prices nobody
transacted at:

```
gap up                          gap down
                                     ┌──┐  prev low  99
     ┌──┐  today low  105            │  │
     │  │                            └──┘
     ╎  ╎  ← untraded band           ╎  ╎  ← untraded band 97..99
     ┌──┐  prev high  102            ┌──┐  today high 97
```

**This is not close-to-open.** A stock that opens well above yesterday's close but dips back
to touch it has left no gap, because those prices did trade. Only a true range separation
counts, which is the definition that makes the band act as a magnet later.

The band is what gets reported — `gapBottom` to `gapTop` — not a single price.

## 2. What counts as filled

A later session trading through the **far edge**: for an up-gap, any subsequent low at or
below the pre-gap high. Filled gaps are dropped entirely — they have already done the thing
that made them interesting.

Partial progress is kept and reported as `fillPercent`. A gap 40% filled means price has
eaten 40% of the band's height and reversed away.

The gap bar cannot fill its own gap. Its low *is* the near edge, so the walk forward starts
at the bar after it.

## 3. When a stock shows up

Two statuses, and a stock must be in one of them to appear at all:

| Status | Meaning |
|---|---|
| `FILLING` | The last close is **inside** the band. The gap is being filled right now |
| `APPROACHING` | The last close is outside but within `proximity-percent` of the near edge |

**Approach is directional.** An up-gap is only interesting while price is above it coming
down. A stock that has already broken below the band is not "about to fill it" — it has gone
through, and the level has stopped meaning anything. Same in reverse for a down-gap.

If a stock has several open gaps, the **nearest** is the one shown, with `openGapCount`
telling you how many others there are.

## 4. Using it

The panel is on the main UI page under **Gap Screener — NSE**.

Press **Run scan**. It takes around 12 minutes for the full list (see below) and reports
progress and an ETA while it runs. You can leave the page — the scan is server-side, and
reopening the page picks up a scan already in flight.

Results are sorted by **distance from the band**, closest first, so the top of the table is
where price is already in the gap.

| Column | Meaning |
|---|---|
| Status | `FILLING` or `APPROACHING` |
| Dir | Whether the stock gapped `UP` or `DOWN` when the band formed |
| Gap date / Age | When it formed, and how long it has been open |
| Gap band | The untraded range: `bottom – top` |
| Gap % | Band height against the pre-gap close |
| Last | Most recent daily close |
| Distance | Signed % from the last close to the near edge. `0` once inside |
| Filled | How much of the band has been eaten since it formed |
| Open gaps | Total unfilled gaps on this stock; `>1` means others exist further away |

### REST

```bash
curl -X POST localhost:9899/api/screener/gaps/scan      # start; 409 if already running
curl      localhost:9899/api/screener/gaps/status       # progress, ETA, config
curl      localhost:9899/api/screener/gaps              # results
curl     "localhost:9899/api/screener/gaps?status=FILLING&limit=20"
curl -X POST localhost:9899/api/screener/gaps/cancel
```

## 5. Configuration

All in `application.properties` under `screener.*`.

| Property | Default | Meaning |
|---|---|---|
| `screener.enabled` | `true` | False makes the endpoints inert and never calls Kite |
| `screener.lookback-days` | `365` | How far back to look |
| `screener.min-gap-percent` | `1.0` | Below this a gap is noise |
| `screener.max-gap-percent` | `25.0` | Above this, assumed to be a corporate action — see below |
| `screener.proximity-percent` | `2.0` | How close counts as "around the gap" |
| `screener.min-age-days` | `5` | A gap needs to age before it is a level |
| `screener.min-price` / `max-price` | `50` / `100000` | On the last close |
| `screener.min-avg-volume` | `50000` | Mean of the last 20 sessions |
| `screener.max-symbols` | `0` | `0` = every NSE equity. Set small to try it out quickly |
| `screener.historical-requests-per-second` | `3.0` | Kite's limit. Raising it earns 429s |
| `screener.max-consecutive-failures` | `25` | Give up; usually a missing add-on or a dead token |
| `screener.auto-scan-time` | *(empty)* | `HH:mm` to scan daily. Blank = manual only |

### Why big gaps are thrown away

A 1:2 split shows up as a flawless 50% "gap down" that will never fill. In a bare OHLC series
**nothing distinguishes a corporate action from real news** — same shape, same arithmetic. So
anything wider than `max-gap-percent` is treated as an adjustment artefact.

This does discard the occasional genuine 30% news gap. That is the right trade: a screen full
of splits is useless, and a stock that gapped 30% on news is not subtle enough to need a
screen to find it.

If you want to see what is being excluded, raise `max-gap-percent` to `100` and the splits
will be obvious — they sit at suspiciously round percentages with `fillPercent` of 0 and an
age measured in months.

## 6. Cost and rate limits

**Historical data is a paid Kite add-on**, separate from the Connect subscription. Roughly
₹2000/month at the time of writing. The rest of this application does not need it; this
screen does, because there is no other way to get a year of daily bars.

**One call per instrument, and no bulk form.** Kite allows 3 historical requests per second,
so ~2000 NSE equities takes about **12 minutes** end to end. That is a floor set by the API,
not by this code — it cannot be parallelised away, because the limit is per API key.

This is why the scan is a background job rather than something that happens inside a request,
and why `max-symbols` exists: set it to `50` to confirm the screen works before committing to
the full run.

Daily bars only change once a day, so there is no reason to scan more than once after the
close. `auto-scan-time=18:00` does that unattended.

## 7. Files

| File | Purpose |
|---|---|
| `screener/DailyBar` | One daily candle, decoupled from Kite's model so the logic is testable |
| `screener/Gap` | An unfilled band: edges, size, how much has been eaten |
| `screener/GapCandidate` | A stock plus the gap it has come back to |
| `screener/GapDetector` | **All the rules.** Pure arithmetic, no network, no clock |
| `screener/GapScreenerService` | The scan: instruments, pacing, progress, cancellation |
| `screener/GapScreenerController` | REST endpoints |
| `screener/GapScreenerProperties` | Every tunable |
| `GapDetectorTest` | 19 tests over handwritten series |

`GapDetector` holds every rule deliberately: it takes a list of bars and returns a verdict,
so a change to what qualifies is provable against a handwritten series instead of discovered
as a differently-shaped table after a twelve-minute scan.

## 8. Limits worth knowing

**Daily bars only.** A gap that formed and filled inside one session is invisible here. That
is intentional — this screen is about levels that persist, not intraday structure.

**The last close, not the live price.** Results reflect the most recent completed daily bar.
During market hours a stock may have moved into or out of its band since. Rescan after the
close for the authoritative picture, or treat `distancePercent` as of last night.

**No corporate-action adjustment beyond the size filter.** A 5% bonus issue creates a 5% gap
that looks entirely real and will sit in your results. The volume and price filters remove
most of the noise, not all of it.

**Survivorship.** Instruments are read live from Kite, so a stock delisted mid-year simply is
not in the list. Nothing here backfills history for names that have gone.
