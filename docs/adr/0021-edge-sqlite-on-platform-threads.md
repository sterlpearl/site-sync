# ADR 0021: Edge SQLite work on platform threads, with no in-process write lock (for now)

- **Status:** Accepted
- **Date:** 2026-12-09
- **Spec:** section 6.1

## Context

The edge-agent's scan, inventory and sync-status controllers ran on `TaskExecutors.BLOCKING`, which on JDK 25 means virtual threads. Many virtual threads share a few carrier threads, one per core, and a virtual thread normally gives up its carrier while it waits.

SQLite allows one writer at a time. A writer that finds the lock taken doesn't wait on anything Java can see: the driver's native code sleeps and retries until it gets the lock or `busy_timeout` (10s) runs out. A virtual thread in native code can't give up its carrier.

So with more waiting scans than cores, every carrier could be held by a scan waiting for the lock. If the scan holding the lock had parked for a moment (here, Micronaut loading classes on first use), it was runnable but had no carrier, so it couldn't finish and release the lock. Every scan stalled until one hit the busy timeout and returned `500`.

`ConcurrentScanTest` (16 threads) failed this way on every CI run from 2026-12-09 07:49 UTC: 4-core runners, 21 minutes for a test that takes 3.5s locally. Thread dumps showed all 4 carriers in `NativeDB.step` and the lock holder runnable with no carrier. A small edge box with a few scanners could hit the same stall in production.

## Decision

1. **Controllers that touch SQLite run on `TaskExecutors.IO` (platform threads).** A waiting scan then holds only its own thread, and the lock holder always has one to finish on. Background workers already ran on platform threads (coroutines on the IO dispatcher).
2. **The edge-agent tests run with one virtual-thread carrier** (`jdk.virtualThreadScheduler.parallelism=1`). If SQLite work moves back to virtual threads, `ConcurrentScanTest` stalls on any machine, not only on some CI runners.
3. **No in-process write lock, for now.** SQLite's own lock and `busy_timeout` still order the writers.

### Rejected: longer timeouts

Raising the test client's read timeout and SQLite's `busy_timeout` to 60s (PR #49) treated the symptom. The stalls lasted longer, and the test still failed.

### Deferred: a Java lock around every write

A fair Java lock (for example `ReentrantLock(true)`) taken before each write transaction would queue writers in Java instead of in SQLite's retry loop. Waiting virtual threads would give up their carriers, scans would be served in arrival order, and SQLite would never see two writers, so the busy timeout could never fail a scan.

It adds no speed, because SQLite already writes one at a time. What it adds is a guarantee that a scan never fails just because other writes were queued ahead of it. With platform threads, that only happens if the writes ahead take more than 10s in total. A write takes milliseconds, so that needs a very slow disk or thousands of scans at once. Every write path (scans, receipts, marking events sent, pruning) would have to take the lock, or that path loses the guarantee.

#### Why anyone at a site would care

The lock gains no speed and no correctness: sequence numbers and on-hand are already right without it. What it prevents is a valid scan being rejected (a false negative) only because it waited too long.

Without it, when the edge-agent is under unusual strain (a struggling disk, or a big burst of scanning), a worker scans a box, waits several seconds, and gets an error. The scan isn't recorded. Nothing already recorded is lost, and the error is visible, so usually they just scan again. In real life that means:

- **Most likely: annoyance.** Staff see errors on scans that should have worked, have to redo them, and report the system as flaky.
- **Less likely: a missed item.** If nobody rescans, that item is missing from on-hand until a later count (`COUNTED`) corrects it.

Under normal load neither happens: a write takes milliseconds, so the 10s limit needs thousands of scans queued at once or a very slow disk.

**When to build it:** if a site complains about scan errors under load, or if a later change needs strict arrival-order writes.

## Consequences

- No carrier starvation: the lock holder can always run, so contention costs milliseconds, not a 10s stall and a `500`.
- **Cost:** one platform thread per in-flight request (Micronaut's IO pool grows as needed). At a site's scan rate that's a handful of threads.
- **Cost:** a scan can still fail with `500` if the queue of writes ahead of it takes more than `busy_timeout` (10s). At a site that shows up as an occasional error that staff have to rescan. This is accepted for now (above).
- Any new code that touches SQLite must run on a platform thread. The one-carrier test setting catches the scan path; other paths rely on review and this ADR.
- Verified by `ConcurrentScanTest` with one carrier: it stalled for more than 10 minutes before the change and takes 2.8s after it. CI on PR #51 passed in normal time.
