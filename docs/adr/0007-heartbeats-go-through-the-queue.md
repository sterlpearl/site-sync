# ADR 0007: Heartbeats go through the queue

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** sections 6.1–6.4 and 9.7

## Context

`last_event_at` only moves when a site sends a new event. A site where nothing is being scanned looks exactly like a site that's offline, so a freshness alert would fire for every quiet site. The edge needs to say "I'm up" on its own, and the cloud has to store that somewhere a freshness check can read it.

There are two ways for a heartbeat to reach Postgres:

1. ingest-api writes it straight to Postgres.
2. ingest-api puts it on the SQS queue like an event, and event-processor writes it.

## Decision

Option 2. The edge `POST`s a `Heartbeat` to `/v1/sites/{siteId}/heartbeat` every 60 seconds, with the same token as its batches. ingest-api stamps it with its own clock (`receivedAt`), because site clocks drift ([ADR 0002](0002-per-site-sequence-numbers-not-timestamps.md)). It then publishes one message with the attribute `kind=heartbeat`. Event messages now carry `kind=event`, and a message without `kind` is still treated as an event, so messages already on the queue keep working.

The processor upserts `site_sync_state.last_heartbeat_at` and `edge_highest_seq`, the highest `siteSeq` the site says it has handed out. Both only move forward (`GREATEST`), because SQS can deliver late, out of order, or twice ([ADR 0001](0001-standard-sqs-queue-not-fifo.md)). The heartbeat touches only the sync-state row, so it can't deadlock with event transactions, which lock the level row before the sync-state row.

The heartbeat carries `highestSiteSeq` because it costs nothing, and it lets `v_site_freshness` show `not_yet_received`: events the site has recorded that the cloud hasn't seen yet. That's a backlog at the edge, which is a different problem from `gap`, which counts events missing inside the cloud pipeline.

On the edge the heartbeat runs in its own coroutine, apart from the sync loop, so a long backlog drain or a backoff can't hold it up. A failed heartbeat is only logged. There's no retry and no backoff, because the next heartbeat replaces it, and once a minute per site is far below anything that needs spreading out ([ADR 0006](0006-backoff-with-full-jitter-and-startup-delay.md)). It does wait for the same random startup delay as the sync worker.

## Consequences

- ingest-api stays stateless, and only event-processor writes to Postgres. One connection pool and one place that owns the schema.
- What `v_site_freshness` now shows for each kind of site:
  - idle: recent `last_heartbeat_at`, old `last_event_at`;
  - offline: both old;
  - backlog at the edge: `not_yet_received > 0`;
  - events lost in the cloud pipeline: `gap > 0`.
- A site appears in `v_site_freshness` from its first heartbeat, before it has scanned anything.
- **Cost:** a heartbeat is late by however far behind the processor is, so a stalled processor makes every site look offline at once. That's acceptable, because a stalled processor deserves an alert too, and "every site at once" points at the cloud, not the sites.
- **Cost:** one SQS message per site per minute. At 1,000 sites that's about 1.4 million messages a day, well inside SQS's free tier.
- Verified by:
  - `IngestApiTest`: auth, validation, the `kind` attribute, and `receivedAt` from the server's clock;
  - `EventProcessorTest`: a site visible before its first event, late and duplicate heartbeats that don't move anything back, and an unknown `kind` going to the DLQ;
  - `SyncEndToEndTest`: through Toxiproxy, an idle site keeps a fresh heartbeat, and a cut-off site's heartbeat stops.
