# ADR 0018: Set the threshold by false accepts, not accuracy

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.8, 8 (M8.5), 9.16

## Context

For each document line, the model picks a catalog SKU (or none) with a confidence from 0 to 1. A line whose confidence is at or above `INTAKE_AUTO_ACCEPT_THRESHOLD`, and whose quantity computed cleanly, becomes READY with no person involved. Every other line waits for review.

The two kinds of mistake cost very different amounts:

- **A false accept,** where a wrong SKU or quantity is made READY, changes a site's inventory and nobody notices. It shows up weeks later as a stock count that doesn't match, with nothing pointing to where it came from.
- **A line sent to review** that was actually right costs a person a few seconds.

Overall accuracy treats these as the same, so tuning for it would accept some silent errors to save some reviews.

## Decision

1. **The false-accept rate sets the threshold.** The eval (M8.5) runs the service at threshold 0, so every line comes back with its confidence. It then sweeps the threshold from 0.50 to 0.95 and reports the review rate, false-accept rate and coverage at each step. The candidate is the lowest review rate that keeps false accepts under 1%.
2. **The sweep recommends; it doesn't decide.** With no false accepts in a few hundred lines, the most the data says is that the rate is probably under 1%. A threshold below the lowest one where any false accept appeared is a guess. So the default stays above that range until the golden set shows where errors start (ADR 0020).
3. **CI gates on it.** A PR fails if more than 1% of lines are accepted wrongly, or if coverage drops more than 3 points below the committed baseline.

The first runs (2026-12-10, claude-sonnet-5-5, 80 generated cases, 320 lines) found no false accepts at any threshold. The sweep recommended 0.55 (TypeScript) and 0.80 (Kotlin). The default is **0.90**. Compared with 0.95, it cuts the review rate from 28% to about 17.5% and raises coverage from 83% to about 96%, without leaning on the untested low end.

With the 20 hand-written cases added (2026-12-11, 100 cases, 378 lines) there were still no false accepts at any threshold, and the sweep recommended 0.80 for both implementations. Since the set still doesn't show where errors start, the default stays 0.90.

With 25 supplier-style hand-written cases added (2026-12-12, 125 cases, 629 lines), still no false accepts at any threshold. The sweep now recommends 0.60 (coverage 79% there against 70% at 0.90), but the rule above hasn't changed: the default stays 0.90.

## Why anyone would care in real life

- **Inventory stays trustworthy.** The thing that hurts a business is a wrong number nobody questions. A threshold tuned against false accepts keeps those rare, at the price of some extra review.
- **The trade-off is visible.** The report shows exactly how much review each threshold buys, so someone running a site can choose to review more for safety, or less for speed, with numbers in front of them.
- **A model upgrade can't quietly make things worse.** If a new model is more confident and more wrong, the false-accept gate fails the PR before it ships.

## Consequences

- **Cost:** more human review than a threshold tuned for overall accuracy. Today about 1 line in 6 goes to a person.
- **Cost:** the threshold is only as good as the golden set. Until it has hard cases, 0.90 is a cautious default, not a measured optimum.
- A line with no match always goes to review, whatever its confidence: a person may know the SKU.
