# site-sync: Design Spec

Multi-site inventory sync, rebuilt on Kotlin, Micronaut, SQS, and Postgres.

This rebuilds an earlier GCP proof of concept on AWS-style infrastructure, and fixes the gaps that version left open: offline conflict handling, duplicate events, and the reconnect surge. Everything runs locally with Docker Compose. Terraform for an AWS test environment is in 7.1, and EKS alongside it in 7.2.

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
  POST /scans ──► edge-agent ──► local SQLite (inventory + outbox)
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
| K3s cluster per site + Inventory API + SQLite | One edge-agent container per site with embedded SQLite |
| Edge sync agent (gRPC) | Sync worker inside edge-agent (HTTPS + JSON) |
| Cloud Run ingest | ingest-api (later: ECS Fargate) |
| Pub/Sub | SQS standard queue + DLQ |
| Dataflow | event-processor |
| BigQuery | Postgres with reporting views |
| Workload Identity Federation | 24-hour per-site client certificates over mutual TLS, from step-ca (ADR 0013) |

## 3. Tech stack

- Kotlin 2.x on JDK 25, Micronaut 5.x. Use the latest stable versions; generate the project with Micronaut Launch rather than hand-writing the build. (Launch only generates Micronaut 5 on JDK 25. The Gradle daemon runs on JDK 25, provisioned automatically via `gradle/gradle-daemon-jvm.properties`.)
- Gradle multi-module, Kotlin DSL.
- Micronaut Data JDBC, Flyway migrations.
- Postgres 16 in the cloud. SQLite at the edge: Micronaut Data JDBC's `SQLITE` dialect, with `io.micronaut.sql:micronaut-jdbc-sqlite` for the driver. (The edge used H2 until it was found to lose acknowledged scans when the process was killed; see ADR 0005.)
- AWS SDK v2 for SQS, pointed at LocalStack. Pinned to `localstack/localstack:4.14.0`, the last image that runs without a LocalStack auth token (2026.x images refuse to start without one).
- Kotlin coroutines for the sync worker and the queue consumer.
- Micronaut Serde for JSON.
- Tests: JUnit 5 with Testcontainers (Postgres, LocalStack, Toxiproxy).
- intake-service (M8, 6.8): TypeScript on Node 24 LTS, Fastify, zod, `@anthropic-ai/sdk`, transformers.js for local embeddings, pgvector, node-pg-migrate. Tests: Vitest with Testcontainers.
- intake-kotlin (M8.7, 6.9): the same service in Kotlin on Micronaut, with the Anthropic Java SDK (`com.anthropic:anthropic-java`), ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime`) and DJL's Hugging Face tokenizers (`ai.djl.huggingface:tokenizers`) for local embeddings, and Flyway. No pgvector library: vectors go over JDBC as text cast to `vector`. Tests: JUnit 5 with Testcontainers.

## 4. Modules

```
site-sync/
├── common/            event schema, value classes, shared serialization
├── edge-agent/        local scan API, SQLite store, outbox, sync worker
├── ingest-api/        authenticated batch ingest, publishes to SQS
├── event-processor/   SQS consumer, Postgres writes, level recompute
├── fleet-sim/         scale-test load generator: many edge-agents in one JVM (docs/scale-test.md)
├── intake-service/    TypeScript: LLM receiving intake, SKU matching, review queue, evals (M8, 6.8)
├── intake-kotlin/     the same intake service in Kotlin, behind the same contract (M8.7, 6.9)
├── docker-compose.yml
├── Dockerfile         one build stage, a runtime target per service
├── docker/            LocalStack queue init script, Toxiproxy config, power-cut drill (LazyFS)
├── infra/terraform/   AWS test environment (7.1)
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
    val deviceId: String? = null, // the scanner that sent it (6.1); null for events from before device keys
    val traceparent: String? = null, // W3C trace context of the scan (6.7); never stored in Postgres
    val schemaVersion: Int = 1,
)

data class EventBatch(val batchId: UUID, val events: List<InventoryEvent>)

// Sent by the edge every minute, whether or not anything was scanned.
data class Heartbeat(
    val siteId: SiteId,
    val highestSiteSeq: Long, // the last siteSeq this site has handed out (0 before its first scan)
    val unsent: Long,         // outbox rows not yet sent
    val sentAt: Instant,      // site clock; for display only
    val schemaVersion: Int = 1,
)

