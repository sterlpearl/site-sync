# Scale test plan (issue #10)

Everything so far has run with 2 sites against LocalStack. This plan finds the limits at fleet scale on real AWS:
- the mass reconnect after a regional outage (ADR 0006);
- how SQS redelivery behaves;
- processor throughput;
- the recompute cost as history grows (ADR 0004).

**Status:** run on AWS on 2026-11-19 (US evening; 2026-11-20 UTC). Results and findings are below, followed by the local rehearsals.

## Tools

- **`fleet-sim`** (Gradle module): many edge-agents in one JVM. Each site is a full edge-agent application context with its own site ID, SQLite file and certificate (from `--identity-dir`): the real scan service, outbox, sync worker with backoff and jitter, and heartbeat. Scans go straight to the scan service (no HTTP server), at `--scan-rate` per site. It writes one CSV row a second:
  - `scanned`, `scan_failures`;
  - `unsent` (the total outbox backlog);
  - `sites_backing_off`, `sites_synced_last_10s`.

  It never cuts anything itself. An outage is made from outside while it runs.
- **`scripts/fleet-rehearsal.sh`:** the local rehearsal against the compose stack:
  1. enrols every fleet site with step-ca (ADR 0013), so the fleet syncs over HTTPS with certificates as real edges do, and restarts ingest-api knowing the fleet's sites (`ingest.sites`). A certificate lasts 24 hours, longer than any run, so the fleet doesn't renew. A kept fleet (`FLEET_STATE_DIR`) renews an expired certificate itself when it starts;
  2. runs `fleet-sim` in a container through its own Toxiproxy proxy, and cuts that link mid-run;
  3. checks that every site is complete in the cloud, and reports catch-up time, peak backlog, queue depth, and throughput;
  4. removes the fleet's rows from Postgres and restores ingest-api.

## Scenarios on AWS

All three run against the #8 environment. `fleet-sim` runs on the operator's machine (the owner's choice), as in the rehearsal, and reaches the ALB over the internet the way real edges would, through a local Toxiproxy whose upstream is the ALB. `allowed_cidrs` is the operator's public IP.

| # | Scenario | Load | What it answers |
|---|---|---|---|
| 1 | **Steady state** | 200 sites × 1 scan/s for 15 min (about 180k events) | Processor throughput and headroom; queue age in steady state; ingest and RDS CPU |
| 2 | **Regional outage + mass reconnect** | 200 sites scanning; the link cut for 10 min, then restored for all at once (a backlog of about 120k events) | The reconnect surge (ADR 0006): how jitter spreads it, ingest's 429s and 503s, peak queue depth, catch-up time |
| 3 | **History growth** | 200 sites with `--counted-percent 0` for 15 min after scenario 1's history | The recompute cost (ADR 0004): whether the processor slows as each (site, SKU) builds a longer run of events with no COUNTED to start from |

**Cutting the link:** the same Toxiproxy cut as the rehearsal, between the fleet and the ALB. `scripts/fleet-rehearsal.sh` runs against AWS with `CLOUD=aws` (SPEC 7.1):
- the fleet's sites are added to `ingest.sites` in the `ingest-extra-config` secret, and ingest-api is redeployed with them;
- the fleet's Toxiproxy upstream is the ALB;
- the cloud checks read RDS through #8's ECS Exec port forward, as the read-only `drill_reader` role.

Each scenario uses its own site prefix, since a new fleet starts its sequence numbers at 1. Scenario 3 continues scenario 1's sites and SQLite files (`FLEET_STATE_DIR`), so their history keeps growing:

