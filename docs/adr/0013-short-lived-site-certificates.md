# ADR 0013: Short-lived site certificates (mTLS), not static tokens or IAM Roles Anywhere

- **Status:** Accepted, with amendments 1–5. Built and tested: enrolment and renewal at the edge (step 1), ingest-api accepting certificates (step 2), the fleet on certificates (step 3a), the load balancer checking them in AWS (step 4, amendment 3, tested live 2026-12-06), and the tokens removed (step 3b, amendment 4), and the key in a TPM where the edge has one (amendment 5, tested against a software TPM).
- **Date:** 2026-11-19
- **Spec:** sections 2, 6.2 and Phase 2 (only as a plan; 6.2 still describes the bearer tokens that run today)

## Context

Each site proves who it is to ingest-api with a long-lived bearer token from `.env`. Static secrets leak, are hard to rotate, and can't be revoked one site at a time without a redeploy. Issue #7 asks for:
- short-lived credentials;
- per-site revocation;
- the same `403` when a site sends for another site.

The spec planned **IAM Roles Anywhere** for this. Constraints:
- **Free.** No AWS Private CA ($400/month in general-purpose mode, $50/month in short-lived mode), and nothing billed per request.
- **Edges go offline for hours or days**, and buffer scans (ADR 0005, 0006). A credential that has expired by the time the link returns must not strand the site.
- **It must work locally** (compose), not only in AWS.

### What AWS recommends, and why it doesn't fit here

