# ADR 0022: Two intake implementations behind one contract

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.8, 6.9, 9.20

## Context

Intake (SPEC 6.8) reads supplier packing slips with an LLM and turns them into receipts that sites apply as ordinary scans. It was built first in TypeScript (`intake-service/`). The rest of site-sync is Kotlin on the JVM.

Which runtime a team can support decides what it can deploy. A team that runs only JVM services has to learn Node's tooling, security patches and monitoring before it can run a Node service. A Node team faces the same problem with a JVM service. Either way, a useful feature doesn't get deployed because of its runtime.

## Decision

Intake exists twice, in TypeScript (`intake-service/`) and in Kotlin (`intake-kotlin/`). A deployment runs exactly one of them. What makes them the same product is a contract with a single copy, in `intake-service/`:

- **The HTTP APIs:** paths, bodies, status codes, and ports 3000 (operator) and 3001 (site).
- **The prompts and output schemas,** as files. Both send them byte for byte.
- **The user messages** sent with each prompt, described in `prompts/README.md`.
- **The catalog seed, the fake model's fixtures, and the quantity parsing cases,** which both test suites run.
- **Reference embeddings,** which the Kotlin embedder must match to within 1e-4 (ADR 0024).
- **One eval** that grades either implementation over HTTP (`--url --label`), with a baseline per implementation.

In compose, a profile picks one (`COMPOSE_PROFILES=intake-ts` or `intake-kotlin`). Both answer to the network alias `intake-service`, so ingest-api and the edges don't know which one is running. `scripts/drill-intake.sh` passes with either.

### Rejected: one implementation, rewritten when needed

A one-off port has nothing to check it against, so "is the port as good?" stays a matter of opinion. With a shared eval, it's a number. The first runs (2026-12-10, claude-sonnet-5-5, 80 cases, threshold 0.90):

| | TypeScript | Kotlin |
|---|---|---|
| False-accept rate | 0.0% | 0.0% |
| Coverage | 95.7% | 96.0% |
| Review rate | 17.5% | 17.2% |
| Cost per document | $0.0123 | $0.0123 |

The cost is identical because the requests are.

With the 20 hand-written cases added (2026-12-11, 100 cases, 378 lines, threshold 0.90): both 0.0% false accepts; coverage 93.7% (TypeScript) and 94.3% (Kotlin); $0.0117 per document each.

With the 25 supplier-style hand-written cases added (2026-12-12, 125 cases, 629 lines, threshold 0.90): still 0.0% false accepts for both; coverage 70.6% (TypeScript) and 69.7% (Kotlin), review rate about 48%, because most of the new cases' matchable lines went to review; $0.0160 per document each.

### Rejected: share code instead of a contract

The runtimes can't share code. What they can share is data: prompts, schemas, fixtures and test cases. Putting all of it in files, with one owner, is what keeps the two from drifting where it matters.

## Why anyone would care in real life

- **A team can adopt intake without adopting a runtime.** A JVM shop deploys `intake-kotlin` with the tools it already uses for everything else, and a Node shop deploys the original.
- **Switching is low risk.** A team can move from one to the other (for example, when the last Node service is retired) and check with the eval, before switching, that nothing got worse.
- **A prompt change is made once.** Both implementations send the same prompt file, so a fix or a new prompt version reaches both, and the eval grades both against it.

## Consequences

- **Cost:** every behavior change lands twice, in two languages, with two sets of tests.
- **Cost:** the two can drift where the contract doesn't reach, such as timeouts, logging, error messages and edge cases in request validation. One known difference: a review correction with a quantity above the integer column's limit gets a `400` from Kotlin and a `500` from TypeScript.
- **Cost:** a ready PR that touches both implementations, or the shared contract, runs two paid evals (about $1 each).
- If one implementation stops being deployed, delete it rather than leave it to rot.
