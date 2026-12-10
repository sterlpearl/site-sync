# ADR 0017: Receipts go through ingest-api

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.2, 6.8, 9.15

## Context

Sites pull their READY receipts from intake (ADR 0016). Intake has to know which site is asking, so that Site B can never read or ack Site A's receipts.

Sites already prove who they are to ingest-api with short-lived client certificates (ADR 0013). ingest-api checks the chain to the site CA, the site URI in the certificate, and revocation. Doing the same in intake means a second copy of security-critical code, in another language (TypeScript, and later Kotlin too, ADR 0022), kept in step with the first.

## Decision

The edge calls two receipt routes on ingest-api, with the same certificate it uses for event batches:

- `GET /v1/sites/{siteId}/receipts`
- `POST /v1/sites/{siteId}/receipts/{receiptId}:ack`

ingest-api authenticates the site, checks that the certificate is for `{siteId}` (else `403`), applies the site's rate limit, and forwards the request to intake's site API on port 3001.

- **ingest-api builds each forwarded request from scratch,** with the authenticated site in `X-Site-Id`. No header from the site reaches intake, so a site can't set `X-Site-Id` itself.
- **intake trusts `X-Site-Id`** because only ingest-api can reach port 3001. Compose doesn't publish it, and a deployment must keep it private. intake refuses any request whose `X-Site-Id` doesn't match the site in the path.
- **ingest-api keeps nothing.** If intake fails or is slow, the site gets `503` with `Retry-After` and pulls again later.

This mirrors AWS (SPEC 7.1), where the load balancer checks the client certificate and passes it on to ingest-api.

### Rejected: intake checks certificates itself

That means two implementations of certificate checks, revocation and site URIs, in two runtimes. A bug in either one lets a site read another site's receipts.

## Why anyone would care in real life

- **One door for sites.** A site has one credential and one endpoint for everything it sends and receives. Retiring or revoking a site (SPEC 6.1) cuts off its receipts too, with no second list to update.
- **Security code in one place.** A fix to how certificates are checked is made once, in the service that's already tested for it.
- **Intake can't be reached from a site's network directly.** Its internal port is reachable only from ingest-api, so a compromised device at a site can't call it.

## Consequences

- **Cost:** ingest-api gains two forwarding routes, and a dependency on intake for them. If intake is down, those routes return `503`, while event ingest is unaffected.
- **Cost:** intake's site API must be reachable from ingest-api alone. That's a deployment rule (network policy or security group), not something intake can enforce itself.
- Verified by ingest-api's tests: a client's `X-Site-Id` is dropped, and another site's receipts get `403`. intake's tests check the header against the path on both implementations.