```bash
export CLOUD=aws AWS_PROFILE=site-sync FLEET_SITES=200 DURATION=900
# 1. Steady state: no outage.
STEADY=60 OUTAGE=0 FLEET_PREFIX=s1 FLEET_STATE_DIR=build/fleet-state/s1 scripts/fleet-rehearsal.sh
# 2. Regional outage: 2 min steady, 10 min cut, then 3 min more scanning while everyone reconnects.
STEADY=120 OUTAGE=600 FLEET_PREFIX=s2 scripts/fleet-rehearsal.sh
# 3. History growth: scenario 1's sites again, with no COUNTED scans.
STEADY=60 OUTAGE=0 COUNTED_PERCENT=0 FLEET_PREFIX=s1 FLEET_STATE_DIR=build/fleet-state/s1 \
  OUT=build/fleet-rehearsal/s3 scripts/fleet-rehearsal.sh
```

## What's measured

| Where | Metric | Source |
|---|---|---|
| Edge | Backlog (`unsent`), sites backing off, sites syncing, scan failures | `fleet-sim` CSV |
| Ingest | Requests; 202 / 429 / 503 counts; target response time | CloudWatch: ALB `RequestCount`, `HTTPCode_Target_4XX/5XX_Count`, `TargetResponseTime` |
| Queue | Depth; age of the oldest message; DLQ depth | CloudWatch: SQS `ApproximateNumberOfMessagesVisible`, `ApproximateAgeOfOldestMessage` |
| Processor | Events stored per second; apply time | The Postgres `inventory_event` count over time; CloudWatch ECS CPU |
| Database | CPU, write IOPS | CloudWatch RDS |
| Correctness | Every fleet site complete: no gap, nothing left at the edge, and the complete sequences adding up to the acknowledged scans | `scripts/fleet-rehearsal.sh`: Postgres through the ECS Exec port forward, as `drill_reader` |

## Pass criteria (agreed with the owner, 2026-11-19)

- **No acknowledged scan lost**, and every site complete after catch-up. This is a hard requirement.
- **Nothing in the DLQ.**
- **Scenario 1:** the oldest queue message stays under 60s, and the processor runs below 70% CPU.
- **Scenario 2:** the edge backlog is back to its steady-state level **within 5 minutes** of reconnecting, and the cloud is complete within 10. Some 429s are fine if sites converge.
- **Scenario 3:** processor throughput doesn't drop more than 50% from scenario 1. If it does, ADR 0004's "Cost" has arrived, and the fix (periodic snapshots, or incremental updates) becomes an issue.

Anything outside these is a finding to write up, with an issue or an ADR amendment, as #10 asks.

## Budget and procedure

**Cap: $10, environment destroyed in the same sitting.** The estimate for a 2-hour run in `us-east-1`:

| | About |
|---|---|
| #8 environment (ALB, RDS `db.t4g.micro`, 2 small tasks) | $0.15 |
| Larger RDS class for the run, if scenario 1 saturates `db.t4g.micro` (`db.t4g.medium`) | $0.15 |
| SQS (about 500k messages × 3 requests), CloudWatch, data transfer | under $1 |
| **Total** | **about $1.50**, well inside the cap (the fleet runs locally, so it costs nothing) |

1. Apply #8 (its README), with `allowed_cidrs` set to the operator's public IP.
2. Rehearse locally first at the same site count (`FLEET_SITES=200 scripts/fleet-rehearsal.sh`) to check that one JVM drives 200 sites. Done on 2026-11-19 (results below).
3. Run scenarios 1 → 2 → 3, saving the CSVs and CloudWatch graphs.
4. `terraform destroy`, and confirm in the billing console. #8's $10 budget alert guards the session itself, and goes with the destroy.
5. Write up the results here, and open issues for what failed.

## AWS results (2026-11-20 UTC)

The #8 environment in `us-east-1`: the processor at 0.25 vCPU / 512 MB, RDS `db.t4g.micro`, and one task per service. The fleet ran on the operator's Mac, reaching the ALB over the internet. Each scenario used 200 sites × 1 scan/s for 900s.

**Every scenario's hard check passed. No acknowledged scan was lost, and nothing reached the DLQ.** That includes the first scenario 1 run, during which ingest-api kept being killed (below). After draining that run's backlog, the edges had handed out 180,631 `siteSeq`s and RDS was complete through exactly 180,631. The check counts every `siteSeq` in the edges' SQLite files against the cloud's `complete_through_seq`, so it covers each site's whole history, not just the run.