// What ingest-api puts on the queue for a heartbeat: the heartbeat plus the cloud's receive time.
data class HeartbeatReceived(val heartbeat: Heartbeat, val receivedAt: Instant)
```

Rules:

- `RECEIVED` adds `quantity`. `SOLD` subtracts it. `COUNTED` sets on-hand to `quantity` (a physical cycle count).
- Ordering uses `siteSeq`, never `occurredAt`. Site clocks drift; a sequence number doesn't.
- `eventId` is the dedupe key everywhere.
- A heartbeat says the site is up and reachable. It is never an inventory event and never changes on-hand.
- `traceparent` is optional and only for tracing (6.7). It never affects how an event is validated, stored, or counted, and a missing or malformed value just starts a new trace.

## 6. Components

### 6.1 edge-agent

Local API. Every route needs a device key: `Authorization: Bearer <key>`, else `401`. Each scanner has its own key, from `edge.device-keys` (`scanner-1=<key>,scanner-2=<key>`, set by `EDGE_DEVICE_KEYS`). Keys are checked locally, so this works while the site is offline. Startup fails if the keys are missing, malformed, or if two devices share one. The device's ID goes into each event it scans (`deviceId`), for auditing. Keep the agent on the scanners' network segment too: a key protects the API, but it isn't a reason to expose it more widely. Handing out and rotating keys belongs with fleet management (section 10).

- `POST /scans` with `{ sku, type, quantity }`. In one local transaction: assign the next `siteSeq`, update local on-hand, and write the event to the outbox. Returns the event. `quantity < 0` gets `400` (the same rule ingest-api enforces, so the outbox never holds an event the cloud will refuse). `SOLD` may take on-hand below zero, as the cloud's recompute does. A scan that got a response must never be lost, even if the agent process dies straight afterwards (a crash or a forced kill). The store runs SQLite in WAL mode with `synchronous=FULL`, so the transaction is synced to disk before `POST /scans` returns (`scripts/drill-crash.sh` checks this; see ADR 0005). Requests that touch SQLite run on ordinary (platform) threads, not virtual threads: the driver waits for the write lock inside native code, which holds a virtual thread's carrier, so with more waiting scans than cores the scan holding the lock could get no carrier and every scan stalled until the busy timeout (10s), then failed with `500` (ADR 0021).
- `GET /inventory` and `GET /inventory/{sku}`: local on-hand. Works offline. A SKU never scanned at this site gets `404`.
- `GET /sync/status`: unsent count, last successful sync, current backoff.

Tables (SQLite):

- `local_inventory(sku PK, on_hand, updated_at)`
- `outbox(event_id PK, site_seq UNIQUE, payload JSON, created_at, sent_at NULL)`
- `site_sequence(id PK, next_seq)`: one row, incremented inside the scan transaction
- `applied_receipt(receipt_id PK, event_id, applied_at)`: receipts from intake already applied (M8, migration V2)

Receipt puller (M8; a fourth coroutine, off unless `edge.receipts.enabled`, default false):

1. After the same random startup delay as the sync worker, then every `edge.receipts.interval` (default 30s), `GET /v1/sites/{siteId}/receipts` from ingest-api (6.2), presenting the site certificate.
2. For each receipt, in one SQLite transaction: if `applied_receipt` has its `receiptId`, skip it. Otherwise do what `POST /scans` does with `type=RECEIVED` and `deviceId=intake`, and insert into `applied_receipt`. It's as durable as a scan. (Startup fails if a device key is named `intake`.)
3. Then ack it (`POST /v1/sites/{siteId}/receipts/{receiptId}:ack`). If the ack is lost, the next pull returns the receipt again; it's skipped and acked again.
4. On failure, log it and wait for the next interval, honoring `Retry-After` as the sync worker does. Scanning and the outbox never depend on it.

Sync worker (coroutine on a loop):

1. Read up to 100 unsent outbox rows ordered by `site_seq`.
2. `POST` them as one `EventBatch` to ingest-api, presenting the site certificate (below).
3. On `202`, mark those rows sent. On any failure, leave them unsent.
4. Back off on failure: exponential with full jitter, base 1s, cap 60s. Reset on success. If the failure is a `503` or `429` with a `Retry-After` header (seconds or an HTTP date), wait that long **plus** the jittered backoff, so the site waits at least as long as the cloud asked and sites still spread out. A hint above `edge.sync.retry-after-max` (default 5m) is capped there, so a bad header can't stall a site for hours. An unreadable `Retry-After` is ignored.
5. Add a random startup delay (0-10s) so sites restarting together don't sync in lockstep.

Resending is always safe because the cloud dedupes on `eventId`.

Heartbeat (a second coroutine, independent of the sync loop, so a backlog can't delay it):

1. After the same random startup delay as the sync worker, then every `edge.heartbeat.interval` (default 60s), `POST` a `Heartbeat` to ingest-api, presenting the site certificate.
2. `highestSiteSeq` is `next_seq - 1` from `site_sequence`; `unsent` is the outbox's unsent count.
3. On failure, log it and wait for the next interval. No backoff and no retry: the next heartbeat replaces this one.
4. `edge.heartbeat.enabled` (default true) turns it off.

Site certificate (ADR 0013). The edge gets and renews its certificate, and it is the site's only credential: there are no site tokens (ADR 0013 step 3). Sync and heartbeat present it to ingest-api (6.2) over HTTPS (`INGEST_URL` is `https`) and trust ingest-api's server certificate through `ca-root.crt`.

1. **Enrolment** happens once per site, at install. `scripts/enrol-site.sh <site>` asks step-ca for a one-time token, valid for 1 hour, and runs `step ca certificate` with it on the edge's side, so the private key is generated there and never leaves. It writes three files into the site's identity directory (`EDGE_IDENTITY_DIR`):
   - `site.crt`: the site certificate followed by the intermediate;
   - `site.key`: an ECDSA P-256 key in PKCS#8 PEM, readable only by the agent;
   - `ca-root.crt`: the root.

   Compose does this with a one-shot `enrol-site-a` / `enrol-site-b` service, which skips a site that already has a key.
2. **Renewal worker** (a third coroutine). Every `edge.identity.check-every` (default 10m), it checks whether two-thirds of the certificate's lifetime has passed. If so, it calls `POST /1.0/renew` on step-ca over mutual TLS, presenting the current certificate. step-ca returns a new certificate for the same key, which the worker writes atomically (a temp file, then a rename).

   If the certificate has already expired, it renews with a bearer JWT instead: ES256, signed with the site key, with the certificate chain in the `x5cInsecure` header, `aud` = `<ca-url>/1.0/renew` and `sub` = the site ID. step-ca accepts that however long ago it expired, unless the certificate has been revoked (ADR 0013 amendment 1).

   A failure is logged once and retried at the next check. Scanning and the outbox never depend on it.

   A TLS connection keeps the certificate it was opened with, and heartbeats keep the connection to ingest-api busy. So the edge's HTTP client closes each connection to ingest-api 10 minutes after opening it (`connect-ttl`), and a renewed certificate is presented within 10 minutes.
3. **The key** sits behind a small interface (`SiteKeyStore`), chosen by `edge.identity.key-store` (`EDGE_KEY_STORE`): `file` (default) or `tpm` (ADR 0013 amendment 5).
   - `file`: `site.key`, as enrolment above writes it.
   - `tpm`, for edges that have a TPM 2.0: the key is generated inside the TPM and can't be read out of it, so there is no `site.key`. The agent uses it through PKCS#11: the JDK's own SunPKCS11 provider, loading tpm2-pkcs11 (`edge.identity.pkcs11-library`, `EDGE_PKCS11_LIBRARY`). tpm2-pkcs11 keeps one token, labelled `site`, in `<identity dir>/tpm2-pkcs11` (`TPM2_PKCS11_STORE`). The token holds the key only as a blob that this TPM alone can load, so a copied identity directory is useless without the TPM. It reaches the TPM through `TPM2_PKCS11_TCTI` (default `device:/dev/tpmrm0`, the kernel's resource manager). The token's user PIN is in `tpm.pin` in the identity directory, readable only by the agent.
   - **Enrolment with a TPM** runs on the edge in the `edge-agent-tpm` image: `scripts/enrol-site.sh install-tpm`, which runs `docker/tpm/enrol-tpm.sh`. That script creates the token with a random user PIN, and a random SO PIN that it doesn't keep: a lost PIN means enrolling again. Then `edge-agent enrol-tpm` generates the key in the TPM, sends step-ca a certificate request signed with it (`POST /1.0/sign` with the one-time token), and writes `site.crt` and `ca-root.crt` as above. The certificate is also stored in the token next to the key (alias `site`), because PKCS#11 finds a key through its certificate. A site that already has `site.crt` and its key in the token is left alone.
   - Renewal (2) and TLS to ingest-api use the TPM key the same way. The certificate presented is always the one in `site.crt`, re-read when it changes; the copy in the token isn't updated.
   - The `edge-agent-tpm` image target is the edge image plus tpm2-pkcs11 and its tools. Compose doesn't use it. Its test runs it against swtpm, a software TPM, with tpm2-abrmd as the resource manager in place of the kernel's.
4. `GET /sync/status` adds `certificateExpiresAt`, which is null when there's no certificate.
5. `edge.identity.enabled` defaults to false, for tests and drills that never reach ingest-api. Without it the edge sends no credential, which ingest-api refuses (`401`), so every real edge sets it. Compose does.
6. **Retiring a site, or replacing its device.** Revocation in step-ca works one serial at a time, and every renewal makes a new serial with the same key, so revoking doesn't block a site by itself (ADR 0013 amendment 1).
   - To retire a site: remove it from ingest-api's known sites (6.2), which refuses any certificate for it, then revoke its current certificate with `scripts/enrol-site.sh retire <site> <serial or certificate file>`.
   - To replace a site's device and keep its site ID: enrol the new device, then revoke the old device's current certificate the same way.

### 6.2 ingest-api

- `POST /v1/sites/{siteId}/events:batch`
- Auth (ADR 0013). A site proves who it is with its client certificate: the site is the certificate's CN, checked as below. No certificate, or one that fails a check, gets `401`. There are no bearer tokens (ADR 0013 step 3), and an `Authorization` header is ignored.

  The authenticated site must match `{siteId}` and every event's `siteId`; otherwise `403`.
- Where the client certificate comes from: `ingest.auth.client-certificate` is `tls` (default: ingest-api's own TLS connection, below) or `alb` (the load balancer's `X-Amzn-Mtls-Clientcert-Leaf` header, in AWS, 7.1). With `tls`, `ingest.tls.enabled` must be on, or ingest-api refuses to start.
- Certificates. With `ingest.tls.enabled`, ingest-api also serves HTTPS on `ingest.tls.port` (default 8443), next to plain HTTP on 8080. Plain HTTP carries no client certificate, so with `tls` it serves only `/health` usefully: the site routes answer `401` there.
  - It asks for a client certificate but doesn't require one at the TLS layer. A certificate that doesn't chain to the CA root (`ca-root.crt`) fails the handshake.
  - A certificate that does chain to the root still gets `401` if:
    - it's outside its validity at the time of the request. The handshake checked that too, but a connection can outlive its certificate.
    - its CN isn't a known site. Known sites are `ingest.sites` (`INGEST_SITES`, comma-separated; default `site-a,site-b`), which must not be empty. Retiring a site removes it from this list (6.1).
    - it doesn't carry exactly the site's URI, `spiffe://site-sync/site/<CN>`. Only the site template adds it, so a certificate from the `servers` provisioner that names a site isn't taken for that site.
    - its serial is in step-ca's CRL. ingest-api fetches `<ca-url>/1.0/crl` at startup and every `ingest.tls.crl-refresh` (default 1m), over TLS checked against the root. If a fetch fails, it keeps the last CRL it got. Until it has had one, it refuses every certificate.
  - The first time it sees each certificate serial for a site, ingest-api logs the site and serial at INFO, so a lost device's last serial can be found and revoked.
  - ingest-api's own server certificate comes from step-ca's `servers` provisioner: `CN=ingest-api`, DNS SANs `ingest-api`, `toxiproxy` and `localhost`, `serverAuth` and `clientAuth`. It's enrolled like a site (6.1) into `ingest.tls.dir` (`site.crt`, `site.key`, `ca-root.crt`), renewed by the same renewal worker as the edge at two-thirds of its lifetime, and reloaded from the files when they change. It is checked at startup too, so a certificate that expired while ingest-api was down is renewed before it is served for long.
