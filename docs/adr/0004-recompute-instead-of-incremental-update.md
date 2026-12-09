# ADR 0004: Recompute instead of incremental update

- **Status:** Accepted (amended 2026-11-15: row locks for concurrent pollers)
- **Date:** 2026-11-15
- **Spec:** section 9.4

## Context

The processor keeps `inventory_level` (on-hand per site and SKU) current as events arrive. The obvious approach is incremental: add or subtract each event's quantity as it comes in. That breaks here:

- Events arrive out of order. A `COUNTED` that arrives after a later `SOLD` would wipe the sale out.
- Events arrive more than once. Applying a duplicate would double-count it unless every update is perfectly guarded.

## Why you'd care

Late and repeated events are normal here: stores go offline, then resend. If HQ just added and subtracted each event as it arrived, a stock count that arrived late could wipe out a sale made after it, and a resent delivery could be added twice. HQ's numbers would drift away from what's on the shelf, with no way to see why. Recomputing from the store's own history means HQ's number for an item is always what that history says, whatever order the events came in.

The amendment matters for the same reason. Without the row lock, two events for the same item processed at the same moment could lose one: in the test, HQ showed 8 on hand where the store had 13.

## Decision

After each new event, recompute that one `(site_id, sku)` from the stored events (SPEC 6.4):

1. Find the `COUNTED` event with the highest `site_seq`, or start from 0 if there is none.
2. `on_hand` = that count + the sum of `RECEIVED` − the sum of `SOLD` for every event with a higher `site_seq`.
3. `as_of_seq` = the highest `site_seq` included.

Duplicates don't insert, so they don't trigger a recompute. The answer depends only on which events exist, not on the order they arrived.

**Amendment: concurrent pollers need a row lock.** The original wording said the recompute "needs no locking tricks". That holds for one transaction at a time, but the processor runs several pollers (2 by default). Two transactions for the same SKU at the same moment each recompute without seeing the other's uncommitted event, and the second write drops the first event. So each transaction:

1. inserts the event (`ON CONFLICT (event_id) DO NOTHING`);
2. locks the `(site_id, sku)` row in `inventory_level` (creating it if needed), then recomputes;
3. locks the site's `site_sync_state` row, then advances `complete_through_seq`.

A transaction that overlaps another for the same SKU waits for it, and its recompute then sees that event. The locks are always taken in the same order, so pollers can't deadlock.

## Consequences

- **Cost:** one extra query per event, and transactions for the same SKU at the same site run one at a time. At proof-of-concept scale that's negligible.
- **At larger scale:** keep the recompute, but partition `inventory_event` by month. Postgres requires unique constraints on a partitioned table to include the partition key, so `event_id` dedupe would move to a separate receipt table.
- Verified by `EventProcessorTest`: shuffled and ordered batches give identical levels; and a deterministic test holds one transaction open while a second, for the same SKU, waits on its lock. That test fails against a lock-free upsert (on-hand 8 instead of 13: one event lost) and passes with the locks.
