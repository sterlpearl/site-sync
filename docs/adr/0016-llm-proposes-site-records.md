# ADR 0016: The LLM proposes; the site records

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.1, 6.8, 9.14

## Context

Intake (SPEC 6.8) turns a supplier's packing slip into stock received at a site. The quickest route would be for intake to publish `RECEIVED` events straight to the queue, as if it were a site.

But every inventory event in site-sync comes from a site. The site numbers its events with a gapless `siteSeq` (ADR 0002), it is the source of truth for its counts (ADR 0003), and its outbox makes sure each event reaches the cloud exactly as recorded (ADR 0005). An event that skips the site would have no `siteSeq`, wouldn't be in the site's local on-hand, and would break the rule that the cloud's numbers can always be rebuilt from what sites sent.

## Decision

Intake never writes inventory. It makes **receipts**: a SKU and a quantity, each with a deterministic ID (ADR 0019).

1. A receipt becomes READY automatically (confidence at or above the threshold, ADR 0018), or when a person accepts or corrects it.
2. The site's edge-agent pulls its READY receipts through ingest-api (ADR 0017).
3. It applies each one as an ordinary `RECEIVED` scan by the device `intake`. It records the receipt ID in the same transaction (`applied_receipt`), so a receipt pulled twice is applied once.
4. It acks the receipt, and intake marks it APPLIED. A lost ack only means the receipt is pulled again and skipped.

From that point on, a receipt is just a scan. It gets its `siteSeq`, goes into the outbox, and reaches the cloud like any other.

### Rejected: intake publishes events itself

This is faster to build, but it creates a second source of inventory events with none of the site's guarantees. The outage, crash and power-cut drills would no longer cover every event.

## Why anyone would care in real life

- **The site's count stays the truth.** A receiving clerk at Site A sees the delivery in the local on-hand, even while the site is offline, and the cloud agrees once it syncs.
- **An LLM can't change inventory on its own.** It can only propose a receipt. Code and thresholds decide which proposals become READY, and the site records them. A bad model day costs review time, not wrong stock levels.
- **Every existing guarantee still holds:** no gaps, no duplicates, and catch-up after outages. `scripts/drill-intake.sh` checks this with Site A cut off.

## Consequences

- **Cost:** a receipt waits until its site is online to pull it. Stock that arrived during an outage shows in the cloud only after the site reconnects (as any scan would).
- **Cost:** the edge gains a receipt puller, a table of applied receipt IDs, and a reserved device name (`intake`) that no scanner may use.
- Verified by `scripts/drill-intake.sh`: receipts wait while Site A is cut off, each is applied exactly once after the link returns, and Site A's on-hand matches the cloud's.