| | 1: steady state | 2: 10-min outage | 3: history growth |
|---|---|---|---|
| Scans acknowledged / stored | 179,506 / 179,506 | 179,273 / 179,273 | 179,487 / 179,487 (358,993 across both runs of these sites) |
| Processor throughput, messages/s per minute (CloudWatch) | median 205, max 218 | median 195 while catching up | median 202, max 218 |
| Processor CPU (median) | 60% | 57% | 58% |
| RDS CPU (median) | 27% | 30% | 32% |
| Oldest message in the queue | **111s** (criterion: under 60s) | **665s** | 134s |
| Peak queue depth | 13,198 | **123,300** | 15,689 |
| ingest-api | 16% CPU median, 13% memory, no 5xx, p99 2.3s | no 429, 503 or other 5xx during the reconnect; p99 0.4s | the same |
| Edge backlog back to steady state after reconnecting | n/a | **55s** (criterion: under 5 min) | n/a |
| Cloud complete after reconnecting | n/a | **818s** (criterion: under 10 min) | n/a |

The outage drill (#8) also passed against this environment. 505 events piled up during a 2-minute cut, Site A caught up 19s after reconnecting, and all 20 SKUs matched between Site A and RDS.

### Findings

1. **ingest-api at 0.25 vCPU / 512 MB doesn't survive 200 sites.** In the first scenario 1 run, ECS killed it 9 times in 22 minutes, each time with `OutOfMemoryError: container killed due to memory usage` (exit 137). Its CPU was at 100% in between. The JVM had 75% of 512 MB as heap, which left too little for Netty's buffers, threads and metaspace. The load balancer returned about 12,300 502s, 503s and 504s.

   Edges retried batches that ingest had already published before it timed out or died, so SQS saw about 273k messages for 47k events. The processor deduplicated them. The edges backed off and kept everything: 152,450 events were waiting in their outboxes at the end. Those drained in 53s once ingest-api was resized to 1 vCPU / 2 GB with a 60% heap (`ingest_cpu`, `ingest_memory`, `ingest_max_ram_percent`). The scenarios above ran at that size. Choosing the default size is issue #27.

   This confirms ADR 0005 and 0006 under a real failure: the cloud failed, and no acknowledged scan was lost.
2. **The processor has a ceiling of about 200 messages/s, and it isn't CPU.** Its throughput was the same with 13k or 120k messages queued, while CPU stayed near 58% and RDS near 30%. That's why scenario 1's oldest message reached 111s, and scenario 2's cloud took 13.6 minutes to be complete, not 10. Heartbeats are about 20 of those messages a second.

   The cause isn't confirmed. The likely candidate is 2 pollers each applying one message per transaction, at roughly 10 ms of round-trips each. It's a throughput limit, not a correctness one. Next steps would be more pollers, applying a whole receive batch in one transaction, or a second processor task: issue #26.
3. **No sign of ADR 0004's recompute cost yet.** Scenario 3 ran at 202 messages/s against scenario 1's 205, with no COUNTED scans. But each (site, SKU) only gained about 18 events without a count, so this is a mild test. A longer run would be needed to find where the cost starts.
4. **The reconnect surge (ADR 0006) was a non-event for ingest-api once it was sized right.** All 200 sites reconnected after 10 minutes, and their whole 119,595-event backlog moved to SQS within 55s, with no throttling and no errors. The processor, not ingest, decides how fast the cloud catches up.

### Next AWS run (issues #26 and #27)

The processor changes from #26 are built and tested locally, but not yet on AWS:
- each receive's committed messages are deleted with one `DeleteMessageBatch`, not one call per message;
- there are 8 pollers by default (was 2), with a pool of 12;
- once a minute, the processor logs its median and p95 time to apply a message and to delete a batch.

The next session is one apply. For each of the two ingest-api sizes in #27, it runs scenario 1, then scenario 2 if scenario 1 passes:

| Run | ingest-api | What it answers |
|---|---|---|
| A | 0.25 vCPU / 512 MB at a 60% heap (`ingest_cpu=256`, `ingest_memory=512`) | #27: does the cheapest size survive 200 sites with the smaller heap? #26: the new processor's throughput, and its timing lines |
| B, only if A's ingest-api is killed or saturated | 0.5 vCPU / 1 GB (`ingest_cpu=512`, `ingest_memory=1024`) | #27: the smallest size that holds |

#26 is done when scenario 1's oldest message stays under 60s and scenario 2's cloud is complete within 10 minutes. If not, the timing lines show whether applying or deleting takes the time, and so which next step to take. The estimate is about $1.50 with the same procedure as before, including turning off Private Relay.

## AWS rerun results (2026-12-05/06 UTC, issues #26 and #27)

Same procedure, 200 sites at 1 scan/s, one processor task at 0.25 vCPU, RDS `db.t4g.micro`.

| Run | ingest-api | Scenario 1 (steady, 15 min) | Scenario 2 (10-min outage) |
|---|---|---|---|
| A | 0.25 vCPU / 512 MB, 60% heap | PASS: 179,553 of 179,553. Oldest message up to **168s** in the first 8 minutes, then 0s. ingest-api at 100% CPU for 3 minutes, memory 95% | **Killed** (`OutOfMemoryError: container killed due to memory usage`, exit 137) when the 200 sites reconnected. The rest of this run doesn't count (see Private Relay below) |
| B | 0.5 vCPU / 1 GB, 60% heap | PASS: 179,599 of 179,599. Oldest message **0s** throughout; queue peak 274. ingest-api 33% CPU after a 2-minute warm-up, memory 76% | PASS: 179,525 of 179,525, no gap. Everything in the cloud **415s** (6.9 min) after reconnecting. Edge backlogs back to normal in 47s. No kill, no 5xx |

**#26 is met** at run B's size: under 60s in steady state (was 111s), and 6.9 minutes after a 10-minute outage (was 13.6). The processor's timing lines put applying at a 10–11 ms median and a delete batch at about 4 ms. It handled up to about 24,000 messages a minute (about 400/s, twice the old ceiling). It was at 100% CPU through the catch-up, so for a larger fleet the next step is a second processor task or more CPU, not more pollers. RDS peaked at 45% CPU.

**#27:** 0.25 vCPU / 512 MB doesn't hold 200 sites, even at a 60% heap: it survived the steady state at 95% memory and was killed by the reconnect surge. 0.5 vCPU / 1 GB held both scenarios.

Run A's steady-state lag came from the start: ingest-api at 0.25 vCPU spent 3 minutes at 100% CPU warming up while every site sent at once, so edges backed off and then arrived together.

### Problems running it
- **Private Relay came back on mid-session.** After about 30 minutes, plain HTTP started leaving through a relay address again, and the ALB refused about 150 sites for the last 8 minutes of run A's scenario 2. Check *both* addresses (README) before each run, not once per session.
- **`scripts/aws-tls.sh server-certificate` failed:** it passed `--bundle=false`, which `step ca certificate` doesn't have, so step took it for an extra positional argument ("too many positional arguments"). Fixed: the flag is gone, and the leaf is split from the bundle step writes. `delete` also needed a region once Terraform's outputs were gone.
- **`scripts/drill-outage.sh` with `CLOUD=aws`:** starting the AWS edge recreated Toxiproxy (a fleet rehearsal had changed its config), which dropped the proxy the drill had just made through its API. It now starts the edge first and then makes the proxy.
- The first scenario 1 checked RDS a few seconds before the processor had run migration V5, so `drill_reader` didn't exist yet. A rerun passed.

### Site certificates (ADR 0013 amendment 3), tested live
After run B, a second apply turned on mutual TLS at the load balancer (`scripts/aws-tls.sh`, README):

| Test | Result |
|---|---|
| Outage drill (`CLOUD=aws`), edge presenting its step-ca certificate | PASS: 493 events piled up, caught up in 5s, all 20 SKUs match |
| site-b's certificate, sending as site-b | `202` |
| No client certificate | Connection reset by the ALB; nothing reaches ingest-api |
| A certificate from another CA (same CN and site URI) | Connection reset by the ALB |
| site-b's certificate, sending as site-a | `403` |
| site-b's certificate plus forged `X-Amzn-Mtls-Clientcert-*` headers carrying site-a's leaf | `403` on site-a's path, `202` on site-b's: the ALB replaced the client's headers |
| A site-b certificate revoked with `enrol-site.sh retire`, then `aws-tls.sh files` and apply | Connection reset by the ALB on the first try; a fresh site-b certificate still `202` |
| Plain HTTP on port 80 | `301` to HTTPS |

### Cost
The environment was up about 5½ hours in two parts, most of it idle while waiting on the owner. Estimate: about $2–3. `terraform destroy` removed all 58 resources; the imported ACM certificate and the SSM token parameters were deleted, and a check found no ECS cluster, RDS instance or snapshot, load balancer, queue, `site-sync` bucket, parameter, VPC or secret left.

### Problems running it (fixed)
- **iCloud Private Relay** sends plain-HTTP traffic from every app out through Apple's rotating relay addresses. The ALB only admits `allowed_cidrs`, so it silently dropped all of the Mac's port-80 traffic, while HTTPS (the IP lookup) went out directly. Turn off "Limit IP address tracking" for the network, or Private Relay altogether, for the session. The Terraform README now says this.
- On the first apply, ECS started tasks before the execution role's new secret permission was in place (`AccessDenied`, then a retry). Both services now depend on that policy.
- Running Terraform in Docker with an `aws login` profile fails once the login token needs refreshing, because `~/.aws` is mounted read-only. The README's `tf` function now passes short-lived exported credentials instead.
- Script fixes: zsh read `"$service:latest"` as a modifier; Docker needs absolute bind-mount paths; and sqlite3's `-readonly` mode can't open a checkpointed WAL-mode file.

### Cost
The environment was up about 4 hours, with ingest-api at 1 vCPU for the last 2. The estimate is about $2: SQS requests for about 900k messages, the ALB, Fargate and RDS by the hour, and RDS burst CPU credits. Cost Explorer lags by about a day, so check it then. `terraform destroy` removed all 49 resources, and the SSM token parameters were deleted.

## Scenario 1 on EKS (2026-12-11 UTC, issue #33)

ADR 0015's step 3: both services on EKS (ingest-api at weight 0/100, the ECS processor at 0), the cluster's two `t4g.medium` nodes, RDS `db.t4g.micro`. 200 sites × 1 scan/s for 900s.

| | EKS | ECS (2026-11-20) |
|---|---|---|
| Scans acknowledged / stored | 179,490 / 179,490 | 179,506 / 179,506 |
| Oldest message in the queue | ≤ 1s | 111s |
| Peak queue depth | 1,489 | 13,198 |
| Processor CPU | median 202m, peak 489m (250m request, no limit) | 60% of 0.25 vCPU (hard) |
| ingest-api | 2 → 4 pods on CPU (188% of request at the start), memory peak 247 of 512 Mi, no restarts | 1 task, 16% CPU |

It passed: nothing lost, nothing in the DLQ, and the oldest message well under 60s. The processor's gain is mostly that it isn't capped at 0.25 vCPU on EKS, so read this as "the move doesn't cost anything", not "EKS is faster". For #27, ingest-api scaled out on CPU long before memory ran short. The operator's network changed address mid-run; edges refused for about a minute caught up afterwards, which is why the peak edge backlog (21,335) is higher than the queue's.

## One-apply check (2026-12-07/08 UTC, after tokens were removed)

The first session since sites stopped using tokens (ADR 0013 amendment 4). It followed the Terraform README from an empty state: the load balancer's wildcard certificate was issued and imported before anything existed, the image repositories were created and the images pushed, and then one `tf apply` created the other 56 resources with mutual TLS on. No second apply was needed.

| Test | Result |
|---|---|
| The load balancer's certificate (`*.us-east-1.elb.amazonaws.com`), checked against step-ca's root | Verified |
| No client certificate | Refused by the load balancer |
| site-b's certificate, sending as site-b | `202` |
| site-b's certificate, sending as site-a | `403` |
| Outage drill (`CLOUD=aws`) | PASS: 545 events piled up in a 2-minute cut, caught up in 17s, all 20 SKUs match |
| 10-site fleet with a 30s outage (`CLOUD=aws`): its sites added through the `ingest-extra-config` secret and an ingest-api redeploy | PASS: 1,505 of 1,505 events in the cloud, everything there 88s after reconnecting |

### Problems running it
- The session paused for about a day after the apply. By then, the load balancer's 24-hour certificate had expired and the Mac's public address had changed. Re-importing into the same ARN (`scripts/aws-tls.sh server-certificate <ARN>`) and an apply with the new `allowed_cidrs` (2 security group rules) fixed both, with no rebuild.
- RDS's automated snapshots were still listed for a few minutes after `destroy`, then went away by themselves.

### Cost
The environment was up about 28 hours, almost all of it idle during the pause: an estimate of $3–4. `terraform destroy` removed all 58 resources, the imported ACM certificate was deleted, and a check found no ECS cluster, RDS instance or snapshot, load balancer, trust store, queue, `site-sync` bucket, secret, repository, parameter, log group or non-default VPC left.

## Local rehearsal results

The stack on Docker Desktop (Apple silicon), on 2026-11-19. One processor with 2 pollers, LocalStack SQS, Postgres 16. These aren't AWS numbers: they show that the tools work and how the system behaves.

**50 sites × 1 scan/s for 300s, with the link cut for 120s after 60s:**

| | |
|---|---|
| Scans acknowledged at the edges | 14,962 |
| Events stored in the cloud | 14,962. **None lost.** Every site was complete, and the complete sequences added up to the acknowledged scans. |
| Peak edge backlog | 6,018 events (about 120s × 50 scans/s) |
| Peak queue depth | 299 messages |
| Peak processor throughput | 227 events/s |
| Edge backlog back to its steady-state peak (132) | 55s after reconnecting |

The reconnect shows ADR 0006's jitter doing its job. At reconnect, all 50 sites were backing off at the 60s cap. Over the next minute they came back spread out (4, 26, 42, then 49 of 50 syncing in successive 15-second samples) rather than all at once. That's why catch-up took about the backoff cap (55s) rather than the few seconds the processor alone needed. The queue never held more than a few seconds of work, so locally the edge's backoff, not the cloud, sets the catch-up time.

A 5-site trial (20s outage) also passed: 298 of 298 scans stored.

**200 sites × 1 scan/s for 300s, link cut for 120s after 60s** (the AWS site count, to check one JVM can drive it):

| | |
|---|---|
| Scans acknowledged at the edges | 59,989, with no failed scans. One JVM sustained 200 sites at the full rate. |
| Events stored in the cloud | 59,989. **None lost**, and every site was complete. |
| Peak edge backlog | 23,929 events |
| Peak queue depth | 1,251 messages |
| Peak processor throughput | 912 events/s |
| Edge backlog back to its steady-state peak (424) | 57s after reconnecting |

The same as at 50 sites: catch-up took about the backoff cap, and the processor kept up. AWS will show whether that holds on `db.t4g.micro` and a 0.25 vCPU processor.

The rehearsal script was also checked for the AWS scenarios' new options, locally: a 5-site run with its own prefix and kept state, then a second run continuing the same sites with `COUNTED_PERCENT=0`. The sites carried on their sequence numbers with no gap.