- Validate: 1-500 events, known `schemaVersion`, `quantity >= 0`. Invalid batch: `400` with details.
- Publish with `SendMessageBatch` in chunks of 10. One SQS message per event. Message attributes: `siteId`, `eventId`, `batchId`.
- Rate limit per site (the authenticated site), counted in events: a token bucket refilling at `ingest.rate-limit.events-per-second` (default 100) and holding up to `ingest.rate-limit.burst` (default 2000, and at least one full batch of 500). A batch costs its event count and a heartbeat costs 1. Over the limit: `429` with `Retry-After` set to the seconds until the request would fit, rounded up. A refused request costs nothing. The check comes after validation and before publishing, so a bad batch gets `400`, not `429`. The buckets live in memory, so each ingest-api instance limits on its own.
- If SQS fails after SDK retries, return `503` with `Retry-After: <seconds>` (`ingest.retry-after`, default 10s). The edge will retry the whole batch, and duplicates are harmless.
- Success: `202 { batchId, accepted: <count> }`.
- `POST /v1/sites/{siteId}/heartbeat` with a `Heartbeat`. Same auth as the batch endpoint; the heartbeat's `siteId` must match too (`403`). `400` for an unknown `schemaVersion` or a negative `highestSiteSeq` or `unsent`. Publishes one `HeartbeatReceived` message with `receivedAt` set to ingest-api's clock, and the message attribute `kind=heartbeat`. `503` if SQS fails. Success: `202`.
- Event messages carry `kind=event`. The processor treats a message without `kind` as an event.
- Receipts (M8), only when `ingest.intake.url` (`INTAKE_URL`) is set; otherwise these routes are `404`, so a stack without intake-service is unchanged:
  - `GET /v1/sites/{siteId}/receipts` and `POST /v1/sites/{siteId}/receipts/{receiptId}:ack`. Same auth as the batch endpoint; the authenticated site must match `{siteId}` (`403`). Each costs 1 from the site's rate limit, like a heartbeat.
  - ingest-api forwards them to intake-service's site API (6.8), setting `X-Site-Id` to the authenticated site and dropping any `X-Site-Id` the client sent. If intake-service fails or takes longer than 5s: `503` with `Retry-After`. ingest-api still has no database (9.15).
- `GET /health`: `200` with no auth, for the load balancer. It says only that the process is up; it doesn't check SQS.
- Stateless. No database.

### 6.3 event-processor

- Long-poll SQS (wait 20s, up to 10 messages) in a coroutine loop. Run a configurable number of pollers (`PROCESSOR_POLLERS`, default 8). Each holds one database connection while it applies a message, so the pool must have at least that many, plus a few for the dashboard and alerts.
- Per message, in one Postgres transaction:
  1. `INSERT ... ON CONFLICT (event_id) DO NOTHING` into `inventory_event`.
  2. If the row was new, recompute `inventory_level` for that `(site_id, sku)` (see 6.4).
  3. Advance `site_sync_state.complete_through_seq` while the next sequence number exists.
- A `kind=heartbeat` message upserts the site's `site_sync_state` row: `last_heartbeat_at` and `edge_highest_seq` only move forward (`GREATEST`), so a heartbeat delivered late or twice changes nothing.
- Delete a message only after its transaction commits. A poller applies each message of a receive in turn, then deletes the ones that committed with one `DeleteMessageBatch`. A delete that fails, wholly or for some entries, leaves those messages to be redelivered, and their events are deduped on `event_id`.
- Once a minute, log the messages handled, and the median and p95 time to apply one message and to delete one batch. The scale test reads these lines to find the processor's limit (issue #26).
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
  device_id     text,       -- the scanner that sent it; null for events from before device keys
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
  last_event_at         timestamptz, -- cloud clock (now()) when the processor last stored a new event for the site
  last_heartbeat_at     timestamptz, -- ingest-api's clock when it received the site's latest heartbeat
  edge_highest_seq      bigint       -- the highest siteSeq the site has reported handing out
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
- `v_site_freshness`: per site, `complete_through_seq`, highest seq received, the gap between them, `last_event_at`, `last_heartbeat_at`, `edge_highest_seq`, and `not_yet_received` (`edge_highest_seq` minus the highest seq received, never below 0). This is how you see that a site is offline or missing events:
  - idle: recent `last_heartbeat_at`, old `last_event_at`;
  - offline: both old;
  - backlog at the edge: `not_yet_received > 0`;
  - events lost in the cloud pipeline: `gap > 0`.

### 6.5 Alerts (event-processor)

An alert monitor runs inside event-processor every `alerts.check-interval` (default 30s). Each check runs in one Postgres transaction and starts by taking a transaction-scoped advisory lock (`pg_try_advisory_xact_lock`). With several processors running, only one evaluates at a time and the others skip that round.

| Alert | Condition | Fires after it has held for |
|---|---|---|
| `SITE_OFFLINE` | The site's latest heartbeat is older than `alerts.offline-after` (default 5m). A site that has never sent a heartbeat is judged by its latest event. | immediately (the condition already includes the wait) |
| `SITE_GAP` | The site's `gap` in `v_site_freshness` is above 0. | `alerts.gap-for` (default 5m), so a gap that fills itself (out-of-order delivery) doesn't alert |
| `DLQ_NOT_EMPTY` | The DLQ (`processor.dlq-name`) holds at least one message, visible or in flight. | immediately |

`alerts.offline-after` must be longer than the edge's heartbeat interval, or a healthy site looks offline between heartbeats.

State lives in an `alert` table: `id`, `kind`, `site_id` (null for `DLQ_NOT_EMPTY`), `detail`, `condition_since`, `fired_at`, `resolved_at`. Each check:

- A condition seen for the first time is inserted as pending (`fired_at` null), or as fired straight away if its wait is zero.
- A pending alert fires once it has held for its wait: set `fired_at` and log at WARN `ALERT FIRING <kind> <site>: <detail>`.
- When a condition clears, a pending alert is deleted (it never fired), and a fired one gets `resolved_at` and logs `ALERT RESOLVED`.
- If SQS can't be reached, the DLQ isn't checked that round and its alert is left as it was. An unreachable SQS doesn't resolve the alert.
- A kind and site have at most one open (unresolved) alert, enforced by a partial unique index.

`v_active_alerts` lists fired, unresolved alerts. The outputs are the log line, the view, and (when configured) a chat message, below.

#### Notifications (Microsoft Teams)

When `alerts.webhook.url` is set (`ALERTS_WEBHOOK_URL`), each alert that fires and each that resolves posts one message to a Microsoft Teams channel, through a Teams Workflows webhook ("Send webhook alerts to a channel"; Office 365 connector webhooks were retired in May 2026). No reminders in between. With no URL, nothing is written or sent and alerts behave as above.

- **Written with the alert.** In the same transaction that fires or resolves an alert, the check inserts an `alert_notification` row: `id`, `alert_id`, `event` (`FIRED` or `RESOLVED`), `created_at`, `attempts`, `next_attempt_at`, `last_error`, `sent_at`, `given_up_at`. One row per alert and event (unique). A crash after the commit means the message is sent late, never lost; a crash before it means neither the change nor the message happened.
- **Sent by a notifier** in event-processor, every `alerts.webhook.send-interval` (default 5s), only while `alerts.enabled`. It claims due rows (`sent_at` and `given_up_at` null, `next_attempt_at` reached) with `FOR UPDATE SKIP LOCKED`, so with several processors each row goes to one of them. It skips a row while an earlier row for the same alert is unsent, so a RESOLVED never arrives before its FIRED.
- **Delivery is at least once.** A row is marked sent after Teams answers 2xx. If the processor dies between that answer and the commit, the message is sent again; there's no way to make a webhook post exactly once.
- **Failures retry** (any non-2xx, timeout or connection error): `attempts` goes up and `next_attempt_at` moves by exponential backoff with full jitter (base `alerts.webhook.retry-base`, default 5s; cap `alerts.webhook.retry-cap`, default 10m), plus `Retry-After` when Teams sends one. `last_error` keeps the status or error type. A row still unsent after `alerts.webhook.give-up-after` (default 24h) gets `given_up_at` and an ERROR log line, and is never sent.
- **Teams' limits:** more than four requests a second are throttled, so the notifier waits `alerts.webhook.min-gap` (default 300ms) between posts. A message is at most 28 KB, so `detail` is cut to 1,000 characters.
- **The message** is an Adaptive Card (version 1.2): a title `FIRING <kind> <site>` or `RESOLVED <kind> <site>` (`-` for no site), the detail, and facts for the alert, the site, when it fired and when it resolved.
- **The URL is a secret:** anyone holding it can post to the channel. It lives in `.env` locally, is never logged (errors name the status or exception type only), and isn't committed. In AWS it would come from Secrets Manager; that wiring is a later step.
- `scripts/alert-test-card.sh` posts one test card to the URL in `.env`, to check the channel without making an alert fire. In compose, the URL defaults to a local `webhook-sink` that records what it receives, and `scripts/drill-alerts.sh` checks that each FIRING and RESOLVED card arrives.

