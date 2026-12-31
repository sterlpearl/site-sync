# site-sync

[![CI](https://github.com/sterlpearl/site-sync/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/sterlpearl/site-sync/actions/workflows/ci.yml) [![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

Multi-site inventory sync in Kotlin and Micronaut, on SQS and Postgres.

A business runs many physical sites. Each site scans inventory in and out on its local network, and its internet connection drops. Sites have to keep working offline, and leadership wants one accurate view of inventory across every site. site-sync gives each site an edge agent that records every scan locally and syncs to the cloud whenever it can, and a cloud pipeline that reaches the same counts however late, out of order, or duplicated those events arrive.

Everything runs locally with Docker Compose. The full design is in [SPEC.md](SPEC.md).

It also has receiving intake (M8): an LLM reads supplier packing slips, and code checks what it read and turns it into receipts that the sites apply as ordinary scans. It's built twice, in TypeScript and in Kotlin, behind one contract and graded by one eval. See [Intake](#intake).

## What it shows

![The outage drill on the dashboard: Site A goes offline and its alert fires, then it reconnects with a backlog, the alert resolves, and it catches up](docs/img/outage-drill.gif)

*The [outage drill](#run-the-outage-drill) on the [dashboard](#dashboard), about 4 minutes sped up: Site A is cut off and goes OFFLINE, and `SITE_OFFLINE` fires. When the link comes back, it shows a BACKLOG of events the cloud hasn't received, the alert resolves, and it catches up to OK. The drill then checks every SKU matches.*


| Claim | Proof |
|---|---|
| A site cut off from the cloud keeps scanning, then catches up with nothing lost | [Outage drill](#run-the-outage-drill): locally and on AWS (545 events piled up in a 2-minute cut, caught up in 17s, every SKU matched) |
| It holds at scale | [Scale test on AWS](docs/scale-test.md): 200 sites, about 180,000 scans, a 10-minute regional outage and a mass reconnect. Every acknowledged scan stored, nothing dead-lettered |
| Crashes and power cuts don't lose or double-count scans | `drill-crash.sh` (20 SIGKILLs mid-scan) and `drill-powercut.sh` (unsynced writes dropped by LazyFS); [ADR 0005](docs/adr/0005-transactional-outbox-at-the-edge.md) |
| The cloud can move between ECS and Kubernetes without downtime | [EKS cutover](docs/adr/0015-eks-alongside-ecs-weighted-cutover.md): weighted load balancer, drills passing at 90/10, 0/100 and through a mid-drill rollback |
| An LLM in the loop doesn't put wrong stock on the books | [Intake eval](#drill-and-evals): every line the AI accepted on its own was correct (322 of 322 in TypeScript, 325 of 325 in Kotlin), on 125 test documents, 45 of them hand-written by a person. It sent about half to a person |
| Problems reach people, once | [Alerts](#alerts) fire and resolve once, and post to Microsoft Teams through an outbox, so a crash delays a card but doesn't lose it ([ADR 0025](docs/adr/0025-notifications-written-with-the-alert.md)) |
| Sites prove who they are without long-lived secrets | 24-hour client certificates over mutual TLS, renewed by the edge ([ADR 0013](docs/adr/0013-short-lived-site-certificates.md)) |

Each decision and what it costs is written down in the [ADRs](#decisions).

## How it works

```mermaid
flowchart TB
  subgraph site["Each site (Site A, Site B)"]
    scanner["Scanners"] -->|"POST /scans"| edge["edge-agent"]
    edge --> sqlite[("SQLite: on-hand + outbox")]
  end
  edge -->|"sync: batches, backoff + jitter, mTLS"| ingest["ingest-api"]
  ca["step-ca"] -.->|"24h site certificates"| edge
  ingest -->|"SendMessageBatch"| sqs[["SQS queue"]]
  sqs -->|"5 failed receives"| dlq[["DLQ"]]
  sqs -->|"long poll"| proc["event-processor"]
  proc -->|"idempotent write + recompute"| pg[("Postgres")]
  proc --> dash["Dashboard"]
  proc -->|"alert cards, via outbox"| teams["Microsoft Teams"]
  slips["Supplier packing slips"] --> intake["intake (LLM + checks)"]
  intake -->|"receipts, through ingest-api"| edge
```

Each site records every scan locally first, so it works offline; the outbox syncs to the cloud whenever the link is up. In the local stack, Toxiproxy sits between each edge-agent and ingest-api so a drill can cut one site's link.

| Requirement | How |
|---|---|
| A site keeps scanning and showing its own counts offline | Each scan updates local on-hand and writes the event to an outbox in one SQLite transaction ([ADR 0005](docs/adr/0005-transactional-outbox-at-the-edge.md)) |
| None lost, none double-counted | The outbox is resent until ingest-api answers `202`; the cloud dedupes on `eventId` ([ADR 0001](docs/adr/0001-standard-sqs-queue-not-fifo.md)) |
| Arrival order doesn't matter | Each site numbers its events with a gapless `siteSeq` ([ADR 0002](docs/adr/0002-per-site-sequence-numbers-not-timestamps.md)); the cloud recomputes each level from the latest count ([ADR 0003](docs/adr/0003-site-is-source-of-truth-counted-resets.md), [ADR 0004](docs/adr/0004-recompute-instead-of-incremental-update.md)) |
| A failed message never blocks the queue | It goes to a dead-letter queue after 5 receives and can be replayed |
| Many sites reconnecting don't overwhelm ingest | Exponential backoff with full jitter, plus a random startup delay ([ADR 0006](docs/adr/0006-backoff-with-full-jitter-and-startup-delay.md)) |

## Run it

You need Docker (with Compose), bash, and curl.

```sh
cp .env.example .env
# Fill in the device keys, DATABASE_PASSWORD and STEPCA_PASSWORD; any random strings work locally:
#   openssl rand -hex 24
docker compose up -d --build
```

The first build compiles everything inside Docker and takes a couple of minutes. Compose refuses to start if a value in `.env` is missing.

The stack runs Postgres 16, LocalStack (SQS only, with `inventory-events` and its DLQ), Toxiproxy, ingest-api, event-processor, and one edge-agent per site. It also runs step-ca, the site CA from [ADR 0013](docs/adr/0013-short-lived-site-certificates.md). Before each edge starts, a one-shot `enrol-site-*` service gives it a 24-hour certificate, which the edge then renews itself; `/sync/status` shows when it expires. The edges reach ingest-api over HTTPS with that certificate, and ingest-api has its own from step-ca (`enrol-ingest-api`). To retire a site, see SPEC 6.1. To enrol a site outside compose, see `scripts/enrol-site.sh`. These ports are published, on `127.0.0.1` only, so other machines on your network can't reach them:

| | URL |
|---|---|
| Site A edge-agent | http://localhost:8081 |
| Site B edge-agent | http://localhost:8082 |
| Toxiproxy control API | http://localhost:8474 |
| Intake operator API (either implementation; see [Intake](#intake)) | http://localhost:3000 |

Try a scan at Site A and watch it reach the cloud:

Every request to an edge-agent needs a scanner's key from `.env` ([ADR 0010](docs/adr/0010-device-keys-at-the-edge.md)):

```sh
KEY=$(sed -n 's/^SITE_A_DEVICE_KEYS=[^=]*=\([^,]*\).*/\1/p' .env)   # Site A's first scanner key
curl -X POST localhost:8081/scans -H "Authorization: Bearer $KEY" -H 'content-type: application/json' \
  -d '{"sku":"SKU-1","type":"RECEIVED","quantity":5}'
curl -H "Authorization: Bearer $KEY" localhost:8081/inventory/SKU-1
curl -H "Authorization: Bearer $KEY" localhost:8081/sync/status

docker compose exec postgres psql -U sitesync -d sitesync \
  -c 'SELECT * FROM inventory_level' -c 'SELECT * FROM v_site_freshness'
```

Stop it with `docker compose down`, or `docker compose down -v` to wipe all data too.

If your `.env` predates device keys, add `SITE_A_DEVICE_KEYS` and `SITE_B_DEVICE_KEYS` (see `.env.example`); compose won't start without them.

If you ran the stack before the edge store moved from H2 to SQLite, wipe it once with `docker compose down -v`. A new edge store starts `siteSeq` at 1, and the cloud rejects numbers it has already seen for that site.

## Run the outage drill

With the stack running:

```sh
scripts/drill-outage.sh
```

The drill scans continuously at both sites, cuts Site A's link to ingest-api through Toxiproxy for 2 minutes while scanning continues, then restores it. It waits for Site A's outbox to empty and the processor to drain the queue, then compares Site A's local on-hand with the cloud's `inventory_level` for every SKU. It prints `PASS` (exit 0) or `FAIL` (exit 1) and lists any SKU that disagrees.

```
[drill 16:10:23] Cutting Site A off from ingest-api for 120s; scanning continues
[drill 16:10:53]   Site A unsent: 118
...
[drill 16:12:23]   Site A unsent: 471
[drill 16:12:23] Restoring Site A's link; stopping the scans
[drill 16:12:26]   caught up in 3s
[drill 16:12:26]   cloud: complete_through_seq=507 highest=507 gap=0
[drill 16:12:26] All 20 SKUs match (471 events piled up during the outage)
PASS
```

`OUTAGE_SECONDS` shortens the cut for a quick run (for example `OUTAGE_SECONDS=10 scripts/drill-outage.sh`). `CATCHUP_TIMEOUT` (default 180s) bounds the wait after the link is restored.

The other scripts:

- `scripts/load.sh [seconds]` sends random scans to both sites (default 60s; `0` runs until interrupted).
- `scripts/drill-alerts.sh` makes each alert fire and then resolve:
  - `SITE_OFFLINE`, by cutting Site A off;
  - `SITE_GAP`, by sending a drill site's events with a missing sequence number;
  - `DLQ_NOT_EMPTY`, with a poison message.

  Each fire and resolve must also arrive as a card at compose's `webhook-sink`. It needs an empty DLQ to start, and it takes about 5 minutes with compose's short thresholds. See [Alerts](#alerts).
- `scripts/drill-crash.sh` force-kills Site A's edge-agent (SIGKILL, like pulling the plug) 20 times while it's scanning, then checks that every scan it acknowledged reached the cloud and no `siteSeq` was handed out twice. `CRASHES` and `SCANNERS` (default 4) change the run. See [ADR 0005](docs/adr/0005-transactional-outbox-at-the-edge.md) for why the edge store is SQLite.
- `scripts/fleet-rehearsal.sh` rehearses the scale test ([plan and results](docs/scale-test.md)). 50 simulated sites, each a real edge-agent with its own SQLite file in one JVM, scan for 5 minutes. All of them are cut off for 2 minutes, then reconnect at once, and the script checks that every scan reached the cloud and how long catch-up took. `FLEET_SITES`, `SCAN_RATE`, `DURATION`, `STEADY`, and `OUTAGE` change the run, and reports go to `build/fleet-rehearsal/`.
- `scripts/drill-powercut.sh` simulates a power cut at the edge, which loses whatever the operating system hadn't written to disk yet. It doesn't need the stack. It builds an edge-agent image whose data directory is on [LazyFS](https://github.com/dsrhaslab/lazyfs), cuts the power 10 times while scanning, and checks that every acknowledged scan survived. A control run with `synchronous=OFF` goes first and must lose scans, which shows the drill can tell. It needs Docker with FUSE (`--device /dev/fuse --cap-add SYS_ADMIN`; Docker Desktop has it) and takes about 2 minutes. `ROUNDS`, `CONTROL_ROUNDS`, and `SCANNERS` change the run.
- `scripts/replay-dlq.sh` moves every dead-lettered message back to `inventory-events`, after you've fixed whatever made them fail.

## Dashboard

With the stack up, open <http://localhost:8080/dashboard>. It refreshes every 5 seconds and shows:
- each site's status (`OK`, `IDLE`, `BACKLOG`, `GAP` or `OFFLINE`) and when it was last heard from;
- the alerts firing now;
- on-hand by SKU across all sites.

The same data is JSON at `GET /api/dashboard` ([ADR 0011](docs/adr/0011-static-dashboard-served-by-the-processor.md)). The dashboard is read-only, has no login, and compose publishes it on `127.0.0.1` only.

## Traces

Open <http://localhost:16686> (Jaeger). One scan is one trace across all three services ([ADR 0012](docs/adr/0012-one-trace-per-scan.md)):

```
edge-agent       POST /scans                  the scan; its context waits in the outbox with the event
ingest-api       inventory-events publish     one per event; links to the batch request that carried it
event-processor  inventory-events process     continues from the SQS message's traceparent attribute
event-processor  postgres apply               the transaction
```

Each scan's response includes its `traceparent`; the middle part is the trace ID to search for. Compose sends every span to Jaeger. Outside compose nothing is exported unless `OTEL_TRACES_EXPORTER` is set, so an edge with no collector stays quiet.

## Alerts

event-processor checks for three problems every 30 seconds ([ADR 0008](docs/adr/0008-alerts-evaluated-in-the-processor.md)):

| Alert | Fires when |
|---|---|
| `SITE_OFFLINE` | A site's latest heartbeat is older than `alerts.offline-after` (5m) |
| `SITE_GAP` | A site has had missing sequence numbers for `alerts.gap-for` (5m) |
| `DLQ_NOT_EMPTY` | The dead-letter queue holds a message |

Each alert is logged once when it fires (`ALERT FIRING`, at WARN) and once when it clears (`ALERT RESOLVED`). Firing alerts show on the [dashboard](#dashboard), or query them:

```bash
docker compose exec postgres psql -U sitesync -d sitesync -c 'SELECT * FROM v_active_alerts'
```

Compose shortens the thresholds (offline after 45s, gap after 30s, checks every 5s, heartbeats every 10s), so the drill finishes quickly.

### Notifications in Microsoft Teams

Each alert that fires or resolves can also post a card to a Teams channel ([ADR 0025](docs/adr/0025-notifications-written-with-the-alert.md)). The check writes an `alert_notification` row in the same transaction as the alert, and a notifier sends it, retrying with backoff, so a crash or a Teams outage delays a card but doesn't lose it, and several processors don't post it twice.

1. In Teams, open "…" next to a channel, choose **Workflows**, pick **Send webhook alerts to a channel**, and save. Copy the webhook URL from the workflow's details.
2. Put it in `.env` as `ALERTS_WEBHOOK_URL=...` (it works like a password: anyone with it can post to the channel), then `docker compose up -d event-processor`.
3. `scripts/alert-test-card.sh` posts a test card and prints only Teams' HTTP status.

Without a URL, compose sends the cards to a local `webhook-sink` instead (`curl localhost:8091/received` shows them), which is what `scripts/drill-alerts.sh` checks.

**Not tested:** delivery to a live Teams channel. The drill proves that each card is sent and arrives at the local sink, not that Teams accepts and displays it. Teams Workflows webhooks need a work or school Microsoft 365 account, which this project doesn't have.

## Intake

Supplier documents (packing slips, invoices) become receipts that a site applies as `RECEIVED` scans. An LLM reads the document; code checks what it read, computes quantities and decides; the site records it (SPEC 6.8).

```
operator ──► intake :3000 (127.0.0.1 only)
               1. extract lines (LLM, structured output)
               2. find candidate SKUs (local embeddings + pgvector, top 5)
               3. pick a SKU or no match, with a confidence (LLM)
               4. compute the quantity (code, never the model)
               5. decide: READY (automatic) or REVIEW (a person)
               ▼
         Postgres ◄── review API (operator)
               ▲
               │ intake :3001 (internal), X-Site-Id from ingest-api
         ingest-api (site certificate)
               ▲
               │ pull READY receipts, ack
         edge-agent ──► applied as a RECEIVED scan
```

A line is READY automatically only when the model's confidence is at least `INTAKE_AUTO_ACCEPT_THRESHOLD` (0.90) and the quantity computed cleanly. Everything else waits for a person. If the model is down or slow, every line waits; nothing is accepted on a guess.

Why it works this way: intake only proposes receipts and the site records them as scans ([ADR 0016](docs/adr/0016-llm-proposes-site-records.md)); sites reach it only through ingest-api ([ADR 0017](docs/adr/0017-receipts-go-through-ingest-api.md)); the threshold is set by false accepts ([ADR 0018](docs/adr/0018-threshold-by-false-accepts.md)); code, not the model, does the arithmetic and the IDs ([ADR 0019](docs/adr/0019-arithmetic-and-ids-in-code.md)); and the eval's test documents weren't written by a model ([ADR 0020](docs/adr/0020-golden-set-the-model-didnt-write.md)).

### Two implementations, one contract

| | `intake-service/` | `intake-kotlin/` |
|---|---|---|
| Language | TypeScript on Node 24 (Fastify, zod) | Kotlin on Micronaut (coroutines) |
| Model calls | `@anthropic-ai/sdk` | Anthropic Java SDK |
| Embeddings | transformers.js | ONNX Runtime + DJL tokenizer ([ADR 0024](docs/adr/0024-onnx-runtime-not-an-embedding-framework.md)) |
| Schema | `intake` (node-pg-migrate) | `intake_kt` (Flyway) ([ADR 0023](docs/adr/0023-each-intake-owns-its-schema.md)) |
| Compose profile | `intake-ts` | `intake-kotlin` |

They share one contract: the HTTP APIs, the prompts and output schemas (as files, sent byte for byte), the catalog seed, the fake model's fixtures, the quantity parsing cases, reference embeddings, and the eval ([ADR 0022](docs/adr/0022-two-intake-implementations-one-contract.md)). The single copy lives in `intake-service/`; the Kotlin build copies it in.

A stack runs one. Pick it in `.env`:

```sh
COMPOSE_PROFILES=intake-ts       # or intake-kotlin
```

Both answer to the network name `intake-service`, so ingest-api and the edges don't change. To switch a running stack, let the current one's READY receipts be applied, then:

```sh
docker compose stop intake-ts            # the one you're leaving
COMPOSE_PROFILES=intake-kotlin docker compose up -d --build intake-kotlin
```

Each keeps its own schema, so the new one starts empty and the old one's data stays where it was.

### Try it

`ANTHROPIC_API_KEY` in `.env` gives the real model. Without it the stack still runs and every line goes to review. `INTAKE_LLM=fake` answers from fixture files instead, for drills.

```sh
curl -s -X POST localhost:3000/v1/sites/site-a/documents -H 'content-type: application/json' \
  -d '{"text":"PACKING SLIP 1001\n4 box Nitrile gloves, powder-free, medium\n6 roll Packing tape, clear"}'
curl -s 'localhost:3000/v1/review?siteId=site-a'      # lines waiting for a person
curl -s -X POST localhost:3000/v1/review/<documentId>/<lineNo> -H 'content-type: application/json' \
  -d '{"action":"ACCEPT"}'                            # or CORRECT with sku and quantity, or REJECT
```

Receipts reach a site only when ingest-api knows where intake is and the edges pull. Both are off by default; set `INTAKE_URL=http://intake-service:3001` and `EDGE_RECEIPTS_ENABLED=true` in `.env` to turn them on.

### Drill and evals

`scripts/drill-intake.sh` runs against whichever intake `COMPOSE_PROFILES` picks, with the fake model (no key, no cost). It submits a packing slip for Site A while Site A is cut off, checks the READY receipts wait, restores the link, and checks each receipt was applied exactly once and Site A's on-hand matches the cloud's.

**What this shows:** a wrong stock count costs more than a manual check, so the system accepts a line only when it's confident and sends the rest to a person. On 125 test documents, every line it accepted was correct (322 in TypeScript, 325 in Kotlin), and about half went to review. When I added 25 harder supplier-style documents, the share of matchable lines it handled without a person fell from about 94% to 70%, but it still accepted no wrong lines. It got more cautious, not less accurate.

The eval runs a golden set of 125 documents (80 generated, 45 hand-written; 626 lines to receive) through an implementation's API with the real model, and reports false accepts, coverage, review rate, field accuracy, cost and latency, with a threshold sweep. Each run costs about $2.

```sh
cd intake-service && npm run eval            # TypeScript; starts its own database
scripts/eval-kotlin.sh                       # Kotlin; the same runner with --url --label kotlin
INTAKE_LLM=fake scripts/eval-kotlin.sh --limit 3   # free check of the plumbing
```

CI fails a PR if more than 1% of lines are accepted wrongly, or coverage drops more than 3 points below the committed baseline. The latest reports: [TypeScript](intake-service/evals/report-typescript.md), [Kotlin](intake-service/evals/report-kotlin.md). In the latest runs (2026-12-31, threshold 0.90), coverage, the share of lines with a catalog match that were accepted without review, was 69.7% (TypeScript) and 70.3% (Kotlin), and 48–49% of lines went to review.

## APIs

**edge-agent** (one per site). Every route needs `Authorization: Bearer <device key>`, else `401`. Each scanner has its own key (`EDGE_DEVICE_KEYS`), and its ID is recorded on every event it scans.

| | |
|---|---|
| `POST /scans` | `{ sku, type, quantity }` with `type` one of `RECEIVED`, `SOLD`, `COUNTED`. Returns the event with its `siteSeq` and `eventId`. `quantity < 0` gets `400`. |
| `GET /inventory` | Local on-hand for every SKU scanned at this site. Works offline. |
| `GET /inventory/{sku}` | Local on-hand for one SKU; `404` if it was never scanned here. |
| `GET /sync/status` | `unsent`, `lastSuccessfulSync`, `currentBackoffMillis` (0 when healthy). |

**ingest-api**

`POST /v1/sites/{siteId}/events:batch` over HTTPS, presenting the site's client certificate from step-ca ([ADR 0013](docs/adr/0013-short-lived-site-certificates.md)), with an `EventBatch` body (1 to 500 events). There are no site tokens.

| | |
|---|---|
| `202` | `{ batchId, accepted }`: one SQS message per event. |
| `400` | Unreadable body, wrong batch size, unsupported `schemaVersion`, or `quantity < 0`; every problem is listed. |
| `401` | No client certificate, or one for a site ingest-api doesn't know (`INGEST_SITES`), without the site's URI, or revoked. |
| `403` | The certificate is another site's, or an event is for another site. |
| `429` | This site is over its rate limit (100 events a second, bursts up to 2,000; [ADR 0009](docs/adr/0009-per-site-rate-limit-counted-in-events.md)). Comes with `Retry-After`. |
| `503` | SQS failed after the SDK's retries. Comes with `Retry-After` (10s); the edge waits that long plus its jittered backoff, then retries the whole batch. Duplicates are harmless. |

`POST /v1/sites/{siteId}/heartbeat` with the same certificate and a `Heartbeat` body (`siteId`, `highestSiteSeq`, `unsent`, `sentAt`). The edge sends one every 60 seconds. `202` puts one `kind=heartbeat` message on the queue, stamped with ingest-api's clock. `400`, `401`, `403`, and `503` mean the same as for batches ([ADR 0007](docs/adr/0007-heartbeats-go-through-the-queue.md)).

In `v_site_freshness`, an idle site has a recent `last_heartbeat_at` and an old `last_event_at`. An offline site has both old. `not_yet_received` counts events the site has recorded that the cloud hasn't received yet.

## Build and test

```sh
./gradlew build
```

The build needs Docker running: the tests use Testcontainers (Postgres, LocalStack, Toxiproxy, Jaeger), with no mocks for either store. Gradle runs on JDK 25 and downloads it if it isn't installed, so any JDK 17+ can launch `./gradlew`. CI runs the same build on every push.

| Module | Tests |
|---|---|
| `common` | JSON round-trips for the event contract, unknown-field tolerance |
| `edge-agent` | Gapless `siteSeq` under 800 concurrent scans, on-hand rules, outbox, backoff and jitter, pruning, and an end-to-end test with the real cloud services in containers: events pile up while Toxiproxy cuts the link, then drain, and cloud levels match local ones |
| `ingest-api` | `202`, `400`, `401`, `403`, and `503` with SQS cut through Toxiproxy |
| `event-processor` | Same batch twice, shuffled vs ordered, `COUNTED` resets, poison to DLQ, sequence reuse, sync state and gaps, the reporting views, and a deterministic concurrent-transaction test |
| `intake-kotlin` | Embedding parity with the TypeScript service, the shared quantity cases, extraction and matching with retries and timeouts, both APIs on their own ports, idempotent documents and receipts, a model outage sending every line to review |

intake-service has its own tests: `cd intake-service && npm ci && npm test` (Testcontainers with the pgvector image; the model is the only thing faked).

## Configuration

Each service reads `application.yml`; these environment variables override it. In Compose they come from `.env` and `docker-compose.yml`.

| Service | Variable | Default |
|---|---|---|
| edge-agent | `SITE_ID` | required |
| | `EDGE_DEVICE_KEYS` (`scanner-1=<key>,…`; compose takes them from `SITE_A_DEVICE_KEYS` / `SITE_B_DEVICE_KEYS` in `.env`) | required |
| | `INGEST_URL` | `http://localhost:8080` |
| | `EDGE_DATA_DIR` (SQLite files) | `./data` |
| | `HEARTBEAT_INTERVAL` | `60s` |
| | `EDGE_IDENTITY_ENABLED`, `EDGE_IDENTITY_DIR`, `STEP_CA_URL` (the site certificate, its only credential with ingest-api; `INGEST_URL` must be `https`) | `false` (only for edges that never sync), `./identity`, `https://localhost:9000` (compose: `true`) |
| | `EDGE_KEY_STORE` (`file`: `site.key`; `tpm`: the key in the edge's TPM, from the `edge-agent-tpm` image and `scripts/enrol-site.sh install-tpm`, SPEC 6.1), `EDGE_PKCS11_LIBRARY` | `file`, `/usr/lib/pkcs11/libtpm2_pkcs11.so` |
| ingest-api | `INGEST_SITES` (known sites, comma-separated) | `site-a,site-b` |
| | `RATE_LIMIT_EVENTS_PER_SECOND`, `RATE_LIMIT_BURST` (per site) | `100`, `2000` (compose: `2000`, `10000`) |
| | `SQS_ENDPOINT`, `SQS_QUEUE_NAME`, `AWS_REGION` | `http://localhost:4566`, `inventory-events`, `us-east-1` |
| | `INGEST_TLS_ENABLED` (required for sites to authenticate, unless `INGEST_CLIENT_CERTIFICATE` is `alb`), `INGEST_TLS_PORT`, `INGEST_TLS_DIR`, `STEP_CA_URL` | `false`, `8443`, `./identity`, `https://localhost:9000` (compose: TLS on) |
| | `INGEST_CLIENT_CERTIFICATE` (`tls`, or `alb` behind the AWS load balancer) | `tls` |
| event-processor | `DATABASE_PASSWORD` | required |
| | `DATABASE_URL`, `DATABASE_USER` | `jdbc:postgresql://localhost:5432/sitesync`, `sitesync` |
| | `PROCESSOR_POLLERS`, `DATABASE_POOL_SIZE` | `8`, `12` |
| | `ALERTS_CHECK_INTERVAL`, `ALERTS_OFFLINE_AFTER`, `ALERTS_GAP_FOR` | `30s`, `5m`, `5m` |
| | `SQS_DLQ_NAME` | `inventory-events-dlq` |
| | `SQS_ENDPOINT`, `SQS_QUEUE_NAME`, `AWS_REGION` | as ingest-api |
| all three | `OTEL_TRACES_EXPORTER`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_PROTOCOL` | `none` (nothing exported); compose: `otlp`, `http://jaeger:4318`, `http/protobuf` |

Sync timings (batch size, backoff base and cap, the longest `Retry-After` honoured, startup delay, outbox retention) are under `edge.sync` in `edge-agent/src/main/resources/application.yml`. The heartbeat interval (60s) is under `edge.heartbeat`.

## Layout

```
common/            event contract: InventoryEvent, EventBatch, SiteId, Sku
edge-agent/        scan API, SQLite store, outbox, sync worker
ingest-api/        authenticated batch ingest, publishes to SQS
event-processor/   SQS consumer, Postgres writes, level recompute, reporting views
fleet-sim/         scale-test load generator: many edge-agents in one JVM
docker-compose.yml local stack; Dockerfile builds every service
docker/            LocalStack queue init script, Toxiproxy config, power-cut drill (LazyFS)
infra/terraform/   AWS test environment: ECS, and EKS alongside it (applied for test sessions, then destroyed)
deploy/            EKS: Helm chart (helm/site-sync) and cluster setup (k8s/)
intake-service/    TypeScript: LLM receiving intake, and the contract both intakes share (prompts, seed, fixtures, evals)
intake-kotlin/     Kotlin: the same intake behind the same contract; COMPOSE_PROFILES picks one
scripts/           drills, load generator, DLQ replay, Kotlin eval
docs/adr/          architecture decisions
```

## Decisions

1. [Standard SQS queue, not FIFO](docs/adr/0001-standard-sqs-queue-not-fifo.md)
2. [Per-site sequence numbers, not timestamps](docs/adr/0002-per-site-sequence-numbers-not-timestamps.md)
3. [The site is the source of truth; COUNTED resets](docs/adr/0003-site-is-source-of-truth-counted-resets.md)
4. [Recompute instead of incremental update](docs/adr/0004-recompute-instead-of-incremental-update.md)
5. [Transactional outbox at the edge](docs/adr/0005-transactional-outbox-at-the-edge.md)
6. [Backoff with full jitter and a startup delay](docs/adr/0006-backoff-with-full-jitter-and-startup-delay.md)
7. [Heartbeats go through the queue](docs/adr/0007-heartbeats-go-through-the-queue.md)
8. [Alerts are evaluated in the processor and kept in Postgres](docs/adr/0008-alerts-evaluated-in-the-processor.md)
9. [Per-site rate limit, counted in events](docs/adr/0009-per-site-rate-limit-counted-in-events.md)
10. [Device keys at the edge, checked locally](docs/adr/0010-device-keys-at-the-edge.md)
11. [A static dashboard served by the processor](docs/adr/0011-static-dashboard-served-by-the-processor.md)
12. [One trace per scan, with the batch as a link](docs/adr/0012-one-trace-per-scan.md)
13. [Short-lived site certificates (mTLS), not static tokens or IAM Roles Anywhere](docs/adr/0013-short-lived-site-certificates.md) (accepted; built, including keys in a TPM, tested against a software TPM)
14. [The cheapest AWS test environment](docs/adr/0014-cheapest-aws-test-environment.md)
15. [EKS alongside ECS, with a weighted cutover](docs/adr/0015-eks-alongside-ecs-weighted-cutover.md)
16. [The LLM proposes; the site records](docs/adr/0016-llm-proposes-site-records.md)
17. [Receipts go through ingest-api](docs/adr/0017-receipts-go-through-ingest-api.md)
18. [Set the threshold by false accepts, not accuracy](docs/adr/0018-threshold-by-false-accepts.md)
19. [Arithmetic and IDs in code, not in the model](docs/adr/0019-arithmetic-and-ids-in-code.md)
20. [A golden set the model didn't write](docs/adr/0020-golden-set-the-model-didnt-write.md)
21. [Edge SQLite work on platform threads, with no in-process write lock (for now)](docs/adr/0021-edge-sqlite-on-platform-threads.md)
22. [Two intake implementations behind one contract](docs/adr/0022-two-intake-implementations-one-contract.md)
23. [Each intake implementation owns its schema](docs/adr/0023-each-intake-owns-its-schema.md)
24. [ONNX Runtime and a tokenizer, not an embedding framework](docs/adr/0024-onnx-runtime-not-an-embedding-framework.md)

## Versions

Kotlin 2.3, Micronaut 5.2 on JDK 25 (what Micronaut Launch generates today), Postgres 16, AWS SDK v2. LocalStack is pinned to `4.14.0`, the last image that runs without a LocalStack auth token.

Terraform for an AWS test environment is in [infra/terraform](infra/terraform/README.md); it's applied for test sessions and destroyed after (see docs/scale-test.md). It can also run the cloud services on EKS next to ECS and move traffic between them by weight (SPEC 7.2, [ADR 0015](docs/adr/0015-eks-alongside-ecs-weighted-cutover.md), accepted for test, with what we'd change for production); the EKS side hasn't been applied yet. Sites authenticate with short-lived per-site certificates, locally and in AWS ([ADR 0013](docs/adr/0013-short-lived-site-certificates.md)); there are no site tokens.

## How this was built

I wrote the spec ([SPEC.md](SPEC.md)), made the design decisions (the ADRs), and reviewed and merged every change. An AI coding agent (Claude Code) wrote most of the code from that spec, one milestone or issue per pull request, under the working rules in [CLAUDE.md](CLAUDE.md): tests against real Postgres and SQS through Testcontainers, `./gradlew build` and the failure drills passing before each merge. The issues and pull requests keep the history of each step.

## License

[MIT](LICENSE)
