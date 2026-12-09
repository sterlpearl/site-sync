# ADR 0002: Per-site sequence numbers, not timestamps

- **Status:** Accepted
- **Date:** 2026-11-15
- **Spec:** section 9.2

## Context

The cloud has to put each site's events in order: a `COUNTED` event overrides everything before it, so "before" must be well defined. Each event has an `occurredAt` from the site's clock, but site clocks drift and get reset, so two events can carry timestamps in the wrong order, or the same one.

The cloud also needs to know when it's missing events, for example while a site is still draining a backlog after an outage.

## Why you'd care

Store clocks are often wrong. If HQ put events in order by time, a stock count taken after a sale could be treated as coming before it, because one clock was off. HQ would then show the wrong stock for that item until the next count, and nobody would know why. Numbering each store's scans 1, 2, 3… keeps them in the order the store actually did them, whatever its clock says.

The numbers also show what's missing. HQ can say "Site A has sent up to scan 1,200 and is 40 behind", rather than quietly showing stale stock.

## Decision

Every event carries `siteSeq`: a per-site, gapless sequence starting at 1, assigned by the edge.

- At the edge, `site_sequence` holds one row with the next number. `POST /scans` increments it in the same local transaction as the on-hand update and the outbox write. The transaction holds the database's write lock (SQLite has one per database), which serializes scans, and if anything in the transaction fails, the increment rolls back with it, so no number is skipped.
- The cloud orders by `siteSeq` only. `occurredAt` is stored for display and never used for ordering.
- `UNIQUE (site_id, site_seq)` in `inventory_event` catches a site that reuses a number with a different event; that message is dead-lettered.
- `site_sync_state.complete_through_seq` advances across every contiguous sequence number, and `v_site_freshness` shows it next to the highest number received. A gap above zero means events are missing.
- `eventId` is a UUIDv7, so IDs also sort roughly by time, but nothing depends on that.

## Consequences

- **Cost:** scans at one site run one at a time, because each holds the write lock until it commits. That's fine at one site's scan rate.
- Missing events are visible, not silent: a gap in `v_site_freshness` points at exactly which site is behind and by how much.
- Verified by `ConcurrentScanTest`: 800 scans from 16 threads get exactly the next 800 numbers, the whole outbox is gapless from 1, and on-hand equals a replay of the outbox in `siteSeq` order. `EventProcessorTest` checks that `complete_through_seq` stops at a gap and catches up when it's filled.