### 6.6 Dashboard (event-processor)

A read-only status page, served by event-processor, so nobody has to query the views by hand.

- `GET /api/dashboard` returns one JSON document:
  - `generatedAt`;
  - `sites`: every row of `v_site_freshness`, ordered by `site_id`, each with a `status` (below) and the instant it was last heard from (`lastSeenAt`: the latest heartbeat, or the latest event if it has never sent one);
  - `alerts`: every row of `v_active_alerts`, oldest `fired_at` first;
  - `onHand`: `v_on_hand_by_sku` ordered by `sku`, at most `dashboard.max-skus` rows (default 500), with `onHandTruncated` true when there were more.
- A site's `status` is the first that applies:
  1. `OFFLINE`: last heard from longer ago than `alerts.offline-after` (the `SITE_OFFLINE` rule);
  2. `GAP`: `gap > 0`;
  3. `BACKLOG`: `not_yet_received > 0`;
  4. `IDLE`: heard from recently, but its latest event is older than `alerts.offline-after`, or it has none;
  5. `OK`.
  The status is what holds right now. `GAP` shows at once, even though `SITE_GAP` waits `alerts.gap-for` before it fires.
- `GET /dashboard` (or `/dashboard/`) serves one static HTML page (plain HTML, CSS, and JavaScript, no build step and nothing loaded from other hosts) that fetches `/api/dashboard` every 5 seconds and shows the sites, the firing alerts, and on-hand by SKU.
- No authentication. It's read-only, and compose publishes it on `127.0.0.1` only. A deployment must not route it to the internet; adding auth is part of exposing it.

### 6.7 Tracing (all services)

OpenTelemetry through Micronaut's tracing module (`micronaut-tracing-opentelemetry-http`), exporting OTLP. Export is off unless `otel.traces.exporter` is set (default `none`), so an edge with no collector sends nothing and logs nothing about it.

One scan is one trace:

1. **edge-agent, `POST /scans`:** the HTTP server span is the trace's root. The scan stores that span's context in the event's `traceparent`, so it waits in the outbox with the event.
2. **edge-agent, sync:** each batch `POST` is its own trace (it carries up to 500 scans).
3. **ingest-api:** for each event, a `PRODUCER` span `inventory-events publish`, whose parent is the event's `traceparent` and which links to the batch request's span. Its context goes on the SQS message as a `traceparent` attribute, and the event is published without its `traceparent` field. Heartbeats aren't traced past the HTTP request.
4. **event-processor:** for each event message, a `CONSUMER` span `inventory-events process` whose parent is the `traceparent` attribute, with a child span `postgres apply` around the transaction. A message without the attribute starts a new trace.

Span attributes: `site.id`, `event.id`, and `site.seq` on the producer and consumer spans, and `messaging.system=aws_sqs` and `messaging.destination.name` on both.

In compose, every service exports to a Jaeger container (`jaegertracing/jaeger:2.22.0`, UI on `127.0.0.1:16686`). Every span is kept (no sampling), which is fine locally; a deployment should sample.

### 6.8 intake-service (M8)

Turns supplier documents (packing slips, invoices) into receipts that a site applies as `RECEIVED` scans. An LLM reads the document, code checks what it read, and the site records it (9.14). TypeScript on Node, in `intake-service/`, with its own `package.json` and `Dockerfile`; it isn't part of the Gradle build.

```
operator ──► intake-service :3000 (127.0.0.1 only)
               1. extract lines (LLM, structured output)
               2. find candidate SKUs (pgvector, top 5)
               3. pick a SKU or no match, with a confidence (LLM)
               4. compute the quantity (code)
               5. decide: READY (automatic) or REVIEW
               ▼
         Postgres, schema `intake` ◄── review API (operator)
               ▲
               │ intake-service :3001 (internal), X-Site-Id from ingest-api
         ingest-api (site certificate, 6.2)
               ▲
               │ pull READY receipts, ack
         edge-agent receipt puller ──► applied as a RECEIVED scan (6.1)
```

Operator API (port 3000). No auth: compose publishes it on 127.0.0.1 only, like the dashboard, and a deployment must add auth before exposing it.

- `POST /v1/sites/{siteId}/documents` with `{ text }`. `404` for a site not in `INTAKE_SITES`. Synchronous, with a 60s budget for model calls. Returns each line's extraction, candidates, match, confidence, quantity and decision, and the document's model, prompt version, threshold and token usage. `201` when it was processed now, `200` when it had been processed before.
- `GET /v1/documents/{documentId}`.
- `GET /v1/review?siteId=`: lines waiting for a person, oldest first.
- `POST /v1/review/{documentId}/{lineNo}` with `{ action: ACCEPT | CORRECT | REJECT, sku?, quantity? }`. ACCEPT and CORRECT make the line's receipt READY. CORRECT needs a catalog `sku` and `quantity > 0`. ACCEPT keeps the line's match and quantity, so a line without both gets `400` (use CORRECT). A line already decided gets `409`; an unknown one, `404`.

Site API (port 3001). Only ingest-api calls it (6.2):

- `GET /internal/sites/{siteId}/receipts?limit=`: `{ receipts: [{ receiptId, sku, quantity }] }`, the site's READY receipts, oldest first (by when they became READY). Default and maximum 50; a larger `limit` is capped.
- `POST /internal/sites/{siteId}/receipts/{receiptId}:ack`: marks it APPLIED. Acking an APPLIED receipt is a no-op `204`; an unknown one is `404`.
- Both need `X-Site-Id` equal to `{siteId}`, else `403`. intake-service trusts that header because only ingest-api can reach port 3001: compose doesn't publish it, and a deployment must keep it that way (9.15).

Rules:

- `documentId` = SHA-256 of the site ID and the text with whitespace normalized. The same document for the same site returns the first result and creates nothing.
- `receiptId` = UUIDv5 of `documentId` and the line number, so every retry names the same receipt.
- The model never does arithmetic (9.17). It extracts `{ description, count, unit, packSize? }`, and code computes `quantity`. A quantity that doesn't parse, or isn't above 0, sends the line to REVIEW.
- Model output is validated with zod. Invalid output gets one retry; then the line goes to REVIEW.
- If the model is unavailable, over its 60s budget, or times out, every line goes to REVIEW. Nothing is made READY automatically.
- A line is READY automatically only when its confidence is at least `INTAKE_AUTO_ACCEPT_THRESHOLD` and its quantity computed cleanly (9.16). A line with no match goes to REVIEW, since a person may know the SKU.
- Each document stores the model name, prompt version and the threshold its lines were decided at, so any result can be traced to what produced it, and the tokens its model calls used per model (`usage`: `[{ model, calls, inputTokens, outputTokens, cacheWriteTokens, cacheReadTokens }]`, or null when the client reports none, as the fake doesn't).
- The model sits behind a small `LlmClient` interface, chosen by `INTAKE_LLM`: `anthropic` (default, through `@anthropic-ai/sdk`, model from `INTAKE_MODEL`) or `fake` (answers from fixture files, for tests and drills, so they need no API key). `ANTHROPIC_API_KEY` goes in `.env`, and only its name in `.env.example`.
- Embeddings are computed locally with transformers.js (`all-MiniLM-L6-v2`, 384 dimensions), so the catalog never leaves the machine and no second API key is needed.
- pgvector exists once per database, in the schema of whichever intake service created it first (its own schema; 6.9). Before migrating, and on every new connection, a service looks up that schema (`pg_extension`) and puts it on the search path after its own, so either service can start first and neither writes to the other's schema.

Tables (Postgres, schema `intake`). intake-service owns the schema and migrates it at startup with node-pg-migrate; the Kotlin services never touch it (intake-kotlin has its own, 6.9).

- `sku_catalog(sku PK, description, unit, pack_size, embedding vector(384))`, seeded from `intake-service/seed/catalog.json` (about 200 synthetic SKUs) by `npm run seed`
- `document(document_id PK, site_id, text, model, prompt_version, threshold, usage jsonb, created_at)`
- `line(document_id, line_no, raw_text, extracted jsonb NULL, candidates jsonb, matched_sku NULL, confidence NULL, quantity NULL, decision, review_reason NULL, receipt_id UNIQUE, receipt_status, ready_at NULL, decided_at NULL, applied_at NULL, PRIMARY KEY (document_id, line_no))`
  - `extracted` and `confidence` are null when the model's answer couldn't be used (an outage, or invalid output twice); `review_reason` says why a line waits for a person; `ready_at` is when its receipt became READY
  - `decision`: AUTO, REVIEW, ACCEPTED, CORRECTED, REJECTED
  - `receipt_status`: NONE (under review or rejected), READY, APPLIED

Config: `DATABASE_URL`, `INTAKE_LLM`, `INTAKE_MODEL`, `ANTHROPIC_API_KEY`, `INTAKE_AUTO_ACCEPT_THRESHOLD` (default 0.90, set by the M8.5 sweep), `INTAKE_SITES` (default `site-a,site-b`).

Not in M8: tracing (6.7), the AWS environment (7.1), PDFs and images.

### 6.9 intake-kotlin (M8.7)

A second implementation of 6.8, in Kotlin on Micronaut, in the Gradle module `intake-kotlin/`. A deployment runs one of the two, never both (9.20). Everything in 6.8 holds for it unless this section says otherwise: the operator and site APIs (paths, bodies, status codes, ports 3000 and 3001), the rules, the decisions, the tables and the config names.

The contract, and where its single copy lives. intake-service owns these files; the Kotlin build copies them in and never edits them:

- The HTTP APIs in 6.8. The eval runner grades either implementation through them (`--url`), and the drills call them.
- The prompts and output schemas: `intake-service/prompts/{extract-v2,match-v1}.txt` and `.schema.json`. A prompt version names one text and one schema, so equal versions mean equal prompts. A TypeScript test checks that its zod schemas produce the committed JSON schemas.
- The catalog seed, `intake-service/seed/catalog.json`.
- The fake model's fixtures, `intake-service/fixtures/llm/`, read the same way (6.8's `INTAKE_LLM=fake`).
- Reference embeddings, `intake-service/contract/embedding-reference.json`: texts and intake-service's vectors for them, which intake-kotlin must match to within 1e-4 per dimension.
- Quantity parsing cases, `intake-service/contract/quantity-cases.json` (`{ item: { unit, packSize }, count, unit, packSize, quantity | null }`, null meaning it must fail), which both implementations' tests run.
- The user messages each prompt is sent with, described in `intake-service/prompts/README.md`.

