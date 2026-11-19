# ADR 0010: Device keys at the edge, checked locally

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** sections 6.1 and 9.10

## Context

The edge-agent API had no authentication, on the grounds that it's only reachable on the site's network. Anyone who did reach it could post scans, and those scans synced to the cloud as real ones, with no record of who sent them. The issue listed three options, in order of effort:

1. network controls only;
2. a key per device, checked locally;
3. mutual TLS between scanners and the edge-agent.

Whatever we pick has to keep working while the site is offline, because scanning offline is the whole point of the edge ([ADR 0005](0005-transactional-outbox-at-the-edge.md)).

## Decision

Option 2, alongside option 1:

- Each scanner has its own key. The edge-agent reads the list from `edge.device-keys` (`scanner-1=<key>,scanner-2=<key>`, set by `EDGE_DEVICE_KEYS`) and checks it locally, so it needs no network.
- Every route (`/scans`, `/inventory`, `/sync`) needs `Authorization: Bearer <key>`, else `401`. Reads are protected too, because stock levels aren't public.
- Keys are compared in constant time, against every key, like ingest-api's site tokens.
- Startup fails if the keys are missing, malformed, name a device twice, or give two devices the same key. Two devices sharing a key would make the audit trail meaningless.
- The device's ID goes into the event as `deviceId`, so it travels in the outbox and through ingest-api and SQS, and lands in `inventory_event.device_id`. It's an optional field. Older readers ignore unknown fields, so `schemaVersion` stays at 1, and events from before this change have no device.
- Network controls still apply: the agent belongs on the scanners' network segment, and compose publishes its ports on `127.0.0.1` only.

### Why not mutual TLS

Mutual TLS avoids shared secrets, but every scanner then needs a certificate, and someone has to issue, rotate and revoke them. That's fleet management, which is out of scope (SPEC 10). A bearer key is something any scanner or handheld app can send today.

## Consequences

- An unauthenticated request can't record a scan or read stock levels, and every scan in the cloud says which scanner sent it.
- **Cost:** keys are long-lived shared secrets in the agent's environment. Rotating one means restarting the agent with a new list. Anyone who can read the agent's environment can impersonate any scanner at that site.
- **Cost:** an operator now needs a key to `curl` the edge, and the scripts read the first key for each site from `.env`.
- `deviceId` comes from the key, never from the request body, so a scanner can't claim to be another scanner.
- Verified by:
  - `EdgeAuthTest`: every route gives `401` for a missing, wrong, empty, or non-bearer key, and nothing is recorded. Each scan records the device whose key was used. The key list is parsed strictly.
  - `SyncEndToEndTest`: all 300 events in Postgres record `scanner-1`.
  - The outage and crash drills, which now authenticate.
