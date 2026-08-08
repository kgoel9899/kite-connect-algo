# AWS Monitoring Setup

> **CloudWatch is OFF by default and costs nothing until you turn it on.**
> `momentum.metrics-mode=OFF` ships disabled; both publishers return on their first line.
> Read [section 0](#0-do-you-actually-need-this) before enabling any of this.

How to get the momentum scanner's logs and metrics into CloudWatch, and what to alarm on.
For the instance itself — IAM, deployment, access, scheduling — see
[aws-setup.md](aws-setup.md).

## Two ways to get metrics there

`momentum.metrics-mode` picks one. They produce the same metric names in the same namespace,
so every alarm, dashboard and query below works unchanged either way.

| Mode | How it works | Needs |
|---|---|---|
| `OFF` | nothing is emitted, nothing is billed | — |
| `EMF` | one JSON line per minute to `momentum-metrics.json`; the CloudWatch agent ships it and CloudWatch Logs turns it into metrics on ingestion | the agent installed on the box |
| `CLOUDWATCH` | the app calls `PutMetricData` itself | AWS credentials resolvable by the app |

`EMF` keeps the app free of AWS calls entirely — it writes a file and something else deals
with it, so nothing in the metrics path can fail and take the strategy with it. That is the
right default on EC2, where the agent is already there shipping the other logs.

`CLOUDWATCH` is for when the agent is not — running off EC2, in a container without the
agent, or on a laptop. It also does one thing EMF cannot: latency is sent as a **full
distribution** rather than as precomputed percentiles, so CloudWatch keeps the shape and
computes the statistic at query time. An alarm can move from p99 to p99.9, or a dashboard
show p50 and p99 together, without the application changing. See
[section 10](#10-the-putmetricdata-path) for the details and the trade-offs.

---

## 0. Do you actually need this?

CloudWatch costs roughly **₹240/month** for the full setup, which is a third of a
market-hours-only infrastructure bill. That is worth it in some situations and a waste in
others, so decide deliberately rather than by default.

### What you already get for free

All of this works with `metrics-mode=OFF` and no AWS anything:

| | Where |
|---|---|
| Latency percentiles, drop counts, queue headroom, verdicts | `GET /api/momentum/health` |
| The same figures every 60 seconds | application log / stdout |
| Full trade lifecycle | `logs/momentum-events.log` |
| One row per closed trade with P&L and charges | `logs/momentum-trades.csv` |
| Live trade book | `GET /api/momentum/trades` |

The only thing CloudWatch adds is **someone telling you** rather than you having to look.

### When it is worth paying for

**In paper mode: no.** Nothing is at risk. An unprotected position is imaginary, a dead feed
costs you some data, and you can check `/health` whenever you think of it. Skip it.

**Running live: probably yes.** ₹240/month against a single unprotected ₹1,00,000 position
is not a close call — that one alarm pays for years of the subscription the first time it
fires. The others are cheaper insurance on the same bet.

### Cheaper middle ground

Custom metrics are $0.30 each per month, so the bill scales with how many you publish. If
you want alerting without the full set, keep only the three that represent real money and
delete the rest of the alarms:

| Metric | Alarm | ₹/month |
|---|---|---|
| `UnprotectedPositions` | a filled position has no stop | 35 |
| `TicksDropped` | trading on incomplete data | 35 |
| `AggregatorRunning` | the process died | 35 |
| **Total** | | **≈ ₹105** |

For durable trade records without CloudWatch at all, a nightly `aws s3 sync` of
`logs/*.csv` costs about **₹5/month** and is a better home for analysis data than a log
group.

---

## 1. What the app produces

| File | Contents | Ship to CloudWatch? |
|---|---|---|
| `${LOG_DIR}/momentum-metrics.json` | One EMF line per minute (mode `EMF` only) | **Yes — this becomes metrics** |
| `${LOG_DIR}/momentum-events.log` | Trade lifecycle, one line per event | Yes — for text alarms and forensics |
| `${LOG_DIR}/momentum-trades.csv` | One row per closed trade | Optional. S3 is a better home for analysis |
| stdout | Everything | Already captured if you run under systemd/ECS |

Turn the metrics line on:

```properties
momentum.metrics-mode=EMF              # or CLOUDWATCH — see section 10
momentum.metrics-namespace=MomentumScanner
momentum.metrics-environment=prod      # or "paper" — alarms are per-environment
```

And point `LOG_DIR` somewhere real:

```
java -DLOG_DIR=/var/log/kite -jar kite-connect-test-0.0.1-SNAPSHOT.jar
```

Sections 3 and 9 below are the `EMF` path specifically — in `CLOUDWATCH` mode the agent is
not involved in metrics at all, though you still want it for the **event log**, which is
what section 6's text alarms and every post-mortem read from.

---

## 2. What an EMF line looks like

One JSON object per line. The `_aws` block is what CloudWatch keys on; everything else is a
plain value it reads as a metric.

```json
{"TicksIngested":29220,"TicksDropped":0,"TicksPerSecond":487.0,
 "ProcessingLagP50":0,"ProcessingLagP99":4,"ProcessingLagMax":61,
 "FeedLatencyP50":180,"FeedLatencyP99":690,"SealDelayP99":44,
 "QueueDepth":12,"QueuePeakUtilisation":0.4,"UnprotectedPositions":0,
 "OpenPositions":2,"NetPnl":-1731.54,"RealOrdersEnabled":0,"AggregatorRunning":1,
 "_aws":{"Timestamp":1770000000000,
   "CloudWatchMetrics":[{"Namespace":"MomentumScanner",
     "Dimensions":[["Environment"]],
     "Metrics":[{"Name":"TicksDropped","Unit":"Count"},
                {"Name":"ProcessingLagP99","Unit":"Milliseconds"}]}]},
 "Environment":"prod"}
```

Two behaviours worth knowing:

**Counters are per-interval deltas, not running totals.** `TicksDropped: 0` means "none in
the last minute", not "none ever". That is what makes a `Sum` alarm over 5 minutes mean
"dropping right now" instead of "dropped at some point today".

**Latency metrics are absent when nothing was measured.** A minute with no ticks produces no
`ProcessingLagP99` rather than a zero, because zero would read as perfect performance and
drag every average down. Set `--treat-missing-data notBreaching` on those alarms.

---

## 3. CloudWatch agent

Required for `metrics-mode=EMF`. In `CLOUDWATCH` mode you can drop the
`momentum-metrics.json` entry from `collect_list` — no such file is written — but keep the
rest: the event log and the host metrics are worth having under either mode.

Install (Amazon Linux 2023):

```bash
sudo dnf install -y amazon-cloudwatch-agent
```

`/opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json`:

```json
{
  "agent": { "run_as_user": "cwagent" },
  "logs": {
    "logs_collected": {
      "files": {
        "collect_list": [
          {
            "file_path": "/var/log/kite/momentum-metrics.json",
            "log_group_name": "/kite/momentum/metrics",
            "log_stream_name": "{instance_id}",
            "retention_in_days": 30
          },
          {
            "file_path": "/var/log/kite/momentum-events.log",
            "log_group_name": "/kite/momentum/events",
            "log_stream_name": "{instance_id}",
            "retention_in_days": 90,
            "multi_line_start_pattern": "^\\d{4}-\\d{2}-\\d{2}"
          }
        ]
      }
    }
  },
  "metrics": {
    "namespace": "MomentumScanner/Host",
    "append_dimensions": { "InstanceId": "${aws:InstanceId}" },
    "metrics_collected": {
      "mem": { "measurement": ["mem_used_percent"] },
      "disk": { "measurement": ["used_percent"], "resources": ["/"] },
      "cpu": { "measurement": ["cpu_usage_active"], "totalcpu": true }
    }
  }
}
```

Start it:

```bash
sudo /opt/aws/amazon-cloudwatch-agent/bin/amazon-cloudwatch-agent-ctl \
  -a fetch-config -m ec2 -s \
  -c file:/opt/aws/amazon-cloudwatch-agent/etc/amazon-cloudwatch-agent.json
```

The instance role needs `CloudWatchAgentServerPolicy`.

> **`/var/log/kite` must be readable by `cwagent`**, and the disk metric matters more than it
> looks: these logs roll daily and a full disk stops logback writing, which takes the trade
> record with it.

Metrics appear under the `MomentumScanner` namespace within a minute or two of the first
line.

**Publish before creating the alarms in section 5.** `put-metric-alarm` will happily accept
a metric CloudWatch has never seen -- the alarm simply sits in `INSUFFICIENT_DATA` -- but the
two alarms that use `treat-missing-data breaching` interpret "no data" as a fault and will
page you the moment they are created. Confirm the metrics are arriving first.

---

## 4. SNS topic

```bash
aws sns create-topic --name kite-momentum-alerts
aws sns subscribe --topic-arn arn:aws:sns:ap-south-1:<ACCOUNT>:kite-momentum-alerts \
  --protocol email --notification-endpoint you@example.com
```

Confirm the subscription from your inbox. For anything you want to wake up to, add SMS:

```bash
aws sns subscribe --topic-arn arn:aws:sns:ap-south-1:<ACCOUNT>:kite-momentum-alerts \
  --protocol sms --notification-endpoint +91XXXXXXXXXX
```

---

## 5. Alarms

Set once:

```bash
TOPIC=arn:aws:sns:ap-south-1:<ACCOUNT>:kite-momentum-alerts
NS=MomentumScanner
DIM="Name=Environment,Value=prod"
```

### Tier 1 — act immediately

**A filled position has no stop.** The single most expensive failure mode: a ₹1,00,000
position with nothing protecting it.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-unprotected-position \
  --alarm-description "A filled position has no protective stop. Square it off by hand." \
  --namespace $NS --metric-name UnprotectedPositions --dimensions $DIM \
  --statistic Maximum --period 60 --evaluation-periods 1 \
  --threshold 0 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**Ticks are being dropped.** The strategy is now trading on incomplete data.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-ticks-dropped \
  --alarm-description "Tick queue overflowed; candles are incomplete" \
  --namespace $NS --metric-name TicksDropped --dimensions $DIM \
  --statistic Sum --period 300 --evaluation-periods 1 \
  --threshold 0 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**The aggregator stopped.** Covers a crash, a hung thread, and the process dying — in the
last case the metric stops arriving entirely, which is why this one alarms on missing data.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-aggregator-down \
  --alarm-description "No heartbeat, or the aggregator is not running" \
  --namespace $NS --metric-name AggregatorRunning --dimensions $DIM \
  --statistic Minimum --period 300 --evaluation-periods 1 \
  --threshold 1 --comparison-operator LessThanThreshold \
  --treat-missing-data breaching --alarm-actions $TOPIC
```

**The feed went quiet during market hours.** Zero ticks with the socket up means the
subscription is dead — silent and invisible without this.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-feed-silent \
  --alarm-description "Almost no ticks during market hours" \
  --namespace $NS --metric-name TicksPerSecond --dimensions $DIM \
  --statistic Average --period 300 --evaluation-periods 2 \
  --threshold 1 --comparison-operator LessThanThreshold \
  --treat-missing-data breaching --alarm-actions $TOPIC
```

> This one fires every evening unless you suppress it outside 09:15–15:30 IST (03:45–10:00
> UTC). Either delete/recreate it on a schedule, or put it in a composite alarm gated on
> `AggregatorRunning`. Simplest is an EventBridge rule calling `disable-alarm-actions` at
> 15:35 IST and `enable-alarm-actions` at 09:15 IST.

### Tier 2 — investigate today

**Processing lag.** The leading indicator: by the time ticks are dropping you have already
lost data, and this is what climbs first.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-processing-lag \
  --alarm-description "Aggregator falling behind the feed" \
  --namespace $NS --metric-name ProcessingLagP99 --dimensions $DIM \
  --statistic Maximum --period 300 --evaluation-periods 2 \
  --threshold 250 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**Windows closing late** — the strategy is acting on stale windows.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-seal-delay \
  --namespace $NS --metric-name SealDelayP99 --dimensions $DIM \
  --statistic Maximum --period 300 --evaluation-periods 2 \
  --threshold 1000 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**Queue headroom shrinking** — early warning well before drops start.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-queue-pressure \
  --namespace $NS --metric-name QueuePeakUtilisation --dimensions $DIM \
  --statistic Maximum --period 300 --evaluation-periods 1 \
  --threshold 40 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**Orders being rejected** — wrong product type, a banned stock, or no margin.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-orders-rejected \
  --namespace $NS --metric-name OrdersRejected --dimensions $DIM \
  --statistic Sum --period 300 --evaluation-periods 1 \
  --threshold 2 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

### Tier 3 — the one you hope never fires

**Real orders enabled.** Not a fault, but you want to know the instant it is on — especially
if you did not do it.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-real-orders-live \
  --alarm-description "Momentum is placing REAL orders" \
  --namespace $NS --metric-name RealOrdersEnabled --dimensions $DIM \
  --statistic Maximum --period 60 --evaluation-periods 1 \
  --threshold 0 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

**Daily loss limit.** `NetPnl` is cumulative for the session, so `Minimum` catches the worst
point reached.

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-daily-loss \
  --alarm-description "Session net P&L below the daily limit" \
  --namespace $NS --metric-name NetPnl --dimensions $DIM \
  --statistic Minimum --period 300 --evaluation-periods 1 \
  --threshold -10000 --comparison-operator LessThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

---

## 6. Text alarms from the event log

Some failures are better caught as words than numbers. Metric filters turn matching log
lines into a metric you can alarm on the same way.

```bash
# "POSITION IS UNPROTECTED" — belt and braces alongside the numeric alarm above
aws logs put-metric-filter \
  --log-group-name /kite/momentum/events \
  --filter-name unprotected-position \
  --filter-pattern '"POSITION IS UNPROTECTED"' \
  --metric-transformations \
      metricName=UnprotectedPositionLog,metricNamespace=$NS,metricValue=1,defaultValue=0

# The real/paper switch being flipped, from either direction
aws logs put-metric-filter \
  --log-group-name /kite/momentum/events \
  --filter-name mode-switched \
  --filter-pattern '"MODE     switched to"' \
  --metric-transformations \
      metricName=ModeSwitched,metricNamespace=$NS,metricValue=1,defaultValue=0

# Stop could not be moved, so a trail silently stopped trailing
aws logs put-metric-filter \
  --log-group-name /kite/momentum/events \
  --filter-name trail-failed \
  --filter-pattern '"could not move stop"' \
  --metric-transformations \
      metricName=TrailFailed,metricNamespace=$NS,metricValue=1,defaultValue=0
```

Then alarm on those metric names exactly as in section 5.

Useful for hand-searching in Logs Insights:

```
fields @timestamp, @message
| filter @message like /POSITION IS UNPROTECTED|REJECTED|FAILED/
| sort @timestamp desc
| limit 50
```

---

## 7. Dashboard

```bash
aws cloudwatch put-dashboard --dashboard-name momentum --dashboard-body '{
  "widgets": [
    {"type":"metric","width":12,"height":6,"properties":{
      "title":"Processing lag (ms)","region":"ap-south-1","stat":"Maximum",
      "metrics":[["MomentumScanner","ProcessingLagP50","Environment","prod"],
                 [".","ProcessingLagP99",".","."],
                 [".","ProcessingLagMax",".","."]]}},
    {"type":"metric","width":12,"height":6,"properties":{
      "title":"Ticks","region":"ap-south-1","stat":"Sum",
      "metrics":[["MomentumScanner","TicksIngested","Environment","prod"],
                 [".","TicksDropped",".","."],
                 [".","LateTicksDropped",".","."]]}},
    {"type":"metric","width":12,"height":6,"properties":{
      "title":"Feed latency + seal delay (ms)","region":"ap-south-1","stat":"Maximum",
      "metrics":[["MomentumScanner","FeedLatencyP99","Environment","prod"],
                 [".","SealDelayP99",".","."]]}},
    {"type":"metric","width":12,"height":6,"properties":{
      "title":"Strategy","region":"ap-south-1","stat":"Sum",
      "metrics":[["MomentumScanner","SignalsEmitted","Environment","prod"],
                 [".","EntriesPlaced",".","."],
                 [".","EntriesFilled",".","."],
                 [".","OrdersRejected",".","."]]}},
    {"type":"metric","width":24,"height":6,"properties":{
      "title":"Positions and P&L","region":"ap-south-1","stat":"Maximum",
      "metrics":[["MomentumScanner","OpenPositions","Environment","prod"],
                 [".","PendingEntries",".","."],
                 [".","NetPnl",".",".",{"yAxis":"right"}]]}}
  ]}'
```

---

## 8. Cost

Running the instance during market hours only (09:00-15:45, ~21 trading days = 142 hours):

| Item | Volume | ≈ ₹/month |
|---|---|---|
| Custom metrics from EMF | 29 metrics, prorated hourly | **150** |
| Alarms | 10 standard, billed regardless of data | 88 |
| Logs ingestion | ~70 MB | 5 |
| Logs storage | ~200 MB | 2 |
| Dashboard | 1 (first 3 free) | 0 |
| **Total** | | **≈ ₹245** |

In `CLOUDWATCH` mode it is slightly cheaper: 23 metrics instead of 29 (three distributions in
place of nine precomputed percentiles) is about ₹120, plus ₹8 of API calls, and the metrics
log group goes away — call it **₹220**.

Custom metrics dominate at $0.30 each, so the bill is essentially "how many metrics did you
publish". Levers, in order of effect:

1. **Publish fewer metrics.** `SyntheticTimestamps`, `CandlesSealed`, `TrackedInstruments`,
   `ProcessingLagP50` and `FeedLatencyP50` are informational and cost the same as the ones
   you alarm on. Dropping those five saves ~₹130.
2. **Keep only the alarms that represent money** — see [section 0](#0-do-you-actually-need-this)
   for a ₹105 setup covering the three failures that matter.
3. **Turn it off entirely** while in paper mode. It is off by default.

Two billing details worth knowing. **Alarms are billed per alarm-month regardless of
whether any data arrives**, so an alarm on a metric you stopped publishing still costs
₹9/month. And **custom metrics are documented as prorated hourly**, which is why 142 hours
of publishing costs ₹150 rather than the ₹770 a full month would — verify that on your
first bill, because if it is not prorated the lever in point 1 matters a great deal more.

---

## 9. Verifying it works

### Mode `CLOUDWATCH`

Only two things can go wrong, and both say so in the application log — grep it for
`CloudWatch client ready` (built) or `PutMetricData failed` / `Could not build the CloudWatch
client` (not). Then confirm from the other end:

```bash
aws cloudwatch list-metrics --namespace MomentumScanner
aws sts get-caller-identity        # is this the identity you granted PutMetricData to?
```

### Mode `EMF`

```bash
# 1. The app is writing EMF, and it is valid JSON
tail -1 /var/log/kite/momentum-metrics.json | jq .

# 2. The agent is shipping it
aws logs tail /kite/momentum/metrics --since 5m

# 3. CloudWatch extracted the metrics
aws cloudwatch list-metrics --namespace MomentumScanner

# 4. A metric has datapoints
aws cloudwatch get-metric-statistics \
  --namespace MomentumScanner --metric-name TicksPerSecond \
  --dimensions Name=Environment,Value=prod \
  --start-time "$(date -u -d '1 hour ago' +%Y-%m-%dT%H:%M:%S)" \
  --end-time "$(date -u +%Y-%m-%dT%H:%M:%S)" \
  --period 300 --statistics Average

# 5. Alarms exist and are not stuck in INSUFFICIENT_DATA
aws cloudwatch describe-alarms --alarm-name-prefix momentum \
  --query 'MetricAlarms[].{Name:AlarmName,State:StateValue}' --output table

# 6. The pipe end to end
aws sns publish --topic-arn $TOPIC --subject "test" --message "alerting works"
```

If step 3 returns nothing, the EMF line is malformed or the agent is not shipping it —
CloudWatch stores an invalid EMF line as an ordinary log event and creates no metric,
silently. Check step 1 first, then that the log group in step 2 is receiving anything.

---

## 10. The PutMetricData path

`MomentumCloudWatchPublisher` sends the same metrics over the API instead of through a file.
The AWS SDK v2 is already a dependency of this project — DynamoDB pulls in the whole core —
so this adds one service module (`software.amazon.awssdk:cloudwatch`), not a new stack.

```properties
momentum.metrics-mode=CLOUDWATCH
momentum.metrics-namespace=MomentumScanner
momentum.metrics-environment=prod
# Blank uses the SDK default chain, which on EC2 resolves the instance's own region.
momentum.aws-region=ap-south-1
```

The instance role (or whatever the default credentials chain resolves) needs
`cloudwatch:PutMetricData`. That single permission is the whole requirement — there is no
log group, no agent, and no file involved. If you followed
[aws-setup.md §4](aws-setup.md#4-iam-role) the role already has it:
`CloudWatchAgentServerPolicy` includes `PutMetricData`.

### Latency arrives as a distribution

This is the reason to prefer it if you care about the latency numbers. Rather than sending
`ProcessingLagP50` / `P99` / `Max` as three separate precomputed metrics, it sends
`ProcessingLag` once in the **Values/Counts** form: the histogram's non-empty buckets as
values, their occupancy as counts. CloudWatch stores the distribution and computes whatever
statistic you ask for at query time.

```bash
# Any percentile, decided when you ask rather than when you published
aws cloudwatch get-metric-statistics \
  --namespace MomentumScanner --metric-name ProcessingLag \
  --dimensions Name=Environment,Value=prod \
  --start-time "$(date -u -d '1 hour ago' +%Y-%m-%dT%H:%M:%S)" \
  --end-time "$(date -u +%Y-%m-%dT%H:%M:%S)" \
  --period 300 --extended-statistics p50 p99 p99.9
```

Alarms use `--extended-statistic p99` in place of `--statistic Maximum`:

```bash
aws cloudwatch put-metric-alarm \
  --alarm-name momentum-processing-lag \
  --namespace $NS --metric-name ProcessingLag --dimensions $DIM \
  --extended-statistic p99 --period 300 --evaluation-periods 2 \
  --threshold 250 --comparison-operator GreaterThanThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC
```

The three latency metrics are `ProcessingLag`, `FeedLatency` and `SealDelay` — note the
absent `P50`/`P99` suffix, which is how you tell the two modes' metrics apart in the console.
Everything else keeps the name it has under EMF.

The API caps a Values/Counts datum at **150 values**. A histogram wider than that is merged
into 150 contiguous groups by count-weighted mean, so the total observation count is
preserved exactly and only the resolution within a group is lost.

### What it costs

The same $0.30 per custom metric per month, plus **$0.01 per 1,000 API requests**. At one
call a minute for 142 market hours that is 8,520 requests, about **₹8/month** — the API
charge is noise next to the metrics themselves. Sending latency as three distributions
rather than nine precomputed percentiles also removes six custom metrics, roughly **₹30/month
cheaper** than the EMF set while carrying strictly more information.

### How it stays out of the way

The design constraint is that metrics must never be able to damage the strategy:

- **Assembled on the heartbeat thread, sent on its own.** The heartbeat runs on Spring's
  shared scheduler, which is single-threaded here — a blocking API call on it would stall
  `CandleService` and every `NiftyStrategyService` cron. The send goes to a dedicated thread
  with a two-deep queue and `DiscardOldestPolicy`: if CloudWatch is slow, stale metrics are
  dropped rather than allowed to back up.
- **Failures are never retried.** By the next heartbeat there is fresher data to send, and a
  retry would only compete with it.
- **A client that cannot be built disables metrics for the run.** No region, no credentials —
  it logs once and stops, rather than the same stack trace every minute until close.
- **An interval that measured nothing sends nothing**, exactly as under EMF, so a quiet
  minute leaves a gap rather than a zero that reads as perfect performance.

---

## 11. Immediate alerts from the app

An alarm evaluates on a period — the fastest useful configuration in section 5 is a
60-second period with one evaluation period, so roughly a minute passes before it fires.
For most of what is alarmed on, a minute is fine.

For one failure it is not: **a filled position with no working stop.** That is ₹1,00,000 of
exposure with nothing under it, and it is worth knowing about in seconds rather than
minutes. `MomentumAlerter` publishes straight to SNS from the code path that gives up on
placing the stop, after `stop-placement-max-attempts` retries have all failed.

```properties
momentum.alert-topic-arn=arn:aws:sns:ap-south-1:<ACCOUNT>:kite-momentum-alerts
momentum.alert-cooldown-seconds=900
```

Blank — the default — disables the publish. The needed permission is `sns:Publish` on that
topic; the topic itself is the one from [section 4](#4-sns-topic), so the same email or SMS
subscription receives both these and the alarms.

Three properties of it worth knowing, since it runs on the order-update thread:

- **It always logs at ERROR**, configured or not, reachable or not. SNS is the fast path;
  the log is the record.
- **It never throws.** An exception here would disrupt order handling for every strategy in
  the application, not just this one.
- **It has a per-key cooldown** (15 minutes by default). A stop that cannot be placed usually
  cannot be placed repeatedly, and an SMS every few seconds is how you end up muting the
  alerts that matter.

This does not replace the `UnprotectedPositions` alarm — keep both. The alarm is the
backstop for the case where the process is too broken to send anything at all.
