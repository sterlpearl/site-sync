# ADR 0005: Transactional outbox at the edge

- **Status:** Accepted (amended 2026-11-17: crash durability; amended 2026-11-18: edge store moved to SQLite)
- **Date:** 2026-11-15
- **Spec:** section 9.5

## Context

A scan has to do two things: update the site's local on-hand (so the site keeps working offline) and get the event to the cloud (eventually, with none lost). If those are separate steps, a crash or an outage between them leaves the site's count changed with no event on its way, and the cloud drifts out of step forever.

## Decision

`POST /scans` does everything in one local transaction, in a database file that survives restarts (SQLite since 2026-11-18; see the second amendment):

1. claim the next `siteSeq` from `site_sequence`;
2. update `local_inventory`;
3. write the event to `outbox` with `sent_at` null.

Either all three happen or none do. Sending is a separate concern: the sync worker reads unsent outbox rows in `siteSeq` order, posts them in batches of up to 100, and sets `sent_at` only after ingest-api answers `202`. Anything else leaves them unsent to retry ([ADR 0006](0006-backoff-with-full-jitter-and-startup-delay.md)). Resending is always safe because the cloud dedupes on `eventId` ([ADR 0001](0001-standard-sqs-queue-not-fifo.md)).

## Amendment (2026-11-17): an acknowledged scan must survive a crash

A transaction being all-or-nothing isn't enough: a scan the site was told is recorded must still be there after a crash. `scripts/drill-crash.sh` tests this by force-killing Site A's agent (SIGKILL) 20 times while scanning, then checking that every acknowledged scan reached the cloud and no `siteSeq` was handed out twice.

When a scan is lost, the damage goes past that one scan. The site's sequence rolls back too, so after the restart it hands the same `siteSeq` to a new scan. If the sync worker had already sent the lost scan, the cloud rejects the new one as a reused sequence number, and Site A's local and cloud counts can differ.

| H2 settings | Acknowledged | Lost |
|---|---|---|
| Default (`WRITE_DELAY` 500 ms) | 11,682 | 1,727 |
| `WRITE_DELAY=0`, 4 scanners | 12,454 | 16 |
| `WRITE_DELAY=0`, 1 scanner | 3,652 | 69 |
| `WRITE_DELAY=0;REUSE_SPACE=FALSE`, 4 then 1 scanner | 15,671 | 0 |

**Decision:** set `WRITE_DELAY=0`, so each commit is written to the file before `POST /scans` returns. That removes about 99% of the loss.

**Known issue:** the remaining loss. What we know:

- Plain H2 with the same transaction shape and `WRITE_DELAY=0` lost nothing, on the Mac (about 974,000 commits, 40 kills) and in Docker on JDK 25 (270,000 commits, 10 kills). So did our edge jar run directly on the Mac (15 kills). Only our edge agent running on Linux in Docker loses scans. The sync worker, parallel scans, compose's restart behaviour, and CPU count are ruled out.
- Turning off H2's reuse of free space in the file (`REUSE_SPACE=FALSE`) removed the loss in every run. That points at crash recovery missing commits written into reused space, but the exact mechanism isn't proven.
- `REUSE_SPACE=FALSE` isn't usable here: H2 then never reclaims space while running. Site A's file reached 348 MB after about 15,700 scans (about 22 KB per scan, against 49 MB for 16,000 with reuse on), and only closing the database can shrink it.

The fix is a different embedded store at the edge, chosen for documented crash durability (see the next amendment).

## Amendment (2026-11-18): the edge store is SQLite

The edge store is now SQLite, through Micronaut Data's `SQLITE` dialect and `micronaut-jdbc-sqlite`. It runs in WAL mode with `synchronous=FULL`: SQLite documents that a transaction committed in that mode is durable, because the log is synced to disk before the commit returns. `busy_timeout` makes a scan wait for SQLite's single write lock instead of failing, and that lock is what serializes scans now ([ADR 0002](0002-per-site-sequence-numbers-not-timestamps.md)).

The same drill against the same Docker stack, 20 kills per run:

| SQLite settings | Runs | Acknowledged | Lost | Reused `siteSeq` |
|---|---|---|---|---|
| WAL, `synchronous=FULL`, 4 scanners | 3 | 37,290 | 0 | 0 |
| WAL, `synchronous=FULL`, 1 scanner | 3 | 9,925 | 0 | 0 |

The cloud had no gap after any run, and Site A's local on-hand matched the cloud's for every SKU. Throughput was about the same as H2 with `WRITE_DELAY=0` (around 12,000 scans per 4-scanner run). The file held about 47,000 scans in 17 MB plus a 4 MB write-ahead log, against H2's 49 MB for 16,000.

Upgrading a site that ran H2 isn't supported: the new store starts `siteSeq` at 1, and the cloud rejects numbers it has already seen for that site. No site runs this in production yet, so the local stack is simply wiped (`docker compose down -v`).

## Consequences

- **Cost:** the outbox grows during long outages and keeps sent rows afterwards. Sent rows older than 7 days are pruned (`edge.sync.retention`, checked hourly); unsent rows are never deleted, however old.
- An event recorded locally can't be lost before it's sent, and an event can't be sent without being recorded locally.
- `GET /sync/status` shows the unsent count, so a backlog is visible at the site.
- **Cost of `synchronous=FULL`:** one disk sync per scan. That's well within a single site's scan rate.
- **Power cuts:** the crash drill kills the process, and data already handed to the operating system survives that. A power cut also loses what the OS hadn't written to disk. `scripts/drill-powercut.sh` now tests that (see the third amendment). **Still not covered:** disks that acknowledge a sync before the data is safe. Only real hardware can test that.
- Verified by `ScanApiTest` (the outbox row matches the returned event, unsent), `OutboxSyncTest` (pruning keeps recent and unsent rows), and `SyncEndToEndTest`, where 250 scans pile up in the outbox while the link is cut and drain once it's restored, and by `scripts/drill-crash.sh` (see the amendments).

## Amendment 3 (2026-11-19): power cuts

`scripts/drill-powercut.sh` (issue #11) runs one edge-agent with its data directory on [LazyFS](https://github.com/dsrhaslab/lazyfs) 0.3.1. LazyFS is a FUSE file system that keeps writes in its own cache until they're fsynced and drops them on command. Each round scans with 4 scanners for 2–5 seconds, then cuts the power: SIGKILL, then `lazyfs::clear-cache`. Then it restarts the edge on what's left. Sync is off, so the cloud isn't involved.

The drill first runs a **control** with `synchronous=OFF`, where SQLite doesn't fsync commits. That must lose scans, or the drill can't detect anything. It does: after the second cut, a new scan got `siteSeq` 1 again. Hundreds of acknowledged `siteSeq`s had been handed out twice, and every SKU had less on hand than its acknowledged scans.

With the edge's own settings (WAL + `synchronous=FULL`):

| Run | Power cuts | Acknowledged scans | Lost | Next `siteSeq` / outbox rows |
|---|---|---|---|---|
| trial | 3 | 1,875 | 0 | 1,876 / 1,876 |
| full | 10 | 6,521 | 0 | 6,522 / 6,522 |

**Result:** every acknowledged scan survived every power cut, and the sequence stayed gapless. `synchronous=FULL` is what makes this hold: the control shows the same workload losing everything without it.

This covers the operating system losing its cache. It doesn't cover a disk or controller that says a write is synced when it isn't. That needs real hardware, or a hardware fault injector.
