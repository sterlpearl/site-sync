# ADR 0009: Per-site rate limit, counted in events

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** sections 6.2 and 9.9

## Context

ingest-api had no limit of its own. Protecting the fleet relied on every edge following its backoff ([ADR 0006](0006-backoff-with-full-jitter-and-startup-delay.md)), so a misbehaving client, or a bug in the backoff, could flood it and everything behind it (SQS, the processor, Postgres).

## Decision

Each ingest-api instance keeps a **token bucket per site** (keyed by the token's site, after authentication), counted in **events**:

- The bucket refills at `ingest.rate-limit.events-per-second` (default 100) and holds up to `ingest.rate-limit.burst` (default 2000). Startup fails if the burst is under one full batch (500), because otherwise a valid batch could never be accepted.
- A batch costs its event count and a heartbeat costs 1. Downstream work grows with events, not requests: a 500-event batch is 500 SQS messages and 500 Postgres transactions.
- Over the limit, the response is `429` with `Retry-After` set to the whole seconds until the request would fit. The edge already waits that long plus jitter ([ADR 0006](0006-backoff-with-full-jitter-and-startup-delay.md), amended). A refused request costs no tokens.
- The check runs after validation, so a malformed batch still gets `400`, and before publishing, so nothing is published for a refused batch.

The defaults leave a lot of headroom over one site's real scan rate. Where the limit actually matters is the backlog drain after an outage, when a site sends back-to-back batches of 100. At 100 events a second, a two-hour backlog of 20,000 scans drains in a little over three minutes.

### Alternatives considered

- **Counting requests:** cheap, but it treats a 1-event batch and a 500-event batch the same.
- **A shared limiter (Redis), or an API gateway's per-key usage plans:** these give one limit across every instance, but they add a service locally. A gateway is the right place for a fleet-wide limit once ingest-api runs on AWS (#8).
- **A global limit inside ingest-api:** one site could use it all up and starve the rest. A per-site limit already stops that one-site flood, which is the problem in the issue.

## Consequences

- One site going over its limit doesn't affect any other site.
- **Cost:** the buckets live in each instance's memory. With N instances behind a load balancer a site can send up to N times its limit, and a restart refills every bucket. That's fine against a runaway client, but it isn't an exact quota.
- Compose raises the limit to 2,000 events a second, because the drill scripts scan far faster than a real site.
- Verified by:
  - `TokenBucketsTest`: burst, exact wait times, refused requests costing nothing, refill capped at the capacity, separate keys;
  - `IngestRateLimitTest`: Site A over its limit gets `429` with `Retry-After: 2` while Site B is accepted, and waiting out the `Retry-After` is enough.
