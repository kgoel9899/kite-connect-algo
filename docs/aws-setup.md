# AWS Setup, From Zero

Everything needed to run this application on AWS: the instance, the IAM it needs, how to
reach the UI safely, how to keep your Kite credentials out of the repository, and how to
start and stop it around market hours.

Written for **ap-south-1 (Mumbai)** — closest to NSE, which matters for feed latency.

> **The web UI has a button that places real orders with your money.** The setup below opens
> **port 22 to your own IP address only**, and reaches the UI through an SSH tunnel. Do not
> shortcut this by opening port 9899 to the internet — that would put a live trading UI on a
> public address with no authentication in front of it.

---

## Contents

1. [What you are building](#1-what-you-are-building)
2. [Before you start](#2-before-you-start)
3. [Get the secrets out of the repository](#3-get-the-secrets-out-of-the-repository)
4. [IAM role](#4-iam-role)
5. [Security group](#5-security-group)
6. [Launch the instance](#6-launch-the-instance)
7. [Base software](#7-base-software)
8. [Deploy the application](#8-deploy-the-application)
9. [Reaching the UI](#9-reaching-the-ui)
10. [Kite app configuration and the daily token](#10-kite-app-configuration-and-the-daily-token)
11. [Start and stop around market hours](#11-start-and-stop-around-market-hours)
12. [Daily runbook](#12-daily-runbook)
13. [Enabling CloudWatch later](#13-enabling-cloudwatch-later)
14. [Deploying a new version](#14-deploying-a-new-version)
15. [Troubleshooting](#15-troubleshooting)
16. [Cost](#16-cost)

---

## 1. What you are building

```
   your laptop
        │  ssh -L 9899:localhost:9899   (port 22, your IP only)
        ▼
┌───────────────────────────────────────────────┐
│  EC2 t4g.small, ap-south-1                    │
│  inbound: 22 from your IP. Nothing else.      │
│                                               │
│   systemd ── java -jar kite-connect-test.jar  │
│                    │                          │
│                    ├─ :9899  web UI (localhost only, via the tunnel)
│                    ├─ /var/log/kite/*.log|csv │
│                    └─ outbound 443 ──────────────► Kite API + websocket
└───────────────────────────────────────────────┘
        ▲
        │  EventBridge Scheduler: start 09:00 IST, stop 15:45 IST
```

The only thing listening publicly is SSH, restricted to your own address. The trading UI is
never exposed — it is reached through the tunnel, on `localhost`.

---

## 2. Before you start

You need an AWS account, the AWS CLI configured locally, and an SSH client.

```bash
aws configure                      # region: ap-south-1
aws sts get-caller-identity        # confirms credentials work
```

Set these once per shell for the commands below:

```bash
export AWS_REGION=ap-south-1
export NAME=kite-momentum
```

Create the key pair you will use to reach the instance. **This is the only copy** — AWS does
not store the private half:

```bash
aws ec2 create-key-pair --key-name ${NAME} \
  --query KeyMaterial --output text > ~/.ssh/${NAME}.pem
chmod 400 ~/.ssh/${NAME}.pem
```

Running only during market hours, this comes to roughly **₹440/month**. See
[section 16](#16-cost).

---

## 3. Get the secrets out of the repository

`src/main/resources/application.properties` currently contains a live API key and secret,
and it is committed. Fix that before the code goes anywhere else.

**Rotate the secret first** at <https://developers.kite.trade/apps> — assume the committed
one is compromised, because it is in git history.

Then blank them in the properties file:

```properties
# application.properties -- supplied by the environment at runtime
kite.api.key=
kite.api.secret=
```

**No code change is needed.** Spring Boot's relaxed binding maps `kite.api.key` to the
environment variable `KITE_API_KEY`, and environment variables take precedence over
`application.properties`, so `@Value("${kite.api.key}")` in `AppConfig` picks up whichever is
set. Locally you can keep using the properties file; on the server the environment wins.

On the instance the credentials live in a root-owned file that only systemd reads
([section 8](#8-deploy-the-application)):

```bash
sudo install -d -m 700 /etc/kite
sudo tee /etc/kite/kite.env >/dev/null <<'ENV'
KITE_API_KEY=your_api_key
KITE_API_SECRET=your_api_secret
ENV
sudo chmod 600 /etc/kite/kite.env
```

`0600` and root-owned means the `kite` service account cannot read it, but systemd — which
runs as root — can, and passes the values to the JVM as environment variables. They are
never in the repository, never in the jar, and never in a world-readable file.

> Do not `echo` the secret into your shell history. Either use a heredoc as above while
> typing it, or `sudo nano /etc/kite/kite.env` and paste.

---

## 4. IAM role

The instance itself needs very little: it reaches Kite over the internet and keeps its
credentials in a local file. The role exists for two optional conveniences — pulling the jar
from S3 and pushing trade CSVs back — plus CloudWatch if you ever enable it.

**If you deploy the jar with `scp` and keep the CSVs on the instance, skip this section
entirely** and launch without `--iam-instance-profile`.

```bash
cat > trust.json <<'JSON'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow",
 "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
JSON

aws iam create-role --role-name ${NAME}-ec2 \
  --assume-role-policy-document file://trust.json

# Needed only if you enable CloudWatch later (section 13). Harmless now.
aws iam attach-role-policy --role-name ${NAME}-ec2 \
  --policy-arn arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy

# Only if you use S3 for the jar and the trade CSVs. Replace the bucket name.
cat > s3.json <<'JSON'
{"Version":"2012-10-17","Statement":[
 {"Effect":"Allow","Action":["s3:GetObject","s3:PutObject"],
  "Resource":"arn:aws:s3:::your-bucket/kite/*"}]}
JSON

aws iam put-role-policy --role-name ${NAME}-ec2 \
  --policy-name kite-s3 --policy-document file://s3.json

aws iam create-instance-profile --instance-profile-name ${NAME}-ec2
aws iam add-role-to-instance-profile \
  --instance-profile-name ${NAME}-ec2 --role-name ${NAME}-ec2
```

---

## 5. Security group

**One inbound rule: port 22, from your address only.** Port 9899 is never opened — the UI
comes through the SSH tunnel in [section 9](#9-reaching-the-ui).

```bash
VPC=$(aws ec2 describe-vpcs --filters Name=isDefault,Values=true \
      --query 'Vpcs[0].VpcId' --output text)

SG=$(aws ec2 create-security-group --group-name ${NAME}-sg \
     --description "Kite momentum: ssh from my IP only" --vpc-id $VPC \
     --query GroupId --output text)
echo "SG=$SG"

MYIP=$(curl -s https://checkip.amazonaws.com)
aws ec2 authorize-security-group-ingress --group-id $SG \
  --protocol tcp --port 22 --cidr ${MYIP}/32
```

Default egress is allow-all, which is what the app needs for Kite.

> **Your home IP will change.** When SSH starts timing out, that is usually why. Re-run:
>
> ```bash
> OLD=$(aws ec2 describe-security-groups --group-ids $SG \
>       --query 'SecurityGroups[0].IpPermissions[0].IpRanges[0].CidrIp' --output text)
> aws ec2 revoke-security-group-ingress --group-id $SG --protocol tcp --port 22 --cidr $OLD
> aws ec2 authorize-security-group-ingress --group-id $SG --protocol tcp --port 22 \
>   --cidr "$(curl -s https://checkip.amazonaws.com)/32"
> ```
>
> **Never widen this to `0.0.0.0/0`.** An open SSH port is scanned within minutes, and this
> box holds credentials that can trade your account.

---

## 6. Launch the instance

**t4g.small** — 2 vCPU Graviton, 2 GB. The application's real footprint is ~550 MB, most of
it the NFO instrument dump rather than the scanner. ARM is ~25% cheaper than the x86
equivalent and the JVM has first-class aarch64 builds.

```bash
AMI=$(aws ec2 describe-images --owners amazon \
  --filters 'Name=name,Values=al2023-ami-2023.*-kernel-6.1-arm64' \
            'Name=state,Values=available' \
  --query 'sort_by(Images,&CreationDate)[-1].ImageId' --output text)
echo "AMI=$AMI"

SUBNET=$(aws ec2 describe-subnets --filters Name=vpc-id,Values=$VPC \
         --query 'Subnets[0].SubnetId' --output text)

aws ec2 run-instances \
  --image-id $AMI --instance-type t4g.small \
  --key-name ${NAME} \
  --iam-instance-profile Name=${NAME}-ec2 \
  --security-group-ids $SG --subnet-id $SUBNET \
  --associate-public-ip-address \
  --credit-specification CpuCredits=unlimited \
  --block-device-mappings '[{"DeviceName":"/dev/xvda","Ebs":{"VolumeSize":20,"VolumeType":"gp3","DeleteOnTermination":true}}]' \
  --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=${NAME}}]" \
  --query 'Instances[0].InstanceId' --output text
```

Four flags worth understanding:

- **`--associate-public-ip-address`** — required, because SSH has to reach the box. This is
  an auto-assigned IP, billed at ~₹62/month for 142 hours and **only while the instance is
  running**, so the stop schedule keeps it cheap. It changes on every stop/start, which is
  why section 9 looks it up each morning rather than hard-coding it.
- **`--key-name`** — the key pair from section 2. Without it you cannot get in at all, and it
  cannot be added to a running instance afterwards.
- **`CpuCredits=unlimited`** — T-series baseline is 20% of 2 vCPUs sustained. This workload
  sits below that, but if a busy open pushes past it you want a few cents of surplus charge
  rather than CPU throttling, which would show up directly as `ProcessingLagP99` climbing.
- **20 GB gp3** — the jar is 40 MB and the OS ~3 GB; the rest is log headroom. EBS is billed
  even while the instance is stopped, so do not over-provision.

> **The subnet must be public** — one with a route to an internet gateway, which the default
> VPC's subnets have. The app needs outbound 443 to Kite, and you need inbound SSH. A private
> subnet would need a NAT gateway (~₹3,000/month, more than everything else combined) and
> still would not accept SSH.

Save the instance ID:

```bash
export IID=i-xxxxxxxxxxxx
aws ec2 wait instance-status-ok --instance-ids $IID
```

---

## 7. Base software

Look up the public IP and connect:

```bash
IP=$(aws ec2 describe-instances --instance-ids $IID \
     --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)

ssh -i ~/.ssh/${NAME}.pem ec2-user@$IP
```

If it times out, your IP has changed since section 5 — re-run the authorize command there.

```bash
sudo dnf update -y
sudo dnf install -y java-17-amazon-corretto-headless
java -version        # expect 17.x, aarch64
```

**Verify the clock.** Window closing depends on the local clock, so a drifting one produces
windows that close early or late. Amazon Linux 2023 ships chrony pointed at the Amazon Time
Sync Service, so this should already be correct:

```bash
chronyc tracking | grep -E 'Reference ID|System time'
```

`System time` should be within a few milliseconds. `169.254.169.123` as the reference is the
Amazon service and is what you want.

Optional, but makes reading logs easier since the application timestamps everything in IST:

```bash
sudo timedatectl set-timezone Asia/Kolkata
```

---

## 8. Deploy the application

### Directories

```bash
sudo useradd -r -s /sbin/nologin kite
sudo mkdir -p /opt/kite /var/log/kite
sudo chown kite:kite /opt/kite /var/log/kite
```

### The jar

Build locally and copy it straight up:

```bash
# on your laptop
./mvnw -DskipTests package
scp -i ~/.ssh/${NAME}.pem \
  target/kite-connect-test-0.0.1-SNAPSHOT.jar ec2-user@$IP:/tmp/app.jar
```

Then on the instance:

```bash
sudo mv /tmp/app.jar /opt/kite/app.jar
sudo chown kite:kite /opt/kite/app.jar
```

> S3 works too if you prefer not to depend on your laptop's copy — `aws s3 cp` up from
> local, `aws s3 cp` down on the instance using the role from section 4. `scp` is one fewer
> moving part for a 40 MB file.

### Credentials

From [section 3](#3-get-the-secrets-out-of-the-repository), `/etc/kite/kite.env` holds:

```
KITE_API_KEY=...
KITE_API_SECRET=...
```

root-owned, mode `0600`. systemd reads it as root and passes the values into the JVM's
environment; nothing has to be readable by the `kite` account, and the secrets never appear
in the jar, the properties file, or a process argument.

### systemd unit

```bash
sudo tee /etc/systemd/system/kite.service >/dev/null <<'UNIT'
[Unit]
Description=Kite momentum scanner
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=kite
EnvironmentFile=/etc/kite/kite.env
WorkingDirectory=/opt/kite
ExecStart=/usr/bin/java \
  -Xms512m -Xmx1200m \
  -XX:+UseSerialGC \
  -DLOG_DIR=/var/log/kite \
  -Duser.timezone=Asia/Kolkata \
  -jar /opt/kite/app.jar
Restart=on-failure
RestartSec=15
StandardOutput=append:/var/log/kite/app.log
StandardError=append:/var/log/kite/app.log

[Install]
WantedBy=multi-user.target
UNIT

sudo systemctl daemon-reload
sudo systemctl enable --now kite
sudo systemctl status kite
```

systemd reads `EnvironmentFile` as root before dropping to `User=kite`, which is what lets a
`0600` root-owned secrets file work with an unprivileged service account.

On the JVM flags: `-Xmx1200m` leaves room for the JVM's own overhead inside 2 GB.
`UseSerialGC` is deliberate — on a 2-vCPU box with a ~600 MB heap, G1's background threads
cost more than they return, and the serial collector's pauses at this heap size are well
under the 50ms that would matter to window closing.

`Restart=on-failure` matters: the process dying mid-session with open positions is the worst
case, and 15 seconds later it is back. Positions and resting orders live at the exchange, so
they survive; **in-memory trade state does not**, so a restart mid-session loses the link
between a live Kite order and the trade record. Check `/api/momentum/trades` against your
Kite positions after any unplanned restart.

---

## 9. Reaching the UI

Port 9899 is not open in the security group, so the UI is reached through an SSH tunnel.
From your laptop:

```bash
IP=$(aws ec2 describe-instances --instance-ids $IID \
     --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)

ssh -i ~/.ssh/${NAME}.pem -L 9899:localhost:9899 ec2-user@$IP
```

Leave that shell open and browse to **<http://localhost:9899>**.

`-L 9899:localhost:9899` forwards your local port to port 9899 *on the instance's loopback*,
so the app is reached without ever accepting a connection from outside. The traffic is
encrypted by SSH, and the UI's real-orders button stays unreachable to anyone else even if
they know the instance's address.

> Look the IP up each time — it changes on every stop/start under the schedule in
> [section 11](#11-start-and-stop-around-market-hours). A shell function saves the typing:
>
> ```bash
> kite-tunnel() {
>   local ip=$(aws ec2 describe-instances --instance-ids $IID \
>              --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
>   ssh -i ~/.ssh/kite-momentum.pem -L 9899:localhost:9899 ec2-user@$ip
> }
> ```
>
> The host key changes with the IP, so SSH will warn about it. `-o StrictHostKeyChecking=no
> -o UserKnownHostsFile=/dev/null` silences it, at the cost of the check that would catch a
> man-in-the-middle. Reasonable for a box only you can reach; your call.

---

## 10. Kite app configuration and the daily token

Kite access tokens expire every morning, so this is a daily manual step regardless of how
the infrastructure is set up.

**Redirect URL.** The instance's address changes on every start and port 9899 is not open to
the internet, so there is nothing stable for Kite to redirect to. Set the redirect URL in
your Kite app to something harmless and static:

```
http://127.0.0.1/
```

The login flow then works like this:

1. Open `https://kite.zerodha.com/connect/login?v=3&api_key=YOUR_API_KEY` in a browser.
2. Log in. The browser lands on a dead `127.0.0.1` page — that is expected.
3. Copy `request_token=...` out of the address bar.
4. With the tunnel from section 9 up, paste it into the UI at <http://localhost:9899>, which
   posts to `/api/strategy/set-token`.

The application exchanges it for an access token, connects the websocket, and the momentum
poller takes over from there.

> There is also `POST /api/strategy/set-access-token` if you already hold a valid access
> token and want to skip the exchange.

---

## 11. Start and stop around market hours

The instance only needs to be up for the session, and the token has to be entered by hand
each morning anyway. EventBridge Scheduler can call EC2 directly — no Lambda.

```bash
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)

cat > sched-trust.json <<'JSON'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow",
 "Principal":{"Service":"scheduler.amazonaws.com"},"Action":"sts:AssumeRole"}]}
JSON

aws iam create-role --role-name ${NAME}-scheduler \
  --assume-role-policy-document file://sched-trust.json

cat > sched-perms.json <<'JSON'
{"Version":"2012-10-17","Statement":[
 {"Effect":"Allow","Action":["ec2:StartInstances","ec2:StopInstances"],"Resource":"*"},
 {"Effect":"Allow","Action":["cloudwatch:EnableAlarmActions","cloudwatch:DisableAlarmActions"],
  "Resource":"*"}]}
JSON

aws iam put-role-policy --role-name ${NAME}-scheduler \
  --policy-name ec2-power --policy-document file://sched-perms.json

ROLE=arn:aws:iam::${ACCOUNT}:role/${NAME}-scheduler

aws scheduler create-schedule --name ${NAME}-start \
  --schedule-expression "cron(0 9 ? * MON-FRI *)" \
  --schedule-expression-timezone "Asia/Kolkata" \
  --flexible-time-window '{"Mode":"OFF"}' \
  --target "{\"Arn\":\"arn:aws:scheduler:::aws-sdk:ec2:startInstances\",
             \"RoleArn\":\"${ROLE}\",
             \"Input\":\"{\\\"InstanceIds\\\":[\\\"${IID}\\\"]}\"}"

aws scheduler create-schedule --name ${NAME}-stop \
  --schedule-expression "cron(45 15 ? * MON-FRI *)" \
  --schedule-expression-timezone "Asia/Kolkata" \
  --flexible-time-window '{"Mode":"OFF"}' \
  --target "{\"Arn\":\"arn:aws:scheduler:::aws-sdk:ec2:stopInstances\",
             \"RoleArn\":\"${ROLE}\",
             \"Input\":\"{\\\"InstanceIds\\\":[\\\"${IID}\\\"]}\"}"
```

Weekdays only, so it does not run on Saturday and Sunday. It will still start on NSE
holidays, which costs about ₹10 a day; not worth automating around unless it annoys you.

**15:45 is chosen to sit after everything.** Square-off runs at 15:12, Zerodha's own MIS
square-off around 15:20, and the market closes at 15:30. Stopping earlier risks killing the
process with positions still open.

> If you enable CloudWatch later, the stop schedule must also disable the two alarms that
> treat missing data as breaching. See [section 13](#13-enabling-cloudwatch-later).

---

## 12. Daily runbook

**Morning, from about 09:05**

```bash
export IID=i-xxxxxxxxxxxx

aws ec2 describe-instances --instance-ids $IID \
  --query 'Reservations[0].Instances[0].State.Name' --output text     # expect "running"

IP=$(aws ec2 describe-instances --instance-ids $IID \
     --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)

ssh -i ~/.ssh/kite-momentum.pem -L 9899:localhost:9899 ec2-user@$IP
```

Then, in a browser and a second terminal:

1. Log in to Kite, paste the request token at <http://localhost:9899>.
2. Confirm the websocket connected and the scanner is armed:

```bash
curl -s localhost:9899/api/momentum/stats | jq '{started, armed, signalsLiveAt, universeSize}'
```

3. At 09:45 the universe screen runs; at 09:50 signals go live. Check what it selected:

```bash
curl -s localhost:9899/api/momentum/universe | jq '{count, symbols: .symbols[:10]}'
```

**During the session**

```bash
curl -s localhost:9899/api/momentum/health | jq '{tickLoss, processingLag: .processingLag.verdict, queue: .queue.verdict}'
curl -s localhost:9899/api/momentum/trades | jq '.open'
```

**The one thing to grep for, every day**

```bash
sudo grep "POSITION IS UNPROTECTED" /var/log/kite/momentum-events.log
```

**After the close**

```bash
aws s3 cp /var/log/kite/momentum-trades.csv s3://your-bucket/kite/trades/$(date +%F).csv
```

The instance stops itself at 15:45. EBS persists, so the logs are still there tomorrow — but
copying the CSV off is worth it, both for analysis and because it survives the instance
being replaced.

---

## 13. Enabling CloudWatch later

CloudWatch is **off by default and costs nothing** until switched on. Read
[aws-monitoring.md §0](aws-monitoring.md#0-do-you-actually-need-this) first — in paper mode
it is not worth the ~₹240/month, and there is a ~₹105 cut-down covering only the failures
that represent real money.

There are two routes, chosen with `momentum.metrics-mode`. **`EMF`** writes a file the
CloudWatch agent ships — no AWS call from the app, and the steps below are that route.
**`CLOUDWATCH`** has the app call `PutMetricData` itself: no agent, no file, and latency
arrives as a full distribution so percentiles are chosen at query time instead of at publish
time. If you take that route the whole table collapses to two steps — set
`momentum.metrics-mode=CLOUDWATCH` and `momentum.aws-region`, restart — then pick up at step
8 for the topic and alarms. No IAM change is needed: `CloudWatchAgentServerPolicy`, attached
in §4, already grants `cloudwatch:PutMetricData`. See
[aws-monitoring.md §10](aws-monitoring.md#10-the-putmetricdata-path).

For the `EMF` route the order matters:

| # | Step | Verify with |
|---|---|---|
| 1 | `momentum.metrics-mode=EMF`, set namespace and environment | — |
| 2 | Confirm `LOG_DIR` is `/var/log/kite` (already set in the unit) | — |
| 3 | Restart, confirm the EMF line is valid JSON | `tail -1 /var/log/kite/momentum-metrics.json \| jq .` |
| 4 | Instance role already has `CloudWatchAgentServerPolicy` from §4 | — |
| 5 | Install and configure the agent ([§3 of the monitoring doc](aws-monitoring.md#3-cloudwatch-agent)) | `systemctl status amazon-cloudwatch-agent` |
| 6 | Confirm logs arriving | `aws logs tail /kite/momentum/metrics --since 5m` |
| 7 | **Confirm metrics were extracted** | `aws cloudwatch list-metrics --namespace MomentumScanner` |
| 8 | Create the SNS topic, subscribe, confirm from your inbox | `aws sns publish --topic-arn $TOPIC --message test` |
| 9 | Create the alarms ([§5](aws-monitoring.md#5-alarms)) | `aws cloudwatch describe-alarms --alarm-name-prefix momentum` |
| 10 | Add the alarm toggle to the stop/start schedules | — |

**Step 7 is the one that fails silently.** CloudWatch stores a malformed EMF line as an
ordinary log event and creates no metric, with no error anywhere. If `list-metrics` is empty,
go back to step 3.

**Do not create the alarms before step 7 passes.** `put-metric-alarm` accepts a metric
CloudWatch has never seen — the alarm just sits in `INSUFFICIENT_DATA` — but
`momentum-aggregator-down` and `momentum-feed-silent` use `treat-missing-data breaching` and
will page you the moment they are created.

**Step 10**, because those same two alarms fire every evening when the instance stops:

```bash
ALARMS="momentum-aggregator-down momentum-feed-silent"

# fold into the stop schedule, before stopInstances
aws cloudwatch disable-alarm-actions --alarm-names $ALARMS
# and into the start schedule, after startInstances
aws cloudwatch enable-alarm-actions --alarm-names $ALARMS
```

The scheduler role created in §11 already has the CloudWatch permissions for this.

**Optionally, immediate alerts.** An alarm takes about a minute to evaluate. For a filled
position whose stop could not be placed that is a minute of unprotected ₹1,00,000 exposure,
so the app can publish to SNS directly from that code path:

```properties
momentum.alert-topic-arn=arn:aws:sns:ap-south-1:<ACCOUNT>:kite-momentum-alerts
```

Add `sns:Publish` on that topic to the instance role. It is the same topic as step 8, so the
existing subscription receives both. Blank — the default — logs the alert at ERROR and sends
nothing. Details in [aws-monitoring.md §11](aws-monitoring.md#11-immediate-alerts-from-the-app).

---

## 14. Deploying a new version

```bash
# laptop
./mvnw clean test && ./mvnw -DskipTests package
IP=$(aws ec2 describe-instances --instance-ids $IID \
     --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
scp -i ~/.ssh/kite-momentum.pem \
  target/kite-connect-test-0.0.1-SNAPSHOT.jar ec2-user@$IP:/tmp/app.jar

# instance
sudo systemctl stop kite
sudo mv /tmp/app.jar /opt/kite/app.jar && sudo chown kite:kite /opt/kite/app.jar
sudo systemctl start kite
sudo journalctl -u kite -f
```

**Deploy outside market hours.** A restart drops the websocket, loses in-memory trade state,
and forces the token to be entered again. If you must deploy intraday, square off first.

---

## 15. Troubleshooting

**SSH times out** — almost always your home IP changed. Compare the two:

```bash
curl -s https://checkip.amazonaws.com
aws ec2 describe-security-groups --group-ids $SG \
  --query 'SecurityGroups[0].IpPermissions[0].IpRanges[*].CidrIp' --output text
```

If they differ, re-authorize as in [section 5](#5-security-group). If they match, check the
instance is actually running — the schedule stops it at 15:45 — and that you are using the
current public IP, which changes on every start.

**SSH says "Permission denied (publickey)"** — wrong user or wrong key. Amazon Linux uses
`ec2-user`, not `root` or `ubuntu`, and the key must be the one named at launch. `chmod 400`
on the `.pem`, or SSH refuses to use it.

**App will not start**

```bash
sudo journalctl -u kite -n 100 --no-pager
sudo cat /etc/kite/kite.env     # as root: are the credentials present and unquoted?
```

**Websocket connects but no ticks** — the universe has not been built yet. Before 09:45 that
is expected. After it:

```bash
curl -s localhost:9899/api/momentum/stats | jq '{started, universeSize, ticker}'
sudo grep "Universe screen" /var/log/kite/app.log
```

**`ticksDroppedQueueFull` above zero** — the aggregator cannot keep up. Check
`processingLag` in `/health` first, then CPU credits; a depleted t4g balance throttles the
CPU and looks exactly like this.

```bash
aws cloudwatch get-metric-statistics --namespace AWS/EC2 \
  --metric-name CPUCreditBalance --dimensions Name=InstanceId,Value=$IID \
  --start-time "$(date -u -d '2 hours ago' +%Y-%m-%dT%H:%M:%S)" \
  --end-time "$(date -u +%Y-%m-%dT%H:%M:%S)" --period 300 --statistics Minimum
```

**Disk full** — logback stops writing, which takes the trade record with it.

```bash
df -h /
sudo du -sh /var/log/kite/*
```

Reduce `maxHistory` in `logback-spring.xml` or sync to S3 and delete locally.

---

## 16. Cost

Market hours only, 09:00–15:45 on ~21 trading days = 142 hours/month. Approximate list
prices at ₹88/USD.

| Item | ₹/month |
|---|---|
| EC2 t4g.small, 142 hrs | 210 |
| EBS 20 GB gp3 (**billed while stopped**) | 160 |
| Public IPv4, 142 hrs (**only while running**) | 62 |
| EventBridge Scheduler | 0 — free tier |
| S3 for trade CSVs | ~5 |
| CloudWatch | 0 — disabled |
| **Infrastructure** | **≈ ₹437** |
| Kite Connect | 0–500 |
| **Total** | **≈ ₹437–937** |

The public IPv4 line is the price of reaching the box over SSH: AWS charges ~$0.005/hour per
attached address. It accrues only while the instance runs, so the stop schedule keeps it to
₹62 rather than the ₹320 a permanently-attached address would cost.

**EBS is the largest line.** It is charged while the instance is stopped, so it accrues 24/7
whatever the schedule. Dropping to 12 GB saves ~₹65 if you ship logs off and cut local
retention.

Enabling CloudWatch adds ~₹245, or ~₹105 for the cut-down alarm set.

Not worth doing: Savings Plans at 20% utilisation, or Spot (a mid-session interruption with
open positions is not worth ₹100).

**An Elastic IP is the tempting mistake.** It would give you one fixed address instead of
looking the IP up each morning — but an EIP is billed **while the instance is stopped too**,
turning ₹62 into ₹320/month, more than the compute itself. The lookup is one command; take
the command.
