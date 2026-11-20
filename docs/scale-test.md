# Scale test plan (issue #10)

Everything so far has run with 2 sites against LocalStack. This plan finds the limits at fleet scale on real AWS:
- the mass reconnect after a regional outage (ADR 0006);
- how SQS redelivery behaves;
- processor throughput;
- the recompute cost as history grows (ADR 0004).

**Status:** the tools are built and rehearsed locally (results below). The AWS run hasn't happened yet. It needs the #8 environment applied, with the owner present.

## Tools

- **`fleet-sim`** (Gradle module): many edge-agents in one JVM. Each site is a full edge-agent application context with its own site ID, token, and SQLite file: the real scan service, outbox, sync worker with backoff and jitter, and heartbeat. Scans go straight to the scan service (no HTTP server), at `--scan-rate` per site. It writes one CSV row a second:
  - `scanned`, `scan_failures`;
  - `unsent` (the total outbox backlog);
  - `sites_backing_off`, `sites_synced_last_10s`.

  It never cuts anything itself. An outage is made from outside while it runs.
- **`scripts/fleet-rehearsal.sh`:** the local rehearsal against the compose stack:
  1. generates the fleet's tokens for this run and restarts ingest-api with them;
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
- the fleet's tokens go into the `ingest-extra-config` secret, and ingest-api is redeployed with them;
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
