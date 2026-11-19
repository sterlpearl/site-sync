# ADR 0011: A static dashboard served by the processor

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** section 6.6 (replaces the React/TypeScript dashboard planned for Phase 2)

## Context

The views (`v_site_freshness`, `v_active_alerts`, `v_on_hand_by_sku`) answer "is every site OK?", but only for someone who opens `psql`. Issue #2 asks for something people can look at. The spec planned a small React/TypeScript app.

What the page needs is small: three tables, refreshed every few seconds. The data is already in Postgres, and event-processor already connects to it and runs an HTTP server.

## Decision

event-processor serves:
- `GET /api/dashboard`: one JSON document with the sites, firing alerts, and on-hand by SKU, read in one read-only transaction.
- `GET /dashboard`: one HTML file with plain JavaScript that fetches the JSON every 5 seconds. No build step, and nothing loaded from other hosts.

Each site's status (`OFFLINE`, `GAP`, `BACKLOG`, `IDLE`, `OK`, first match wins) is worked out in Kotlin, not in the page. `OFFLINE` uses `alerts.offline-after`, the same threshold as the `SITE_OFFLINE` alert, so the page and the alerts agree. The rules are unit-tested.

There's no login. Compose publishes the port on `127.0.0.1` only, and a deployment must not route it to the internet.

### Alternatives considered

- **React + TypeScript + Vite** (the original plan): the usual choice for a growing UI, but here it means Node, npm, a lockfile, and a frontend build wired into Gradle, all for three tables.
- **Grafana in compose** with a Postgres data source and a provisioned dashboard: no app code, and charts for free. But it's another container and image to pin, its dashboard JSON is hard to review, and the status rules would be written again in SQL panels instead of reused from Kotlin.

## Consequences

- Nothing new to install or build. The page ships inside the processor's jar.
- The status rules are in one tested place, and the JSON endpoint can serve another frontend later.
- **Cost:** no components, routing, or charts. If the page grows past a few tables, move to a real frontend and keep the endpoint.
- **Cost:** no authentication. Exposing it beyond localhost or a private network needs auth first.
- The dashboard is served by the processor, so when the processor is down the page shows "can't reach event-processor". That's useful in itself, but it means the dashboard can't report a processor outage in detail ([ADR 0008](0008-alerts-evaluated-in-the-processor.md) has the same gap).
