# ADR 0006: Backoff with full jitter and a startup delay

- **Status:** Accepted (amended 2026-11-19: Retry-After hints)
- **Date:** 2026-11-15
- **Spec:** section 9.6

## Context

When a region loses connectivity, every site in it goes offline together and comes back together. If every edge retries on the same schedule, ingest-api sees the whole fleet in synchronized waves: a spike, silence, a bigger spike. The same happens when many sites restart at once, for example after a power cut.

## Why you'd care

When a regional outage ends (a storm, an internet provider's fault), every store in the region reconnects at once. If they all retried on the same schedule, HQ's intake would be hit in waves and could be overloaded, so every store would take longer to catch up, and HQ would show stale stock for longer. Spreading the retries out lets the backlog flow in steadily. The price is that one store may wait up to a minute longer to start catching up, which nobody would notice.

The amendment helps the same way: when HQ knows it's struggling, it tells stores how long to wait, instead of letting them keep knocking.

## Decision

The edge's sync worker retries with exponential backoff and **full jitter**: after the n-th consecutive failure it waits a uniformly random time in

```
[0, min(cap, base × 2^(n−1))]     base 1s, cap 60s
```

so the ceiling runs 1s, 2s, 4s … 32s, then stays at 60s. The backoff resets on the first success. After a full batch the worker sends the next one straight away, so a backlog drains quickly once the link is back.

On startup the worker also waits a random 0–10s before its first sync, so sites that restart together don't sync in lockstep.

All of these are configuration (`edge.sync.backoff-base`, `backoff-cap`, `startup-delay-max` in `application.yml`), not code.

## Amendment (2026-11-19): the cloud can say how long to wait

A site's own backoff knows nothing about why the cloud failed. When ingest-api can't reach SQS, it knows better than the edge that the next few seconds are pointless. So:

- ingest-api's `503` now carries `Retry-After: <seconds>` (`ingest.retry-after`, default 10s). A `429` from rate limiting will do the same.
- After a `503` or `429` with a readable `Retry-After` (seconds or an HTTP date), the edge waits the hint **plus** its usual jittered delay. It waits at least as long as the cloud asked, and the jitter still spreads sites out. Waiting exactly the hint would bring every site back at the same instant, which is the wave this ADR exists to prevent.
- A hint longer than `edge.sync.retry-after-max` (default 5m) is capped, so a bad header can't stall a site for hours. An unreadable hint is ignored, and the plain backoff applies.

Heartbeats don't use the hint. They're sent on a fixed interval and never retried ([ADR 0007](0007-heartbeats-go-through-the-queue.md)).

## Consequences

- **Cost:** slower recovery for any one site, by up to the 60s cap: a site that just reconnected may wait out its current backoff before trying again.
- Retries from many sites spread across the whole window instead of arriving together, so ingest-api isn't hit in waves.
- `GET /sync/status` reports `currentBackoffMillis` (0 when healthy).
- Verified by `RetryAfterSyncTest` (a fake ingest-api answers 503, 429, 503 with `Retry-After: 1`; every gap between attempts is at least 1s and at most 1s plus the jitter cap, and the gaps differ), by `IngestApiTest` (the header on 503), and by `BackoffTest` (hint plus jitter stays in range and is spread out; `Retry-After` parsing; the ceilings, no overflow after thousands of failures, delays spread across the whole range with a mean near the middle, and the startup delay bounds), and by `SyncEndToEndTest`, whose logs show the jittered retries while the link is cut.