What differs from 6.8:

- **Schema:** its own schema, `intake_kt`, with the same tables, migrated by Flyway at startup (9.21). It never reads or writes `intake`, though its search path may include it when pgvector lives there (6.8).
- **Seed:** at startup it embeds and writes any catalog SKU missing from its table or different from the seed, so it needs no separate seed step. Vectors from one implementation are never mixed with the other's.
- **Embeddings:** the same model, all-MiniLM-L6-v2 (384 dimensions) at the same Hugging Face revision as intake-service, run with ONNX Runtime; DJL's tokenizer reads the model's `tokenizer.json`, and our code does the mean pooling and normalization (9.22). The Docker image holds the model files, pinned by SHA-256, as the TypeScript image does.
- **Model calls:** the Anthropic Java SDK, with the TypeScript client's request options (structured output against the shared schema, low effort, server-side fallback). Outputs are parsed into data classes and checked by code (every field present, SKU among the candidates, confidence in 0..1); invalid output gets one retry, as in 6.8.
- **Concurrency:** coroutines. Lines are matched in parallel. A document's model calls share one 60s deadline, as in 6.8: each call runs under `withTimeout` for whatever is left of it.
- **Fake model:** the fixtures are listed in an index the build writes, since a jar's resources can't be listed reliably.
- **Ports:** both listeners belong to one Micronaut server, and a filter answers `404` to an operator route on 3001 or a site route on 3000.
- **Config:** `DATABASE_URL` (JDBC form), `DATABASE_USER` and `DATABASE_PASSWORD`, like the other Kotlin services; the `INTAKE_*` names and defaults of 6.8, in `application.yml`.

Choosing one in compose: each service has a profile, `intake-ts` or `intake-kotlin`, and both answer to the network alias `intake-service`, so ingest-api's `INTAKE_URL` doesn't change. `.env.example` sets `COMPOSE_PROFILES=intake-ts`. Switching on a running stack: stop the old one once its READY receipts are applied, then start the other; each has its own schema, so nothing is carried over (9.21). Helm doesn't deploy either yet; when it does, one value picks the image.

Evals: the runner in `intake-service/evals/` grades it over HTTP. `--label` names the implementation in the report (`typescript` when the runner starts the service itself; required with `--url`), and each label has its own baseline and report, `evals/baseline-<label>.json` and `evals/report-<label>.md`. A partial run (`--limit`, `--cases`) writes `report-<label>.partial.md` instead, which git ignores. The CI eval job runs for each implementation whose files, or the contract's, a ready PR touches.

## 7. Local environment

`docker-compose.yml` runs:

