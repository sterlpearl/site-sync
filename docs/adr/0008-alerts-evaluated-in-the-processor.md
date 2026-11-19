# ADR 0008: Alerts are evaluated in the processor and kept in Postgres

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** section 6.5

## Context

`v_site_freshness` and the DLQ show when something's wrong, but only to someone who looks. A site that's offline, a gap that doesn't fill, or a dead-lettered event should raise an alert on its own. The alert rules have to:

- tell an idle site from an offline one (now possible with heartbeats, [ADR 0007](0007-heartbeats-go-through-the-queue.md));
- not alert on a gap that fills itself, because SQS delivers out of order ([ADR 0001](0001-standard-sqs-queue-not-fifo.md)), so a short gap is normal;
- fire once, not on every check, and say when the problem is over;
- work with several processors running.

## Decision

An alert monitor inside event-processor checks three conditions every 30 seconds: `SITE_OFFLINE`, `SITE_GAP` (after it has held for 5 minutes), and `DLQ_NOT_EMPTY`. State lives in an `alert` table:
- **pending:** the condition has been seen, but hasn't held long enough to fire;
- **fired:** logged at WARN as `ALERT FIRING`;
- **resolved:** the condition cleared after firing, logged as `ALERT RESOLVED`.

A pending alert whose condition clears is deleted, because it never fired. A partial unique index allows one open alert per kind and site. Each check is one transaction that starts with `pg_try_advisory_xact_lock`, so with several processors one evaluates and the others skip that round. If SQS can't be read, the DLQ alert is left as it was rather than resolved.

`v_active_alerts` lists what's firing now. For now the outputs are that view and the log line. Sending alerts to people (email, chat, paging) is Phase 2.

### Alternatives considered

- **A separate alerting service** (Prometheus Alertmanager, CloudWatch alarms): this is the right home in production. It's another moving part locally, though, and CloudWatch alarms need the AWS deployment (#8). The rules here are three SQL queries, which can move into that service later.
- **Alert state in memory:** simpler, but every processor would alert separately, and a restart would forget what had already fired.

## Consequences

- An alert fires once and resolves once, and fired-then-resolved rows stay as history.
- `alerts.offline-after` has to be longer than the edge's heartbeat interval, or healthy sites flap.
- A stalled processor stops alert checks too, so nothing alerts on the processor itself being down. That needs a check from outside (Phase 2).
- The thresholds are in `application.yml` and can be changed per environment. Compose uses short ones so the drill finishes in minutes.
- Verified by `AlertMonitorTest`:
  - a gap is pending, then fires once, then resolves;
  - a brief gap leaves no trace;
  - an offline site fires, and an idle site doesn't;
  - the DLQ alert fires and resolves.

  Also verified by `scripts/drill-alerts.sh`, which makes each alert fire and resolve on the running stack.
