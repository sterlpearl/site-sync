# ADR 0006: Backoff with full jitter and a startup delay

- **Status:** Accepted
- **Date:** 2026-11-15
- **Spec:** section 9.6

## Context

When a region loses connectivity, every site in it goes offline together and comes back together. If every edge retries on the same schedule, ingest-api sees the whole fleet in synchronized waves: a spike, silence, a bigger spike. The same happens when many sites restart at once, for example after a power cut.

## Decision

The edge's sync worker retries with exponential backoff and **full jitter**: after the n-th consecutive failure it waits a uniformly random time in

```
[0, min(cap, base × 2^(n−1))]     base 1s, cap 60s
```

so the ceiling runs 1s, 2s, 4s … 32s, then stays at 60s. The backoff resets on the first success. After a full batch the worker sends the next one straight away, so a backlog drains quickly once the link is back.

On startup the worker also waits a random 0–10s before its first sync, so sites that restart together don't sync in lockstep.

All of these are configuration (`edge.sync.backoff-base`, `backoff-cap`, `startup-delay-max` in `application.yml`), not code.

## Consequences

- **Cost:** slower recovery for any one site, by up to the 60s cap: a site that just reconnected may wait out its current backoff before trying again.
- Retries from many sites spread across the whole window instead of arriving together, so ingest-api isn't hit in waves.
- `GET /sync/status` reports `currentBackoffMillis` (0 when healthy).
- Verified by `BackoffTest` (the ceilings, no overflow after thousands of failures, delays spread across the whole range with a mean near the middle, and the startup delay bounds), and by `SyncEndToEndTest`, whose logs show the jittered retries while the link is cut.
