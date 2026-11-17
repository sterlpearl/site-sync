# site-sync: Design Spec

Multi-site inventory sync, rebuilt on Kotlin, Micronaut, SQS, and Postgres.

This rebuilds an earlier GCP proof of concept on AWS-style infrastructure, and fixes the gaps that version left open: offline conflict handling, duplicate events, and the reconnect surge. Everything runs locally with Docker Compose. Cloud deployment comes later.

Keep it generic. Sites are "Site A" and "Site B." No client names, cities, volumes, or systems anywhere in code, docs, or commit messages.

## 1. The problem

A business runs many physical sites. Each site scans inventory in and out on the local network, and its internet connection drops. The sites have to keep working offline, and leadership wants one accurate view of inventory across every site.

Requirements:

- A site keeps scanning and showing its own on-hand counts during an outage.
- Events reach the cloud eventually, with none lost and none double-counted.
- Arrival order doesn't matter. The cloud reaches the same counts whether events arrive in order, out of order, or twice.
- A failed message never blocks the queue. It goes to a dead-letter queue and can be replayed.
- When many sites reconnect at once, they don't overwhelm the ingest API.

## 2. Architecture

```
Site A / Site B (one edge-agent per site)
  POST /scans ──► edge-agent ──► local H2 (inventory + outbox)
                     │
                     │ sync worker: batches, retries with backoff + jitter
                     ▼
               ingest-api (Micronaut HTTP, per-site auth)
                     │ SendMessageBatch
                     ▼
               SQS standard queue ──(5 failed receives)──► DLQ
                     │ long poll
                     ▼
               event-processor (Micronaut, coroutines)
                     │ idempotent write + recompute
                     ▼
               Postgres (events, levels, sync state, reporting views)
```

Mapping from the GCP version:

| GCP version | This version |
|---|---|
| K3s cluster per site + Inventory API + SQLite | One edge-agent container per site with embedded H2 |
| Edge sync agent (gRPC) | Sync worker inside edge-agent (HTTPS + JSON) |
| Cloud Run ingest | ingest-api (later: ECS Fargate) |
| Pub/Sub | SQS standard queue + DLQ |
| Dataflow | event-processor |
| BigQuery | Postgres with reporting views |
| Workload Identity Federation | Per-site bearer tokens locally (later: IAM Roles Anywhere) |

## 3. Tech stack

