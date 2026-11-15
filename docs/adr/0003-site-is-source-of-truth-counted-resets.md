# ADR 0003: The site is the source of truth; COUNTED resets

- **Status:** Accepted
- **Date:** 2026-11-15
- **Spec:** section 9.3

## Context

During an outage a site keeps scanning and its local counts move on without the cloud. When it reconnects, the cloud's view and the site's view differ. Something has to decide which is right.

The site is where the stock physically is, and it is the only place that saw every scan in order. The cloud only ever sees what the site sends.

## Decision

The cloud never overrides a site. After an outage, the conflict resolves itself by replaying the site's own events in `siteSeq` order:

- `RECEIVED` adds `quantity`, `SOLD` subtracts it, `COUNTED` sets on-hand to `quantity` (a physical cycle count).
- A count wins over everything before it: the cloud's level is the latest `COUNTED` (by `siteSeq`) plus the later receipts minus the later sales.

Rules at the edge that follow from this:

- `quantity < 0` is rejected with `400`. It's the same rule ingest-api enforces, so the outbox never holds an event the cloud would refuse, which would stall that site's sync forever.
- `SOLD` may take on-hand below zero. Refusing the sale would lose a real event, and the cloud allows negative levels too, so local and cloud still agree. The next `COUNTED` corrects it.

## Consequences

- **Cost:** the cloud can't correct a site's mistakes, only report them. A mis-scan stays in the numbers until the site counts again.
- No merge logic, no conflict UI, no clock comparisons. Local and cloud converge as soon as the backlog drains.
- Verified by `EventProcessorTest` (the latest count by `siteSeq` wins even when the events arrive in reverse) and by `scripts/drill-outage.sh`, which compares Site A's local on-hand with the cloud's level for every SKU after a 2-minute outage.
