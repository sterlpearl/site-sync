# ADR 0005: Transactional outbox at the edge

- **Status:** Accepted (amended 2026-11-17: crash durability; a known issue remains)
- **Date:** 2026-11-15
- **Spec:** section 9.5

## Context

A scan has to do two things: update the site's local on-hand (so the site keeps working offline) and get the event to the cloud (eventually, with none lost). If those are separate steps, a crash or an outage between them leaves the site's count changed with no event on its way, and the cloud drifts out of step forever.

## Decision

`POST /scans` does everything in one local H2 transaction (H2 in file mode, so it survives restarts):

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

The fix is a different embedded store at the edge, chosen for documented crash durability. That's planned, not built.

## Consequences

- **Cost:** the outbox grows during long outages and keeps sent rows afterwards. Sent rows older than 7 days are pruned (`edge.sync.retention`, checked hourly); unsent rows are never deleted, however old.
- An event recorded locally can't be lost before it's sent, and an event can't be sent without being recorded locally.
- `GET /sync/status` shows the unsent count, so a backlog is visible at the site.
- **Cost of `WRITE_DELAY=0`:** one file write per scan. That's well within a single site's scan rate.
- **Known issue:** a crash can still lose a few acknowledged scans (see the amendment), and `scripts/drill-crash.sh` fails until the edge store is replaced.
- **Not covered:** a power cut to the whole machine. The drill kills the process, and data already handed to the operating system survives that. Whether the operating system has flushed it to disk when the power goes is a further step the drill doesn't test.
- Verified by `ScanApiTest` (the outbox row matches the returned event, unsent), `OutboxSyncTest` (pruning keeps recent and unsent rows), and `SyncEndToEndTest`, where 250 scans pile up in the outbox while the link is cut and drain once it's restored, and by `scripts/drill-crash.sh` (see the amendment).