- `postgres` (`pgvector/pgvector:pg16`: Postgres 16 with pgvector, for intake-service's catalog, 6.8)
- `localstack` (SQS only), with an init script that creates `inventory-events` and `inventory-events-dlq` (redrive after 5 receives)
- `toxiproxy`, sitting between each edge-agent and ingest-api. The edges' proxies forward to ingest-api's HTTPS port, so TLS passes through them untouched.
- `ingest-api`, with TLS on (sites authenticate by certificate only), using the server certificate that `enrol-ingest-api` gets
- `event-processor`
- `edge-site-a` and `edge-site-b`, each with its own SQLite volume and an identity volume holding its certificate (6.1)
- `step-ca` (`smallstep/step-ca:0.30.2`), the site CA from ADR 0013. On first start it creates a root and an intermediate. Each start applies `docker/step-ca/start.sh`:
  - a JWK provisioner, `enrol`, for one-time enrolment tokens, and a second one, `servers`, for ingest-api's server certificate (6.2);
  - certificates of 24h by default (1 minute to 24 hours allowed);
  - renewal after expiry, with no time limit (ADR 0013 amendment 1);
  - the site template: `CN=<site>`, the URI `spiffe://site-sync/site/<site>`, `clientAuth` only;
  - a CRL at `/1.0/crl`.

  Its password comes from `STEPCA_PASSWORD` in `.env`. Locally the root key stays in the CA's volume; in production it's kept offline (ADR 0013).
- `enrol-site-a`, `enrol-site-b` and `enrol-ingest-api`: one-shot services in the step-ca image that run `docker/step-ca/enrol.sh` to enrol each site, and ingest-api's server certificate, once (6.1, 6.2)
- `jaeger`, receiving traces from every service (6.7)
- `intake-service` (M8, 6.8): the operator API on `127.0.0.1:3000`, and the site API on 3001, not published. It's off until `.env` sets `INTAKE_URL=http://intake-service:3001` (for ingest-api) and `EDGE_RECEIPTS_ENABLED=true` (for the edges), so the stack runs without an API key.

The dashboard (6.6) is at `http://localhost:8080/dashboard`, and traces (6.7) at `http://localhost:16686`.

Scripts:

- `scripts/load.sh`: sends random scans to both sites, or only Site A when `SITE_B_URL` is set empty.
- `scripts/drill-outage.sh`: cuts Site A through Toxiproxy for 2 minutes while scanning continues, restores it, waits, then checks that Site A's local on-hand matches the cloud's `inventory_level` for every SKU. Prints pass or fail.
- `scripts/drill-crash.sh`: scans continuously at Site A while force-killing its edge-agent (SIGKILL) at random moments and restarting it, 20 times by default. Then it checks that every scan Site A acknowledged reached the cloud, no `siteSeq` was handed out twice, Site A's local on-hand matches the cloud's for every SKU, and the cloud has no gap. Prints pass or fail.
- `scripts/drill-alerts.sh`: makes each alert fire and then resolve on the running stack. It cuts Site A off (`SITE_OFFLINE`), sends a drill site's events with a missing sequence number straight to SQS (`SITE_GAP`), and sends a poison message that gets dead-lettered (`DLQ_NOT_EMPTY`). It removes the drill site's rows and its dead-lettered message afterwards. Compose runs the processor with short thresholds (`ALERTS_OFFLINE_AFTER` 45s, `ALERTS_GAP_FOR` 30s, check every 5s) and the edge with a 10s heartbeat, so the drill takes minutes.
- `scripts/drill-powercut.sh`: runs its own edge-agent, outside the stack, with its data directory on LazyFS, a FUSE file system that drops writes that weren't fsynced. It scans continuously, then cuts the power (SIGKILL, then LazyFS drops its unsynced data) and restarts, 10 times by default. Then it checks that no `siteSeq` was acknowledged twice, a new scan's `siteSeq` is above every acknowledged one, the outbox holds exactly that many events, and on-hand per SKU covers the acknowledged scans. It first runs a control with `synchronous=OFF`, which must fail those checks, or the drill can't detect loss. Sync is off, so the cloud isn't touched. Prints pass or fail.
- `scripts/fleet-rehearsal.sh`: the scale test's local rehearsal (docs/scale-test.md). It runs `fleet-sim`, one edge-agent context per simulated site (50 by default, each with its own certificate and SQLite file), through its own Toxiproxy proxy. It cuts that link mid-run, then checks that every site ends complete in the cloud and reports catch-up time, peak backlog, queue depth, and throughput. It enrols every fleet site with step-ca before the run (skipped for sites that already have a key), adds the fleet's sites to ingest-api's known sites, and removes the fleet's rows from Postgres afterwards. The fleet syncs over HTTPS with those certificates, as real edges do. Prints pass or fail. Both this and the outage drill also run against AWS with `CLOUD=aws` (7.1).
- `scripts/replay-dlq.sh`: moves DLQ messages back.

### 7.1 AWS test environment (`infra/terraform`)

Terraform for a test environment in `us-east-1`, cheapest layout (ADR 0014). It's applied for test sessions and destroyed after; applying it needs the owner's approval each time because it costs money.

- **SQS:** `inventory-events`, and `inventory-events-dlq` after 5 receives, as locally.
- **RDS:** Postgres 16, `db.t4g.micro`, single-AZ, in private subnets. The password is managed by RDS in Secrets Manager.
- **ECS Fargate (ARM64, 0.25 vCPU / 0.5 GB):** ingest-api behind an ALB, and event-processor with no inbound traffic, so the dashboard (6.6) isn't reachable from the internet. ingest-api's size and heap share are variables (`ingest_cpu`, `ingest_memory`, `ingest_max_ram_percent`, default 60%). The default suits a couple of sites. For 200 sites use 0.5 vCPU / 1 GB: 0.25 vCPU / 512 MB was killed for running out of memory under 200 sites, and 0.5 vCPU / 1 GB held both the steady state and a 10-minute outage of all of them (docs/scale-test.md, 2026-12-06).
- **ALB:** health checks `GET /health` (6.2). It accepts traffic only from `allowed_cidrs`. It serves HTTPS on 443, and port 80 only redirects there.
- **Site certificates (ADR 0013 step 4, amendments 3 and 4).** `certificate_arn`, `mtls_ca_bundle_file` and `mtls_crl_file` are required. The HTTPS listener checks client certificates itself (mutual TLS, `verify` mode) and ingest-api takes the site from the certificate:
  - step-ca stays on the operator's machine, the one in compose. The test fleet and the AWS drill edge get their certificates there, as locally.
  - The load balancer's own certificate is issued by that step-ca's `servers` provisioner, for `*.<region>.elb.amazonaws.com`, which matches any load balancer's DNS name in the region (and `toxiproxy` and `localhost`, which the drills connect through). Only clients that trust our step-ca root accept it, and those are our own edges. `scripts/aws-tls.sh server-certificate` issues it and imports it into ACM, outside Terraform, so its key never enters Terraform state. It lasts 24 hours, longer than a session. It needs no load balancer to exist first, so a session is one apply (ADR 0013 amendment 4).
  - The trust store is the CA's root and intermediate (`mtls_ca_bundle_file`), and the revocation list is step-ca's CRL converted to PEM (`mtls_crl_file`). Terraform uploads both to a private S3 bucket. `scripts/aws-tls.sh files` writes them from the local step-ca. After a revocation, running it again and applying replaces the CRL in AWS, so a revoked certificate is refused at the load balancer within one apply.
  - The load balancer passes the verified leaf certificate to ingest-api in `X-Amzn-Mtls-Clientcert-Leaf` (URL-encoded PEM). ingest-api runs with `ingest.auth.client-certificate: alb` (6.2): it takes the certificate from that header instead of its own TLS connection, and applies the same known-site and site-URI checks. It skips its own CRL check, since the load balancer has done it and step-ca isn't reachable from AWS. It refuses (`401`) a request with more than one value for any `X-Amzn-Mtls-Clientcert-*` header, or whose `X-Amzn-Mtls-Clientcert-Serial-Number` doesn't match the leaf, so a header a client sends itself can't be passed off as the load balancer's. Its security group admits only the load balancer.
- **No NAT gateway:** tasks run in public subnets with public IPs, and their security groups admit nothing from the internet (the ALB is the only way into ingest-api).
- **Operator access:** ECS Exec on event-processor, used as a port forward to RDS and to the dashboard. No bastion host, no SSH, and no inbound port.
- **Budget:** an AWS Budget of $10/month on resource costs (support fees excluded), emailing at 80% and 100% of actual spend.
- **Extra ingest-api config:** a Secrets Manager secret, `<name>/ingest-extra-config`, passed to ingest-api as `MICRONAUT_APPLICATION_JSON`. Terraform creates it holding the known sites, `{"ingest":{"sites":[<site_ids>]}}`, and ignores later values. The fleet rehearsal adds the simulated sites to that list, then redeploys ingest-api.
- **Read-only drill access:** RDS has IAM database authentication on. Migration V5 creates `drill_reader`, a role that can only `SELECT`, and grants it `rds_iam`. It does this only where `rds_iam` exists, so on RDS and not locally. The drills sign in with a 15-minute token from `aws rds generate-db-auth-token`, so the operator's machine never holds the database password.

**Drills against AWS (`CLOUD=aws`).** `scripts/drill-outage.sh` and `scripts/fleet-rehearsal.sh` also run against this environment. `scripts/lib/cloud.sh` provides the cloud side for both:
- it reads the environment's addresses from Terraform's outputs;
- it opens the ECS Exec port forward to RDS for the run;
- it queries Postgres as `drill_reader`, and reads queue depth from SQS.

The edges stay local, and their Toxiproxy proxy points at the load balancer instead of ingest-api:
- **Outage drill:** it uses `edge-site-a-aws` (from `docker/aws/compose.aws.yml`), a separate Site A edge with its own SQLite volume and its own Site A certificate (`enrol-site-a-aws`), which it presents to the load balancer. Its sequence numbers then start from 1 for each new environment, and the local Site A is left alone. The drill clears that volume when the environment's load balancer has changed since the last run.
- **Fleet:** it presents certificates against AWS as locally. Each scenario uses its own site prefix (`FLEET_PREFIX`), since sites restart their sequence numbers. `FLEET_STATE_DIR` keeps a fleet's certificates and SQLite files, so a later scenario can continue the same sites and their history. Local cleanup is skipped, since the role is read-only and destroy removes the data.

### 7.2 EKS alongside ECS (`enable_eks`)

The same services on Amazon EKS, in the same Terraform as 7.1 and sharing its VPC, queue, database and load balancer (ADR 0015). Off unless `enable_eks`; ECS stays the default and the fallback. Applied and cut over once, on 2026-12-11 (ADR 0015, "Results"); applying needs the owner's approval each time.

- **Cluster:** EKS (`eks_version`), access entries only, API endpoint public but limited to `eks_api_cidrs`. Upgrade policy `STANDARD`, so it never bills extended support.
- **Nodes:** one managed node group, 2 × `t4g.medium` ARM64, in the public subnets with public IPs (no NAT gateway, as 7.1). IMDSv2 with a hop limit of 1, so pods can't use the node's role.
- **Add-ons:** VPC CNI with its network policy agent, kube-proxy, CoreDNS, the Pod Identity agent, and Metrics Server.
- **AWS access:** Pod Identity. `ingest-api` and `event-processor` service accounts get roles with the same policies as their ECS task roles; the load balancer controller gets its own.
- **Traffic:** a second target group on the load balancer for the EKS pods, which the AWS Load Balancer Controller fills through a TargetGroupBinding. The listener splits ingest-api traffic by `ingest_weights` (`{ ecs = 100, eks = 0 }` by default). The edges' `INGEST_URL` doesn't change.
- **Chart (`deploy/helm/site-sync`):** both services, locked down (non-root, read-only root file system, no capabilities, Pod Security `restricted`). ingest-api: probes on `/health`, a rolling update that waits for the load balancer (readiness gate), a 35s `preStop` drain, a PodDisruptionBudget, and a CPU autoscaler (2 to 4 pods). event-processor: one replica, TCP probes, no Service; its dashboard is `kubectl port-forward`. Network policies stand in for the ECS security groups: nothing reaches the processor, ingest-api takes 8080 from the VPC and can't reach Postgres.
- **Config and secrets:** `scripts/eks-bootstrap.sh` writes each service's ConfigMap from Terraform's outputs and its Secret from Secrets Manager (no site tokens: the load balancer checks site certificates, ADR 0013), and installs the load balancer controller and `deploy/k8s/cluster.yaml` (namespace, deployer RBAC). `--secrets-only` refreshes the Secrets after a rotation.
- **Deploys:** `.github/workflows/deploy-eks.yml`, run by hand. It builds and tests, then, after the `aws-test` environment's reviewers approve, assumes the deploy role through GitHub's OIDC provider, pushes ARM64 images tagged with the commit, stops on critical ECR scan findings, runs `helm upgrade` with rollback on failure, and runs `helm test`. It never changes the traffic split.
- **Cutover:** ingest-api by weight (100/0, 90/10, 0/100, with the outage drill at each step); event-processor by replicas, after `scripts/lib/cloud.sh` can reach RDS through `kubectl port-forward` (ADR 0015, rollout steps 2 and 3).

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

**M8. LLM receiving intake.** Design in 6.8, the edge's receipt puller in 6.1, the forwarding routes in 6.2, decisions 9.14 to 9.18. Work through the steps in order, one PR per step. `./gradlew build` and the existing drills must still pass after every step.

- **M8.1 Skeleton and catalog.** `intake-service/` (TypeScript, Node 24 LTS, Fastify, zod, Vitest, Testcontainers), its migrations, the catalog seed, the compose service, the pgvector image, and a CI job running `npm ci && npm test` beside `./gradlew build`.
  *Done when:* CI is green for both, and a nearest-neighbor query on each SKU's own description returns that SKU first.
- **M8.2 Extraction.** `LlmClient` with the Anthropic and fake implementations; structured output; zod validation with one retry.
  *Done when:* tests with the fake cover valid output, invalid then valid, invalid twice (REVIEW), and a timeout (REVIEW).
- **M8.3 Matching and quantity.** Candidates from pgvector, the model's pick and confidence, quantity computed in code.
  *Done when:* tests cover an exact match, an abbreviation, a typo, "2 cases of 12" becoming 24, and a line with no catalog SKU going to REVIEW with no match.
- **M8.4 Review and receipts.** The threshold, the operator review API, the site API, ingest-api's forwarding routes, and the edge's receipt puller.
  *Done when:* tests show (a) the same document twice creates no new receipts; (b) ingest-api drops a client's `X-Site-Id`, and returns `403` for another site's receipts; (c) a receipt pulled twice produces one event; (d) a model outage sends every line to REVIEW; and (e) a new `scripts/drill-intake.sh` passes, using `INTAKE_LLM=fake`. The drill submits a document for Site A, cuts Site A through Toxiproxy, checks its READY receipts wait, restores the link, then checks each receipt was applied once and Site A's local on-hand matches the cloud's. `scripts/drill-outage.sh` still passes.
- **M8.5 Eval suite.** The golden set, runner, report and CI gates below.
  *Done when:* `npm run eval` prints the metrics table, and CI fails a PR that breaks a gate.
- **M8.6 Docs.** A README section with the intake diagram and how to run the drill and the evals; ADRs 0016 to 0020 (0015 is the EKS ADR, PR #34); the latest reports in `intake-service/evals/report-<label>.md`.

- **M8.7 Kotlin intake (6.9, 9.20 to 9.22).** One PR per step; after each, `./gradlew build`, `npm ci && npm test`, and the drills still pass.
  - **M8.7.1 Contract files.** The prompts, schemas and quantity cases move into the files 6.9 lists, the TypeScript service reads them, and the runner gains `--label` and per-label baselines. *Done when:* the TypeScript tests pass, including the schema check, with no change in behavior.
  - **M8.7.2 Skeleton, schema, embeddings.** The module, Flyway's `intake_kt`, the ONNX embedder and the startup seed. *Done when:* a nearest-neighbor query on each SKU's own description returns that SKU first (as in M8.1), and an embedding of a fixed text matches the TypeScript embedder's to within 1e-4 per dimension.
  - **M8.7.3 Extraction, matching, quantity.** The `LlmClient` interface with the Anthropic and fake clients. *Done when:* tests cover what M8.2's and M8.3's do, and every shared quantity case passes.
  - **M8.7.4 APIs, store, compose.** Both APIs, the store, the Dockerfile target and the compose profile. *Done when:* tests cover what M8.4's do for intake-service, and `scripts/drill-intake.sh` passes with `COMPOSE_PROFILES=intake-kotlin`.
  - **M8.7.5 Eval.** A paid run against the Kotlin service (`npm run eval -- --url ... --label kotlin`), its baseline, and the CI job. *Done when:* the report passes the gates and is committed beside the TypeScript one, with the two compared in the PR.
  - **M8.7.6 Docs.** The README's intake section covers both and how to pick one; ADRs for 9.20 to 9.22.

Eval suite (M8.5), in `intake-service/evals/`:

- **Golden set:** about 100 synthetic documents in `golden/`, each with its text and the expected lines (a SKU or no match, and a quantity). An expected line can also give the fields as the document writes them (`fields`: the count, the unit in canonical form, and the pack size or null), which extraction is graded on. Generated lines always have them; hand-written ones may.
  - About 80 come from a seeded generator script. It writes catalog items with abbreviations, typos, reordered words and pack-size phrasings ("12ct", "case/12", "dozen"), and adds freight and tax lines and items that aren't in the catalog.
  - About 20 are hand-written hard cases: near-duplicate SKUs, ambiguous units, a quantity inside the description, a total line that looks like an item.
  - No LLM writes the golden set (9.18).
- **Metrics, per run:**
  - "All lines" means the expected lines plus any extra line intake produced that isn't one of them (freight read as an item, or a header sent to review after a failed extraction). An extra line made READY is a false accept.
  - Extraction: the share of expected lines found, and field accuracy on count, unit and pack size, over the found lines that have `fields`.
  - Match precision: of the automatically READY lines, the share with the right SKU and quantity.
  - Coverage: the share of matchable lines (expected SKU not null) made READY automatically with the right SKU and quantity.
  - Review rate: the share of all lines sent to a person.
  - **False-accept rate:** automatically READY lines with the wrong SKU or quantity, as a share of all lines. This is the headline number.
  - Cost and latency per document. Cost uses the list price of the model that answered; a model missing from the runner's price table shows as unknown.
  - The runner grades over HTTP, through `POST /v1/sites/{siteId}/documents`, so it grades any implementation of the operator API. By default it starts this service itself on its own database; `--url` grades one already running.
  - The service under test runs at threshold 0 on a fresh database. Each line that could be READY then comes back AUTO with its confidence, and the runner applies each threshold to those answers, so the sweep costs one run. The runner refuses a document decided at another threshold, or one the service had processed before (`200`), whose usage and latency wouldn't be this run's.
- **Threshold:** the runner sweeps the threshold from 0.50 to 0.95 and prints the review rate and false-accept rate at each step. Pick the lowest review rate that keeps false accepts under 1%, and commit it as the default `INTAKE_AUTO_ACCEPT_THRESHOLD`.
  - The sweep's pick is a recommendation, not the default. A threshold below the lowest one where the golden set shows a false accept is a guess: zero false accepts in a few hundred lines only says the rate is probably under 1%. So the default stays above that range until the set has cases that show where errors start.
  - First full run (2026-12-10, claude-sonnet-5-5, 80 generated cases): no false accepts at any threshold, so the sweep picked 0.55. The default is 0.90: the review rate drops from 28% (at 0.95) to 17.5% and coverage rises from 83% to 96%. Revisit it once the hand-written cases are in.
  - With the 20 hand-written cases (2026-12-11, 100 cases, 378 lines): still no false accepts at any threshold, for either implementation. The sweep picks 0.80; at 0.90 coverage is 93.7% (TypeScript) and 94.3% (Kotlin), review rate about 17%. The hand-written cases didn't find where errors start either, so by the rule above the default stays 0.90. Harder cases are the way to lower it.
  - With 25 supplier-style hand-written cases added (2026-12-12, 125 cases, 629 lines): still no false accepts. Coverage at 0.90 fell to 70.6% (TypeScript) and 69.7% (Kotlin), review rate about 48%: most of the new matchable lines went to review. The sweep picks 0.60; the default stays 0.90.
- **CI:** runs on ready (not draft) PRs that touch `intake-service/`, and by hand, with `ANTHROPIC_API_KEY` from a GitHub secret (skipped, not failed, when the secret isn't there).
  - One job per implementation (6.9). The TypeScript job runs when a PR touches `intake-service/`; the Kotlin job (`scripts/eval-kotlin.sh`, which starts intake-kotlin at threshold 0 on a fresh pgvector container) when it touches `intake-kotlin/` or that script. A change to the contract (`intake-service/{prompts,seed,contract,evals}/`) or the workflow runs both, and so does a run by hand.
  - It fails if the false-accept rate is above 1%, or if coverage drops more than 3 points below the committed baseline (`baseline-<label>.json`, 6.9).
  - Changing the baseline is a deliberate commit, with the new report in the PR description.
  - Each run uploads its report (the metrics, the model and the prompt version) as a build artifact.
  - The gates use `INTAKE_AUTO_ACCEPT_THRESHOLD` (default 0.90), and the baseline records coverage at that threshold. Until an implementation has a baseline, the coverage gate is skipped and the report says so. `npm run eval -- --update-baseline` writes it.
  - Pull requests from forks get no secrets, so they skip it too. The workflow never uses `pull_request_target`.
  - No nightly or scheduled run: each run costs about $1, and an idle repo should cost nothing. A model change shows up on the next intake PR, or in a run started by hand.

Phase 2: applying the Terraform (7.1) and running the drills against it (done, docs/scale-test.md); the EKS cutover (7.2, ADR 0015 steps 2 and 3; done 2026-12-11); short-lived per-site client certificates over mutual TLS instead of bearer tokens (done, ADR 0013, which explains why not IAM Roles Anywhere); sending alerts to people (Microsoft Teams, 6.5 and ADR 0025; the AWS secret wiring is not yet done). (The dashboard was planned here as React/TypeScript; it's now the static page in 6.6, see 9.11. OpenTelemetry tracing, also planned here, is now 6.7.)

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

### 9.7 Heartbeats go through the queue

The heartbeat takes the same path as events (ingest-api, SQS, event-processor) rather than ingest-api writing to Postgres. ingest-api stays stateless, and only the processor writes to Postgres. **Cost:** a heartbeat is late by however far the processor is behind, so a stalled processor makes every site look offline. That's acceptable: a stalled processor is an outage worth an alert too.

### 9.8 Alerts are evaluated in the processor and kept in Postgres

Three SQL checks on a timer, with state in an `alert` table and an advisory lock, rather than a separate alerting service. Alerts fire once and resolve once, survive restarts, and don't repeat across processors. **Cost:** nothing alerts on the processor itself being down. That needs a check from outside, which comes with a real alerting service in Phase 2.

### 9.9 Per-site rate limit, counted in events

A token bucket per site in each ingest-api instance, rather than a shared limiter (Redis, or an API gateway's usage plans). Counting events rather than requests means a 500-event batch costs 500 times a single scan, which is what it costs downstream. **Cost:** with N instances, a site can send N times its limit. A global limit across the fleet belongs in front of ingest-api (an API gateway or load balancer), which comes with the AWS deployment.

### 9.10 Device keys at the edge, checked locally

Each scanner sends its own key to the edge-agent, which checks it against its own list, rather than mutual TLS or asking the cloud. It works offline, scanners can send a header easily, and every scan records its device. **Cost:** keys are long-lived shared secrets in the agent's config, and rotating one means restarting the agent with the new list. Mutual TLS would avoid shared secrets, but it needs certificates issued to every scanner, which comes with fleet management.

### 9.11 A static dashboard served by the processor

One HTML page with plain JavaScript, served by event-processor next to a JSON endpoint over the reporting views, rather than a React/TypeScript app or Grafana. It adds no toolchain (no Node, no npm, no frontend build in Gradle) and no container, and the status rules live in Kotlin where they're tested. **Cost:** no components, routing, or charts. If the page grows past a few tables, move to a real frontend; the JSON endpoint stays.

### 9.12 One trace per scan, with the batch as a link

A scan's trace starts at the edge's `POST /scans` and is carried in the event itself (`traceparent`), through the outbox and the batch, to ingest-api. There each event gets its own producer span, and the context continues in an SQS message attribute to the processor. The batch request is a link, not a parent. The alternative, one trace per batch, would put up to 500 scans in one trace, and following one scan would mean searching for it. **Cost:** a field in the event contract that only exists for tracing, and a producer span per event at ingest, which is up to 500 spans per batch. A deployment should sample.

### 9.13 The cheapest AWS test environment

No NAT gateway (tasks get public IPs, with security groups that admit nothing), single-AZ RDS at the smallest class, ARM64 Fargate at the smallest size, and the load balancer's certificate from our own step-ca rather than a domain and ACM-issued one. About $50/month left up, and a few dollars for an apply, test, and destroy. **Cost:** not production. One AZ for the database, tasks with public IPs, and step-ca on the operator's machine.

### 9.14 The LLM proposes; the site records

intake-service could publish events itself, but sites assign `siteSeq` and are the source of truth (9.2, 9.3). So it makes receipts, and the edge pulls them and applies them as ordinary scans. The gapless sequence, the outbox, dedupe and the drills all hold unchanged. **Cost:** a receipt waits until its site is online to pull it.

### 9.15 Receipts go through ingest-api

Sites already prove who they are to ingest-api with their certificates (9.10, ADR 0013). Rather than repeat the certificate, CRL and site-URI checks in TypeScript, ingest-api forwards the two receipt routes with the authenticated site in `X-Site-Id`, as the load balancer passes the client certificate to ingest-api in AWS (7.1). **Cost:** ingest-api gains two forwarding routes, and intake-service's site API must be reachable from ingest-api alone.

### 9.16 Set the threshold by false accepts, not accuracy

A wrong quantity made READY automatically changes inventory without anyone noticing; a line sent to review costs a person a few seconds. So the false-accept rate sets the threshold, and the review rate is what gives. **Cost:** more human review than a threshold tuned for overall accuracy.

### 9.17 Arithmetic and IDs in code, not in the model

The model reads text. Code does the math, builds the IDs and validates the output. Models make plausible-looking arithmetic slips, and IDs must be deterministic for retries to be safe. **Cost:** more parsing code for units and pack sizes.

### 9.18 A golden set the model didn't write

A seeded generator script plus hand-written hard cases. Test data written by a model tends to share that model's blind spots. **Cost:** less natural variety in phrasing; the hand-written cases make up some of it.

### 9.19 EKS alongside ECS, with a weighted cutover

The EKS services share 7.1's load balancer through their own target group, and the listener splits ingest-api traffic by weight. Moving to EKS, and back, is one apply, with no DNS change at the edges, and ECS stays as the fallback. event-processor moves by replica count, which is safe because two processors on one queue already are (9.1, 9.4, 6.5). **Cost:** about $0.17/hour more while EKS is up; a public Kubernetes API endpoint, guarded by IAM, so the deploy workflow's runners can reach it; and Kubernetes Secrets that must be refreshed when their sources rotate.

### 9.20 Two intake implementations behind one contract

intake-service exists in TypeScript and in Kotlin, and a deployment picks one. A team runs what its people can support: a Node shop and a JVM shop shouldn't each have to adopt the other's runtime to use the feature. What keeps them the same product is the contract (6.9): one API, one copy of the prompts and schemas, one catalog, shared fixtures and parsing cases, and one eval that grades both over HTTP. "Is the Kotlin port as good?" is then a number, not an opinion. **Cost:** every behavior change lands twice, and the two can drift wherever the contract doesn't reach (timeouts, logging, error text). If one implementation stops being deployed, delete it rather than let it rot.

### 9.21 Each implementation owns its schema

The Kotlin service migrates its own schema, `intake_kt`, with Flyway, rather than sharing `intake` with the TypeScript service. Two migration tools can't safely share one schema's history, and giving one tool to both would couple their releases. Each is then deployable alone. **Cost:** switching a running deployment means letting READY receipts drain first, and the old schema's history stays behind; the table layout is kept the same by this spec, not by shared migration files.

### 9.22 ONNX Runtime and a tokenizer, not an embedding framework

The Kotlin service runs all-MiniLM-L6-v2 with ONNX Runtime and DJL's tokenizer, and does mean pooling and normalization itself, rather than using a framework's embedding module (LangChain4j). It's about 40 lines, two libraries instead of a framework, and nothing about how a line becomes a vector is hidden. A test compares its output with the TypeScript embedder's. **Cost:** we own the pooling code and the model download, and a model change means changing both.

### 9.23 Notifications written with the alert, sent from a table

The check writes an `alert_notification` row in the same transaction that fires or resolves the alert, and a notifier sends the rows, rather than posting to Teams from inside the check. A slow or down Teams never holds the advisory lock or delays the next check, a crash can't lose a message, and several processors don't post twice (`SKIP LOCKED`). **Cost:** at-least-once delivery (a crash between Teams' answer and the commit sends a message again), a few seconds of delay, and one more table. See ADR 0025.

## 10. Out of scope

- Real scanner hardware (the `POST /scans` endpoint stands in for it)
- Multi-tenancy
- Edge fleet management and rollouts, including handing out and rotating device keys
- A production cloud deployment. 7.1 and 7.2 are test environments only.
- For intake (M8): PDFs, scanned images and OCR (it takes text only); fine-tuning; documents not in English