- Kotlin 2.x on JDK 25, Micronaut 5.x. Use the latest stable versions; generate the project with Micronaut Launch rather than hand-writing the build. (Launch only generates Micronaut 5 on JDK 25. The Gradle daemon runs on JDK 25, provisioned automatically via `gradle/gradle-daemon-jvm.properties`.)
- Gradle multi-module, Kotlin DSL.
- Micronaut Data JDBC, Flyway migrations.
- Postgres 16 in the cloud. H2 in file mode at the edge. (Micronaut Data JDBC supports H2 as a dialect; SQLite isn't a supported dialect.)
- AWS SDK v2 for SQS, pointed at LocalStack. Pinned to `localstack/localstack:4.14.0`, the last image that runs without a LocalStack auth token (2026.x images refuse to start without one).
- Kotlin coroutines for the sync worker and the queue consumer.
- Micronaut Serde for JSON.
- Tests: JUnit 5 with Testcontainers (Postgres, LocalStack, Toxiproxy).

## 4. Modules

```
site-sync/
├── common/            event schema, value classes, shared serialization
├── edge-agent/        local scan API, H2 store, outbox, sync worker
├── ingest-api/        authenticated batch ingest, publishes to SQS
├── event-processor/   SQS consumer, Postgres writes, level recompute
├── docker-compose.yml
├── Dockerfile         one build stage, a runtime target per service
├── docker/            LocalStack queue init script, Toxiproxy config
├── scripts/           outage drill, DLQ replay, load generator
└── docs/adr/          one ADR per decision in section 9
```

## 5. Event contract (`common`)

```kotlin
@JvmInline value class SiteId(val value: String)
@JvmInline value class Sku(val value: String)

enum class EventType { RECEIVED, SOLD, COUNTED }

data class InventoryEvent(
    val eventId: UUID,        // generated at the edge; UUIDv7 so IDs sort by time
    val siteId: SiteId,
    val siteSeq: Long,        // per-site, gapless, starts at 1
    val sku: Sku,
    val type: EventType,
    val quantity: Int,        // RECEIVED/SOLD: positive amount; COUNTED: absolute on-hand
    val occurredAt: Instant,  // site clock; for display only, never for ordering
    val schemaVersion: Int = 1,
)

data class EventBatch(val batchId: UUID, val events: List<InventoryEvent>)
```

Rules:

- `RECEIVED` adds `quantity`. `SOLD` subtracts it. `COUNTED` sets on-hand to `quantity` (a physical cycle count).
- Ordering uses `siteSeq`, never `occurredAt`. Site clocks drift; a sequence number doesn't.
- `eventId` is the dedupe key everywhere.

## 6. Components

### 6.1 edge-agent

Local API (no auth; it's on the site's network):

- `POST /scans` with `{ sku, type, quantity }`. In one local transaction: assign the next `siteSeq`, update local on-hand, and write the event to the outbox. Returns the event. `quantity < 0` gets `400` (the same rule ingest-api enforces, so the outbox never holds an event the cloud will refuse). `SOLD` may take on-hand below zero, as the cloud's recompute does. A scan that got a response must never be lost, even if the agent process dies straight afterwards (a crash or a forced kill). The H2 URL sets `WRITE_DELAY=0` so the transaction is written to the file before `POST /scans` returns. **Known issue:** H2 can still lose a few acknowledged scans when the process is killed on Linux (`scripts/drill-crash.sh`: 16 of 12,454 over 20 kills; see ADR 0005). Replacing the edge store is planned.
- `GET /inventory` and `GET /inventory/{sku}`: local on-hand. Works offline. A SKU never scanned at this site gets `404`.
- `GET /sync/status`: unsent count, last successful sync, current backoff.

Tables (H2):

- `local_inventory(sku PK, on_hand, updated_at)`
- `outbox(event_id PK, site_seq UNIQUE, payload JSON, created_at, sent_at NULL)`
- `site_sequence(id PK, next_seq)`: one row, incremented inside the scan transaction

Sync worker (coroutine on a loop):

1. Read up to 100 unsent outbox rows ordered by `site_seq`.
2. `POST` them as one `EventBatch` to ingest-api with the site's bearer token.
3. On `202`, mark those rows sent. On any failure, leave them unsent.
4. Back off on failure: exponential with full jitter, base 1s, cap 60s. Reset on success.
5. Add a random startup delay (0-10s) so sites restarting together don't sync in lockstep.

Resending is always safe because the cloud dedupes on `eventId`.

### 6.2 ingest-api

- `POST /v1/sites/{siteId}/events:batch`
- Auth: bearer token per site, from config. The token's site must match `{siteId}` and every event's `siteId`; otherwise `403`. A missing, malformed, or unknown token gets `401`.
- Validate: 1-500 events, known `schemaVersion`, `quantity >= 0`. Invalid batch: `400` with details.
- Publish with `SendMessageBatch` in chunks of 10. One SQS message per event. Message attributes: `siteId`, `eventId`, `batchId`.
- If SQS fails after SDK retries, return `503`. The edge will retry the whole batch, and duplicates are harmless.
- Success: `202 { batchId, accepted: <count> }`.
- Stateless. No database.

### 6.3 event-processor

- Long-poll SQS (wait 20s, up to 10 messages) in a coroutine loop. Run a configurable number of pollers (default 2).
- Per message, in one Postgres transaction:
  1. `INSERT ... ON CONFLICT (event_id) DO NOTHING` into `inventory_event`.
  2. If the row was new, recompute `inventory_level` for that `(site_id, sku)` (see 6.4).
  3. Advance `site_sync_state.complete_through_seq` while the next sequence number exists.
- Delete the message only after the transaction commits.
- Poison messages (bad JSON, unknown version): log and leave them. After 5 receives, the redrive policy moves them to the DLQ.
- `scripts/replay-dlq.sh` moves DLQ messages back to the main queue.

### 6.4 Postgres schema (Flyway)

```sql
inventory_event (
  event_id      uuid PRIMARY KEY,
  site_id       text NOT NULL,
  site_seq      bigint NOT NULL,
  sku           text NOT NULL,
  type          text NOT NULL,
  quantity      int  NOT NULL,
  occurred_at   timestamptz NOT NULL,
  received_at   timestamptz NOT NULL DEFAULT now(),
  UNIQUE (site_id, site_seq)
);
CREATE INDEX ON inventory_event (site_id, sku, site_seq);

inventory_level (
  site_id     text,
  sku         text,
  on_hand     int NOT NULL,
  as_of_seq   bigint NOT NULL,
  updated_at  timestamptz NOT NULL,
  PRIMARY KEY (site_id, sku)
);

site_sync_state (
  site_id               text PRIMARY KEY,
  complete_through_seq  bigint NOT NULL DEFAULT 0,
  last_event_at         timestamptz  -- cloud clock (now()) when the processor last stored a new event for the site
);
```

Recompute rule for one `(site_id, sku)`:

- Find the `COUNTED` event with the highest `site_seq`. If there's none, start from 0.
- `on_hand` = that count + sum of `RECEIVED` − sum of `SOLD` for events with a higher `site_seq`.
- `as_of_seq` = highest `site_seq` included.

This gives the same answer for any arrival order and any number of duplicates. It costs a small query per new event, which is fine at proof-of-concept scale (see 9.4).

A `UNIQUE (site_id, site_seq)` violation with a different `event_id` means a site reused a sequence number. That's a bug at the edge: reject the message so it lands in the DLQ.

Reporting views:

- `v_on_hand_by_sku`: on-hand per SKU across all sites.
- `v_site_freshness`: per site, `complete_through_seq`, highest seq received, the gap between them, and `last_event_at`. This is how you see that a site is offline or missing events.

## 7. Local environment

`docker-compose.yml` runs:

- `postgres`
- `localstack` (SQS only), with an init script that creates `inventory-events` and `inventory-events-dlq` (redrive after 5 receives)
- `toxiproxy`, sitting between each edge-agent and ingest-api
- `ingest-api`
- `event-processor`
- `edge-site-a` and `edge-site-b`, each with its own H2 volume and token

Scripts:

- `scripts/load.sh`: sends random scans to both sites.
- `scripts/drill-outage.sh`: cuts Site A through Toxiproxy for 2 minutes while scanning continues, restores it, waits, then checks that Site A's local on-hand matches the cloud's `inventory_level` for every SKU. Prints pass or fail.
- `scripts/drill-crash.sh`: scans continuously at Site A while force-killing its edge-agent (SIGKILL) at random moments and restarting it, 20 times by default. Then it checks that every scan Site A acknowledged reached the cloud, no `siteSeq` was handed out twice, Site A's local on-hand matches the cloud's for every SKU, and the cloud has no gap. Prints pass or fail. It fails today because of the known issue in 6.1.
- `scripts/replay-dlq.sh`: moves DLQ messages back.

## 8. Milestones

Build in this order. Don't start a milestone until the previous one builds and its tests pass. One commit (or PR) per milestone.

**M0. Skeleton.** Gradle multi-module project from Micronaut Launch, all four modules compiling, GitHub Actions running `./gradlew build`.
*Done when:* CI is green on an empty test suite.

**M1. Event contract.** `common` module with the types in section 5 and JSON round-trip tests.
*Done when:* serialization tests pass, including unknown-field tolerance.

**M2. Edge agent, offline only.** Scan API, H2, outbox, local on-hand. No sync yet.
*Done when:* tests show `siteSeq` is gapless under concurrent scans and on-hand is correct.

**M3. Ingest API.** Auth, validation, SQS publish against LocalStack.
*Done when:* Testcontainers tests cover 202, 400, 403 (wrong site), and 503 (SQS down).

**M4. Event processor.** Consumer, idempotent insert, recompute, sync state, DLQ path.
*Done when:* tests prove (a) the same batch twice gives the same levels, (b) a shuffled batch gives the same levels as an ordered one, (c) a `COUNTED` event resets correctly, and (d) a poison message ends up in the DLQ.

**M5. Sync worker.** Batching, backoff with jitter, mark-sent.
*Done when:* a test with Toxiproxy cutting the connection shows events pile up, then drain, with cloud levels matching local ones.

**M6. Compose and drills.** Full `docker-compose.yml` and the three scripts.
*Done when:* `docker compose up` followed by `scripts/drill-outage.sh` prints pass.

**M7. Docs.** README with the diagram, how to run it, and how to run the drill. One ADR per decision in section 9.

Phase 2 (not now): OpenTelemetry tracing with trace context carried in SQS message attributes; Terraform for SQS, ECS Fargate, and RDS; IAM Roles Anywhere for edge credentials; a small React/TypeScript dashboard over the reporting views.

## 9. Decisions (write these up as ADRs)

### 9.1 Standard SQS queue, not FIFO

FIFO's deduplication window is 5 minutes. A site offline for a day resends events long after that, so dedupe has to live in the database regardless. Once the database dedupes and the recompute rule ignores arrival order, FIFO only adds throughput limits. **Cost:** consumers must be idempotent, and they are.

### 9.2 Per-site sequence numbers, not timestamps

Site clocks drift and get reset. A gapless per-site sequence gives a total order within a site and makes missing events visible (`v_site_freshness`). **Cost:** the edge must assign sequences inside the scan transaction, which serializes scans at one site. That's fine at one site's scan rate.

### 9.3 Site is the source of truth; COUNTED resets

The cloud never overrides a site. Conflicts after an outage are resolved by replaying the site's own sequence, and a physical count wins over everything before it. **Cost:** the cloud can't correct a site's mistakes, only report them.

### 9.4 Recompute instead of incremental update

Recomputing from the latest count is correct under any arrival order. With concurrent pollers it needs one ordinary row lock: each transaction locks the `(site_id, sku)` row in `inventory_level`, then the site's `site_sync_state` row, before reading the events. A transaction that overlaps another for the same SKU then waits, and its recompute sees the other's event. The lock order never varies, so there are no deadlocks. Without the lock, two overlapping transactions each recompute without the other's event, and the last write drops one. **Cost:** one extra query per event, and transactions for the same SKU at the same site run one at a time. At larger scale: keep the recompute, but partition `inventory_event` by month. Note that Postgres requires unique constraints on a partitioned table to include the partition key, so `event_id` dedupe would move to a separate receipt table.

### 9.5 Transactional outbox at the edge

Scan and outbox write share one local transaction, so an event can't be recorded locally and lost before sending. **Cost:** the outbox grows during long outages; prune sent rows after 7 days.

### 9.6 Backoff with full jitter and a startup delay

After a regional outage, every site reconnects at once. Jitter spreads the retries out so ingest-api isn't hit in waves. **Cost:** slower recovery for any one site, by up to the cap.

## 10. Out of scope

- Real scanner hardware (the `POST /scans` endpoint stands in for it)
- Multi-tenancy
- Edge fleet management and rollouts
- Cloud deployment (Phase 2)