AWS's guidance for Roles Anywhere with your own CA is current:
- ["IAM Roles Anywhere with an external certificate authority"](https://aws.amazon.com/blogs/security/iam-roles-anywhere-with-an-external-certificate-authority/) (2023) builds a CA with OpenSSL. It says itself that it's for testing only: no subordinate CA, no offline root, no revocation.
- ["Best practices for integrating IAM Roles Anywhere with your PKI"](https://aws.amazon.com/blogs/security/best-practices-for-integrating-iam-roles-anywhere-with-your-pki/) (updated October 2026) recommends:
  - a separate identity per workload;
  - an issuing (intermediate) CA as the trust anchor;
  - short-lived certificates, with a non-empty subject CN;
  - trust policies that check `x509Subject/CN` and `x509Issuer/CN`;
  - private keys in a TPM or PKCS#11 store where possible.

  Roles Anywhere only revokes through CRLs you import. It doesn't fetch CRL distribution points or use OCSP.

We follow all of that for the certificates. **We don't use Roles Anywhere itself**, because what it hands out is *AWS credentials*, and our edges never call AWS. They call ingest-api, our own HTTP service. Using Roles Anywhere would mean one of two extra layers:
- **API Gateway with IAM authorization in front of ingest-api,** mapping the role session to a site. It's billed per request, and there's no local equivalent.
- **The "presigned `sts:GetCallerIdentity`" pattern** (as Vault's AWS auth uses): the edge gets AWS credentials from Roles Anywhere, signs a `GetCallerIdentity` request, and ingest-api replays it to STS to learn who's calling. It's free, but it puts a call to AWS in every authentication, and LocalStack's free image can't run it.

The certificate already proves the site's identity. The simpler use of it is to present it directly to ingest-api over **mutual TLS**.

## Why you'd care

Each store's edge box carries a credential that proves which store it is. Whoever copies it (from a stolen box or a leaked config file) can send fake sales and deliveries in that store's name, and HQ's stock would be wrong for that store.

- **Before:** each store had a long-lived token. A leaked token kept working until someone noticed, and cutting off one store meant a redeploy.
- **Now:** a store's certificate lasts 24 hours and renews itself. A stolen one stops working within a day at most, or at once if revoked, and you can cut off one store without touching the others. Where the box has a TPM chip, the key can't be copied off it at all.

The trade-off is a small certificate service (step-ca) to run and keep backed up.

## Decision

Each site authenticates to ingest-api with a **24-hour X.509 client certificate** over mutual TLS. The certificate's subject CN is the site ID, and it comes from a CA we run ourselves.

### PKI
- **Root CA:** ECDSA P-256, valid 10 years. It's created once and kept **offline** (an encrypted backup held by the operator), and used only to sign or rotate the intermediate. Free.
- **Issuing (intermediate) CA:** ECDSA P-256, valid 2 years, run by [`step-ca`](https://github.com/smallstep/certificates) (Apache-2.0, free). In AWS it's one small Fargate task; locally, a container in compose.
- **Site certificates:**

  | | |
  |---|---|
  | Subject | `CN=<siteId>` (e.g. `CN=site-a`) |
  | SAN | URI `spiffe://site-sync/site/<siteId>` |
  | Extended key usage | `clientAuth` only |
  | Key | ECDSA P-256, generated on the edge; it never leaves it |
  | Lifetime | 24 hours |

  This profile also meets Roles Anywhere's requirements (non-empty CN, issued by an intermediate), so Roles Anywhere can be added later if an edge ever needs AWS directly.

### Lifecycle
- **Enrolment (once per site):** an operator creates a one-time, 1-hour token for that site (`step ca token site-a`) and gives it to the installer. The edge uses it once to get its first certificate. No long-lived secret is ever stored.
- **Renewal:** the edge renews its own certificate over mTLS, presenting the current one, at about two-thirds of its lifetime (every ~16 hours). This runs as a worker in edge-agent next to the sync worker, or as `step ca renew --daemon`.
- **Long outages:** if the certificate expires while the site is offline, the edge can still renew with it, with no time limit (amendment 1 replaced the 14 days first agreed) (step-ca's `allowRenewalAfterExpiry`). Beyond that, the site needs a new enrolment token. Scans keep queueing in the outbox either way, because the scan path never needs the cloud. There's an open step-ca report ([#1843](https://github.com/smallstep/certificates/issues/1843)) of renewal after expiry failing on one version, so the implementation must test this path against the version it pins.
- **Revocation of one site:** two layers.
  1. Mark its serial revoked in step-ca. Renewal fails, so the site is cut off within 24 hours at most.
  2. For an immediate cut-off, step-ca publishes a CRL (its `crl` setting, served at `/1.0/crl`) that ingest-api (locally) or the ALB trust store (in AWS) loads. The ALB takes CRLs only as PEM files in S3, so a small job converts and uploads it.

  The other sites aren't touched.
- **Intermediate rotation:** the trust bundle holds both the old and the new intermediate while certificates turn over (24 hours), then the old one is removed.

### At ingest-api
- **AWS:** the ALB's mutual TLS **verify** mode, with a trust store (the root plus the intermediate) and the CRL in S3. The ALB rejects unknown or revoked certificates during the handshake, and forwards the verified subject in `X-Amzn-Mtls-Clientcert-Subject`, an RFC 2253 string like `CN=site-a`. ingest-api accepts that header only from the ALB: its security group allows only the ALB, and the header is stripped from anything else.
- **Locally:** ingest-api terminates TLS itself, with Micronaut's `micronaut.server.ssl.client-authentication: need`. It reads the peer certificate from the request and checks it against the same trust bundle and CRL.
- **The site is the certificate's CN.** It replaces the token's site everywhere: path `{siteId}`, each event's `siteId`, the heartbeat's `siteId`, and the rate limiter's key. **The `403` rules are unchanged.**
- **One change to `401`:** a missing, expired, untrusted, or revoked certificate now fails the TLS handshake, so the edge sees a connection error rather than an HTTP `401`. The edge already treats any failed request as "back off and retry", so it behaves the same. `401` remains only for a verified certificate whose CN isn't a known site.

### What stays the same
- Scanner-to-edge device keys (ADR 0010) are a separate hop and don't change.
- The edge's offline behaviour doesn't change: the outbox, backoff, and `Retry-After` (ADR 0005, 0006).

## Alternatives considered
- **IAM Roles Anywhere, with API Gateway or the STS replay:** rejected above. It's either per-request cost and no local story, or a call to AWS on every authentication.
- **AWS Private CA:** managed and auditable, but $50–$400 a month for what step-ca does for free at this scale.
- **Rotating static tokens** (e.g. in a secrets manager, rotated nightly): still a bearer secret, which works for whoever copies it until it rotates, and every edge would need a way to fetch the new token.
- **Longer-lived certificates (30–90 days) and no renewal daemon:** simpler, but revocation then depends entirely on the CRL being fresh, and a stolen key works for weeks.

## Consequences
- No static site secret is stored anywhere after enrolment, and the private key never leaves the edge.
- A stolen key works for at most 24 hours without the CRL, and not at all once the CRL is published.
- **Cost:** two new things to run, step-ca and the CA keys. Losing the offline root means re-enrolling every site.
- **Cost:** about $9/month for step-ca's Fargate task in AWS. The ALB's mTLS has no extra charge beyond the ALB that #8 needs anyway.
- **Cost:** the edge depends on its clock being roughly right, within minutes, to judge certificate validity.
- **Settled with the owner (2026-11-19):**
  - The renewal-after-expiry window is **14 days**. (Replaced by amendment 1: no limit, and retiring a site blocks it.)
  - Keys go in a **TPM when the edge has one**, otherwise in a file only the agent can read. Enrolment records which kind each site uses.
  - **The compose stack runs step-ca too**, so local development and tests use the same certificate path as AWS. The tokens go away entirely (outline step 3).

## Implementation outline (later, one PR each)
1. step-ca in compose, an enrolment script, and the renewal worker in edge-agent, with the key in a TPM when one is present and a file otherwise (with its tests).
2. ingest-api: TLS with required client certificates, the site taken from the CN, the CRL, and the existing `401`/`403` tests moved to certificates.
3. Remove `SITE_*_TOKEN` from config, `.env.example`, and compose.
4. Terraform (#8): the ALB trust store, verify mode, the CRL bucket, and the step-ca task.

## References
- AWS Security Blog: [IAM Roles Anywhere with an external certificate authority](https://aws.amazon.com/blogs/security/iam-roles-anywhere-with-an-external-certificate-authority/) (2023)
- AWS Security Blog: [Best practices for integrating IAM Roles Anywhere with your PKI](https://aws.amazon.com/blogs/security/best-practices-for-integrating-iam-roles-anywhere-with-your-pki/) (updated October 2026)
- AWS Security Blog: [Extend AWS IAM roles to workloads outside of AWS with IAM Roles Anywhere](https://aws.amazon.com/blogs/security/extend-aws-iam-roles-to-workloads-outside-of-aws-with-iam-roles-anywhere/)
- [AWS Private CA pricing](https://aws.amazon.com/private-ca/pricing/)
- AWS Networking Blog: [Introducing mTLS for Application Load Balancer](https://aws.amazon.com/blogs/networking-and-content-delivery/introducing-mtls-for-application-load-balancer)
- AWS re:Post: [Configure mTLS on an ALB with a private CA](https://repost.aws/knowledge-center/elb-alb-configure-private-ca-mtls) (CRLs must be PEM)
- smallstep: [step-ca in production](https://smallstep.com/docs/step-ca/certificate-authority-server-production/) (the CRL setting)


## Amendment 1 (2026-11-20): what step-ca 0.30.2 actually does

Building step 1 tested this design against the pinned step-ca, in `SiteIdentityTest` and the compose stack, and against its source:

- **Renewal over mTLS** is `POST /1.0/renew`, presenting the current certificate. It returns `201` with `crt`, `ca` and `certChain`, for the same key.
- **Renewal after expiry works on 0.30.2.** An expired certificate can't complete a TLS handshake, so the edge sends a bearer JWT instead: ES256, signed with the site key, the chain in the `x5cInsecure` header, `iss` = `step-ca-client/1.0`, `aud` = `<ca>/1.0/renew`, `sub` = the site ID, and a fresh `jti`. step-ca refuses a `jti` it has seen. `kid` isn't checked. The edge builds this token with the JDK alone.
- **Revoked serials can't renew,** by either path, and appear in the CRL at `/1.0/crl` (DER). The CRL is regenerated on each revocation.
- **The 14-day limit on renewal after expiry can't be configured in step-ca.** `allowRenewalAfterExpiry` is a plain boolean: once it's on, step-ca renews a certificate however long ago it expired. The source of `DefaultAuthorizeRenew` checks only `now.After(cert.NotAfter)`, the claims have no duration, and webhooks don't run on renewal. So as built, an expired certificate's key works for renewal indefinitely, until its serial is revoked. **The owner needs to decide how to bound it.** The options:
  1. Accept no bound, and make revocation part of decommissioning a site. Simplest, but a forgotten site's stolen key keeps working.
  2. Put a small renewal gate in front of step-ca. It refuses a bearer renew token whose certificate expired more than 14 days ago, and passes everything else through. That's about 50 lines and one more container.
  3. Turn renewal after expiry off. Then a site that is offline past its certificate (24 hours) needs a new enrolment token: secure, but bad for the long outages this system is for.

  **Decided (owner, 2026-11-20): option 1, made complete.** Revoking alone isn't enough to retire a site. Every renewal issues a new serial for the same key, step-ca checks revocation one serial at a time, and its name policies aren't applied on renewal (`renewContext` in 0.30.2 checks only name constraints, with a TODO to add policies). So any certificate the site ever held that isn't revoked can still renew. Retiring a site is therefore two steps:
  1. **Remove it from ingest-api's known sites** (`ingest.sites`, amendment 2). From then on ingest-api refuses any certificate for that site with `401`, however it was obtained. This is the step that actually blocks it.
  2. **Revoke its current certificate** (`scripts/enrol-site.sh retire`), so it can't renew and appears in the CRL.

  **What this leaves open:** replacing a site's device while keeping its site ID. The site stays known, so the old device's key can keep getting certificates for that site until its latest serial is revoked. Revoke the old device's current certificate when replacing it, the same way. If a device is lost before that's possible, its last serial has to come from what ingest-api saw; step 2 logs the serial the first time it sees each certificate, for that.

- **step-ca won't backdate certificates,** so a test can't fake a long-expired one. Tests use 1-minute certificates and wait.
- **The keys step writes are SEC1** (`EC PRIVATE KEY`). Enrolment converts them to PKCS#8 (`step crypto key format --pkcs8`) so the JDK can load them without a crypto library.

Still open from the decision then: a TPM-backed key store. Amendment 5 adds it.

## Amendment 2 (2026-11-20, accepted by the owner): how step 2 rolls out

Step 2 is "ingest-api requires client certificates". Building it raises four questions the decision didn't cover. The owner accepted these answers on 2026-11-20.

1. **Switching over without a flag day.** The scale-test fleet (200 simulated sites) and the AWS test environment can't present certificates yet. The fleet would need enrolling, and the ALB needs step 4's HTTPS listener and trust store. So ingest-api gets `ingest.auth.mode`:
   - `token`: today's behaviour. AWS uses this until step 4.
   - `certificate`: the site is the CN of the verified client certificate, and tokens are ignored. Tests and the end state use this.
   - `both`: a certificate if one is presented, otherwise a token. Compose uses this until the fleet is enrolled.

   Step 3 then removes `token` and `both`, together with the tokens.
2. **ingest-api's own server certificate.** With TLS terminated at ingest-api locally, ingest-api needs a server certificate the edges trust. A second JWK provisioner, `servers`, issues it with its own template: `CN=ingest-api`, DNS SANs for `ingest-api`, `toxiproxy` and `localhost`, and `serverAuth` and `clientAuth` usages, so it can renew itself over mTLS.

   ingest-api renews it with the same `RenewalWorker` as the edge, moved into `common`. Micronaut's `micronaut.certificate.file` provider reloads the PEM files when they change, on both the server and the edge's HTTP client. **No new dependency.**
3. **What "unknown site" means.** A certificate that verifies is from a site we enrolled, but the ADR keeps `401` for a CN that isn't a known site. The known sites become `ingest.sites`, a list. For now it defaults to the keys of `ingest.site-tokens`, so nothing changes until step 3.
4. **The CRL, and when step-ca can't be reached.** ingest-api fetches `/1.0/crl` every minute and refuses revoked serials with `401`, a choice I made. If a fetch fails, it keeps the last CRL it had. If it has never had one, it refuses certificates. A step-ca outage then doesn't stop sync, but a fresh ingest-api can't accept sites until it has a CRL.

   Locally, revocation is checked by the application rather than during the TLS handshake. The edge sees `401`, not a handshake failure, but it backs off and retries either way. In AWS (step 4), the ALB checks revocation during the handshake.

Tests for step 2 would run against the same step-ca container as `SiteIdentityTest`, as `IngestApiTest`'s `401`/`403` cases move to certificates:
- no certificate;
- a certificate from another CA;
- a revoked certificate;
- a certificate for another site's path;
- a certificate for an unknown CN.

What building step 2 added to amendment 2:
- ingest-api asks for a client certificate (`want`) instead of requiring one, so `both` mode can fall back to a token. A certificate that doesn't chain to the root still fails the handshake (`IngestCertificateTest` forces a client to send one). A missing certificate is a `401` from the application.
- ingest-api also requires the site's URI SAN, `spiffe://site-sync/site/<CN>`. The `servers` provisioner can name anything, and its template adds no URI, so a server certificate naming a site isn't accepted as that site.
- HTTPS is on port 8443, next to plain HTTP on 8080, which stays for health checks and token-only clients. Micronaut's `dual-protocol` is on only when TLS is: with TLS off, it binds 8080 twice.
- The CRL's signature is checked against the intermediate in ingest-api's own chain, the same intermediate that issues site certificates.
- Found while giving the test fleet certificates (step 3a): `step ca provisioner add` writes claims into the new provisioner, including `allowRenewalAfterExpiry: false`, which override the authority's. So the `servers` provisioner couldn't renew an expired server certificate. `start.sh` now deletes them, so `servers` follows the authority's claims as `enrol` does. ingest-api also checks its certificate at startup, not 10 minutes later. Before that, after two weeks with Docker stopped, it served an expired certificate for its first 10 minutes. `IngestCertificateTest` covers both.

## Amendment 3 (2026-12-05, owner's choices): step 4 in the AWS test environment

The owner chose two things on 2026-12-05.

**No domain: the load balancer's certificate comes from our own step-ca.** It's issued by the `servers` provisioner for the load balancer's AWS DNS name, plus `toxiproxy` and `localhost`, which the drills connect through. It's imported into ACM; imported certificates are free. Two consequences:
- The load balancer has to exist before its name is known, so a fresh environment takes two applies: the first plain HTTP, the second HTTPS with mutual TLS.
- The certificate isn't auto-renewed. It lasts 24 hours, longer than a session.

It's imported by a script, not by Terraform, so its private key never enters Terraform state.

**step-ca stays on the operator's machine.** The fleet and the AWS drill edge run there and get their certificates from the compose step-ca. AWS only needs copies of the CA's public certificates (the trust store) and its CRL. Nothing new runs in AWS. A production deployment would run step-ca where real sites can reach it, as the decision says. That's out of scope for the test environment.

From AWS's documentation of ALB mutual TLS, read 2026-12-05:
- In `verify` mode, the ALB passes the verified leaf to the target as `X-Amzn-Mtls-Clientcert-Leaf` (URL-encoded PEM). It also passes `-Serial-Number` (hex), `-Subject` and `-Issuer` (RFC 2253), and `-Validity`.
- The trust store's CA bundle is PEM in S3 and may hold the root and the intermediate.
- CRLs must be PEM in S3. They're added to the trust store through the API; replacing the S3 object doesn't update them. Terraform's trust store revocation resource is replaced when the CRL object changes.
- By default, expired client certificates are refused. The edge renews an expired certificate with step-ca directly, not through the ALB, so this changes nothing.
- **Not stated:** whether the ALB removes `X-Amzn-Mtls-Clientcert-*` headers a client sends itself. ingest-api therefore refuses a request with more than one value for any of them, or whose serial header doesn't match the leaf. The live session tests a forged header too.
- **Tested live (2026-12-06):** a client with site-b's certificate that also sent site-a's leaf, serial and subject in these headers got `403` on site-a's path and `202` on its own. A `401` would have meant ingest-api saw two values. So in that test the ALB replaced the client's headers with its own. ingest-api's checks stay, since the documentation still doesn't promise it.

ingest-api keeps its own checks on the forwarded leaf: known site, site URI. It skips its CRL check there (`ingest.auth.client-certificate: alb`), since the ALB has done it and step-ca isn't reachable from AWS. Revocation in AWS is as fresh as the last apply after a revocation.
- step-ca drops a revoked certificate from its CRL once that certificate has expired. That's safe here:
  - the ALB refuses expired client certificates by default;
  - ingest-api's TLS refuses them too;
  - step-ca checks revocation against its own database, not the CRL, before renewing.


## Amendment 4 (2026-12-06, owner's choices): removing the tokens (step 3b)

With step 4 tested live, the tokens go, as outline step 3 says:
- **ingest-api** authenticates by certificate only. `ingest.auth.mode` and `ingest.site-tokens` are gone. `ingest.sites` is the list of known sites, required and non-empty (default `site-a,site-b`). With `ingest.auth.client-certificate: tls`, TLS must be enabled or ingest-api won't start.
- **The edge** sends no `Authorization` header to ingest-api. `SITE_TOKEN` is gone. (Scanner device keys at the edge's own API, SPEC 6.1, are unrelated and stay.)
- **Compose, the drills and the fleet** use certificates only. The fleet adds its sites to `ingest.sites` instead of writing tokens.
- **AWS has no plain-HTTP mode any more.** `certificate_arn`, `mtls_ca_bundle_file` and `mtls_crl_file` are required, and the SSM token parameters are gone. Without a certificate, no site could authenticate.
- **One apply per session (owner's choice).** The load balancer's DNS name is assigned by AWS at creation, which used to force a first apply before its certificate could be issued. Instead, step-ca's `servers` provisioner issues it for `*.<region>.elb.amazonaws.com` (plus `toxiproxy` and `localhost`). The wildcard is acceptable because only our edges trust our root, so the certificate vouches for nothing to anyone else. The alternative, two applies with an exact-name certificate, was rejected as slower for no gain in this test environment.
- **The test-only option:** `edge.identity.enabled` still defaults to false, for tests and the power-cut drill, which never reach ingest-api. Such an edge sends no credential and ingest-api refuses it.

## Amendment 5 (2026-12-06, owner approved swtpm for tests): the TPM key store

The decision puts keys "in a TPM when the edge has one". This is how (SPEC 6.1, item 3):
- **PKCS#11, through the JDK.** The agent uses the JDK's own SunPKCS11 provider with tpm2-pkcs11, the TPM's PKCS#11 module. No Java library is added. Signing for TLS, for the renew token and for the enrolment request all go through standard JCA calls, so the code is the same as for a file key. A TPM key reports no encoded form, so nothing can copy it into a file or a PKCS#12 store. Renewal over mutual TLS therefore uses a key manager that holds the key object itself, for both stores.
- **The certificate stays in `site.crt`.** The HTTP client to ingest-api gets its key from the TPM and its chain from `site.crt`, re-read when renewal rewrites it. The token also holds a copy of the first certificate, only because PKCS#11 finds a private key through a certificate with the same ID.
- **Enrolment generates the key in the TPM** and sends step-ca a PKCS#10 request signed by it (`POST /1.0/sign` with the one-time token), so the key never exists outside the TPM. The JDK has no public API for certificate requests, so `edge-agent enrol-tpm` builds the DER itself (about 40 lines, tested against step-ca with a file key as well).
- **The PIN.** PKCS#11 needs the token's user PIN, which the agent reads from `tpm.pin` (mode 600). Anyone who can read it can use the key while they're on the device, as with `site.key`. What the TPM adds is that the key can't be taken off the device: the blob in `tpm2-pkcs11/` loads only into this TPM.
- **Packages.** A new `edge-agent-tpm` image target adds tpm2-pkcs11 and its tools (`tpm2_ptool`, which needs Python) to the edge image. The plain `edge-agent` image doesn't change.
- **Tests (owner approved swtpm, 2026-12-06).** `TpmIdentityTest` runs the edge-agent jar in a container built like `edge-agent-tpm`, plus swtpm (a software TPM) and tpm2-abrmd. A real edge uses the kernel's resource manager, `/dev/tpmrm0`. swtpm keeps only three objects loaded, and tpm2_ptool fails with "out of memory for object contexts" without a resource manager. The test enrols Site A into the TPM and checks that no key file exists. It then syncs scans to ingest-api over mutual TLS, renews over mutual TLS, lets a 1-minute certificate expire while the agent is stopped, and renews it with the TPM-signed token.
- **Found by that test, and true of file keys too:** the edge's pooled connection to ingest-api kept presenting the certificate it was opened with. Heartbeats kept it busy, so it was never closed, and ingest-api never saw a renewed certificate. Nor did ingest-api check validity after the handshake, so such a connection would have kept authenticating after its certificate expired. Now:
  - the edge closes a connection to ingest-api 10 minutes after opening it (`connect-ttl`);
  - ingest-api refuses a certificate outside its validity on every request (SPEC 6.2).
- **Not tested:** a hardware TPM. The device TCTI and `/dev/tpmrm0` are standard, but nothing here has run on one.

