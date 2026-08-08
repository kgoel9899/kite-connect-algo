# AWS Setup, From Zero

Everything needed to run this application on AWS: the instance, the IAM it needs, how to
reach the UI safely, how to keep your Kite credentials out of the repository, and how to
start and stop it around market hours.

Written for **ap-south-1 (Mumbai)** — closest to NSE, which matters for feed latency.

> **The web UI has a button that places real orders with your money.** The setup below
> deliberately gives the instance **no public IP and no inbound rules at all**, and reaches
> the UI through an SSM tunnel instead. Do not shortcut this by opening port 9899 to the
> internet.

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
        │  aws ssm start-session  (encrypted, IAM-authenticated, no open ports)
        ▼
┌───────────────────────────────────────────────┐
│  EC2 t4g.small, ap-south-1                    │
│  no public IP, no inbound security group rules│
│                                               │
│   systemd ── java -jar kite-connect-test.jar  │
│                    │                          │
│                    ├─ :9899  web UI (local)   │
│                    ├─ /var/log/kite/*.log|csv │
│                    └─ outbound 443 ──────────────► Kite API + websocket
│                                               │
│   SSM Agent (preinstalled) ──────────────────────► AWS Systems Manager
└───────────────────────────────────────────────┘
        ▲
        │  EventBridge Scheduler: start 09:00 IST, stop 15:45 IST
```

Outbound only. Nothing listens on the public internet.

---

## 2. Before you start

You need an AWS account, the AWS CLI configured locally, and the
[Session Manager plugin](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html)
for the tunnel in section 9.

```bash
aws configure                      # region: ap-south-1
aws sts get-caller-identity        # confirms credentials work
session-manager-plugin --version   # confirms the plugin is installed
```

Set these once per shell for the commands below:

```bash
export AWS_REGION=ap-south-1
export NAME=kite-momentum
```

Running only during market hours, this comes to roughly **₹430/month**. See
[section 16](#16-cost).

---

## 3. Get the secrets out of the repository

`src/main/resources/application.properties` currently contains a live API key and secret,
and it is committed. Fix that before the code goes anywhere else.

**Rotate the secret first** at <https://developers.kite.trade/apps> — assume the committed
one is compromised, because it is in git history.

Store the new values in SSM Parameter Store:

```bash
aws ssm put-parameter --name /kite/api-key    --type SecureString --value 'your_api_key'
aws ssm put-parameter --name /kite/api-secret --type SecureString --value 'your_api_secret'
```

Then remove them from the properties file. Spring Boot's relaxed binding maps
`kite.api.key` to the environment variable `KITE_API_KEY`, so no code change is needed:

```properties
# application.properties -- leave these blank; supplied by the environment at runtime
kite.api.key=
kite.api.secret=
```

Section 8 fetches them at start-up. `SecureString` parameters are free up to 10,000
standard parameters.

---

## 4. IAM role

Two managed policies, plus read access to the two parameters.

```bash
cat > trust.json <<'JSON'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow",
 "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
JSON

aws iam create-role --role-name ${NAME}-ec2 \
  --assume-role-policy-document file://trust.json

# SSM Session Manager: this is what replaces SSH and inbound ports
aws iam attach-role-policy --role-name ${NAME}-ec2 \
  --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore

# Needed only if you enable CloudWatch later (section 13). Harmless now.
aws iam attach-role-policy --role-name ${NAME}-ec2 \
  --policy-arn arn:aws:iam::aws:policy/CloudWatchAgentServerPolicy

ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
cat > params.json <<JSON
{"Version":"2012-10-17","Statement":[
 {"Effect":"Allow","Action":["ssm:GetParameter","ssm:GetParameters"],
  "Resource":"arn:aws:ssm:${AWS_REGION}:${ACCOUNT}:parameter/kite/*"},
 {"Effect":"Allow","Action":"kms:Decrypt","Resource":"*",
  "Condition":{"StringEquals":{"kms:ViaService":"ssm.${AWS_REGION}.amazonaws.com"}}}]}
JSON

aws iam put-role-policy --role-name ${NAME}-ec2 \
  --policy-name read-kite-params --policy-document file://params.json

aws iam create-instance-profile --instance-profile-name ${NAME}-ec2
aws iam add-role-to-instance-profile \
  --instance-profile-name ${NAME}-ec2 --role-name ${NAME}-ec2
```

---

## 5. Security group

**No inbound rules.** Outbound is open so the app can reach Kite, and SSM works entirely
over the agent's outbound connection.

```bash
VPC=$(aws ec2 describe-vpcs --filters Name=isDefault,Values=true \
      --query 'Vpcs[0].VpcId' --output text)

SG=$(aws ec2 create-security-group --group-name ${NAME}-sg \
     --description "Kite momentum: outbound only" --vpc-id $VPC \
     --query GroupId --output text)
echo "SG=$SG"
```

A new security group has no inbound rules by default, and default egress is allow-all.
Nothing further to do — that is the whole configuration.

---

## 6. Launch the instance

**t4g.small** — 2 vCPU Graviton, 2 GB. The application's real footprint is ~550 MB, most of
it the NFO instrument dump rather than the scanner. ARM is ~25% cheaper than the x86
equivalent and the JVM has first-class aarch64 builds.

```bash
AMI=$(aws ssm get-parameter \
  --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64 \
  --query 'Parameter.Value' --output text)

SUBNET=$(aws ec2 describe-subnets --filters Name=vpc-id,Values=$VPC \
         --query 'Subnets[0].SubnetId' --output text)

aws ec2 run-instances \
  --image-id $AMI --instance-type t4g.small \
  --iam-instance-profile Name=${NAME}-ec2 \
  --security-group-ids $SG --subnet-id $SUBNET \
  --no-associate-public-ip-address \
  --credit-specification CpuCredits=unlimited \
  --block-device-mappings '[{"DeviceName":"/dev/xvda","Ebs":{"VolumeSize":20,"VolumeType":"gp3","DeleteOnTermination":true}}]' \
  --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=${NAME}}]" \
  --query 'Instances[0].InstanceId' --output text
```

Three flags worth understanding:

- **`--no-associate-public-ip-address`** — no public IPv4 means no ₹62/month charge and
  nothing reachable from the internet. SSM still works.
- **`CpuCredits=unlimited`** — T-series baseline is 20% of 2 vCPUs sustained. This workload
  sits below that, but if a busy open pushes past it you want a few cents of surplus charge
  rather than CPU throttling, which would show up directly as `ProcessingLagP99` climbing.
- **20 GB gp3** — the jar is 40 MB and the OS ~3 GB; the rest is log headroom. EBS is billed
  even while the instance is stopped, so do not over-provision.

> **A private subnet with no NAT gateway will not work** — the app needs outbound 443 to
> Kite, and SSM needs it too. The default VPC's subnets have an internet gateway route, which
> is enough for outbound-only. If you use a custom VPC without one, you need either a NAT
> gateway (~₹3,000/month, more than everything else combined) or VPC endpoints for SSM.

Save the instance ID:

```bash
export IID=i-xxxxxxxxxxxx
aws ec2 wait instance-status-ok --instance-ids $IID
```

---

## 7. Base software

Connect — no SSH key, no open port:

```bash
aws ssm start-session --target $IID
```

If this fails, the SSM agent has not registered yet; give it a minute after
`instance-status-ok` and check the IAM role attached correctly.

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

Build locally and copy it up. Without a public IP, the simplest route is S3:

```bash
# on your laptop
./mvnw -DskipTests package
aws s3 cp target/kite-connect-test-0.0.1-SNAPSHOT.jar s3://your-bucket/kite/app.jar
```

Add S3 read to the instance role, then on the instance:

```bash
sudo -u kite aws s3 cp s3://your-bucket/kite/app.jar /opt/kite/app.jar
```

### Credential fetch

Pulls the secrets from Parameter Store at every start, so they are never written to disk:

```bash
sudo tee /opt/kite/env.sh >/dev/null <<'SH'
#!/bin/bash
set -euo pipefail
REGION=ap-south-1
{
  echo "KITE_API_KEY=$(aws ssm get-parameter --region $REGION \
        --name /kite/api-key --with-decryption --query Parameter.Value --output text)"
  echo "KITE_API_SECRET=$(aws ssm get-parameter --region $REGION \
        --name /kite/api-secret --with-decryption --query Parameter.Value --output text)"
} > /run/kite.env
chmod 600 /run/kite.env
chown kite:kite /run/kite.env
SH
sudo chmod 700 /opt/kite/env.sh
```

`/run` is tmpfs, so the file never touches the disk and disappears on reboot.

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
ExecStartPre=/opt/kite/env.sh
EnvironmentFile=/run/kite.env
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

`ExecStartPre` runs as root to read the parameters, then the JVM runs as `kite`.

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

No public IP and no inbound rules, so the UI is reached through an SSM tunnel. From your
laptop:

```bash
aws ssm start-session --target $IID \
  --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["9899"],"localPortNumber":["9899"]}'
```

Leave that running and open **<http://localhost:9899>**.

This is encrypted, authenticated by IAM, logged in CloudTrail, and exposes nothing publicly.
For an application with a "place real orders" button, that is the right trade-off against
the convenience of a public address.

---

## 10. Kite app configuration and the daily token

Kite access tokens expire every morning, so this is a daily manual step regardless of how
the infrastructure is set up.

**Redirect URL.** With no public address there is nothing for Kite to redirect to, so set
the redirect URL in your Kite app to something harmless and static:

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

aws ssm start-session --target $IID \
  --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["9899"],"localPortNumber":["9899"]}'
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
aws s3 cp target/kite-connect-test-0.0.1-SNAPSHOT.jar s3://your-bucket/kite/app.jar

# instance
sudo systemctl stop kite
sudo -u kite aws s3 cp s3://your-bucket/kite/app.jar /opt/kite/app.jar
sudo systemctl start kite
sudo journalctl -u kite -f
```

**Deploy outside market hours.** A restart drops the websocket, loses in-memory trade state,
and forces the token to be entered again. If you must deploy intraday, square off first.

---

## 15. Troubleshooting

**`start-session` fails** — the SSM agent has not registered. Check the instance is running,
the instance profile is attached, and the subnet routes outbound to the internet:

```bash
aws ssm describe-instance-information \
  --filters "Key=InstanceIds,Values=$IID" --query 'InstanceInformationList[0].PingStatus'
```

**App will not start**

```bash
sudo journalctl -u kite -n 100 --no-pager
sudo cat /run/kite.env          # as root: are the credentials present?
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
| Public IPv4 | 0 — none attached |
| SSM Session Manager | 0 |
| Parameter Store (standard) | 0 |
| EventBridge Scheduler | 0 — free tier |
| S3 for trade CSVs | ~5 |
| CloudWatch | 0 — disabled |
| **Infrastructure** | **≈ ₹375** |
| Kite Connect | 0–500 |
| **Total** | **≈ ₹375–875** |

**EBS is the largest line.** It is charged while the instance is stopped, so it accrues 24/7
whatever the schedule. Dropping to 12 GB saves ~₹65 if you ship logs off and cut local
retention.

Enabling CloudWatch adds ~₹245, or ~₹105 for the cut-down alarm set.

Not worth doing: Savings Plans at 20% utilisation, an Elastic IP (₹320/month, billed even
when stopped — more than the compute), or Spot (a mid-session interruption with open
positions is not worth ₹100).
