# ADR 0020: A golden set the model didn't write

- **Status:** Accepted (the hand-written cases are not in yet)
- **Date:** 2026-12-10
- **Spec:** sections 8 (M8.5), 9.18

## Context

The eval grades intake against a golden set of documents, each with the right SKU and quantity for every line. The quickest way to get hundreds of realistic packing slips is to ask an LLM to write them.

But test data written by a model tends to share that model's blind spots. It phrases things the way the model expects, avoids the ambiguities that trip the model up, and its "expected answers" are only as right as the model that wrote them. An eval built that way can pass while the system still fails on real slips.

## Decision

The golden set has two parts, and no model writes either.

1. **A seeded generator** (`intake-service/evals/generate.ts`, `npm run golden`) writes 80 synthetic documents from the catalog with a fixed seed, so it produces the same set every time. It varies headers and footers (dates, PO numbers, freight, tax and totals), abbreviations, typos, word order, capitals, units, cases and dozens, and items with no catalog match. Each expected SKU and quantity comes from what the script chose to write, never from intake's own parsing or matching code, so the set can grade that code.
2. **Hand-written hard cases** cover what a generator won't think of: messy real-world phrasing, near-miss products, conflicting pack sizes, and lines that look like products but aren't. These are not written yet; the first runs used the 80 generated cases only.

Each case records the expected lines and fields, and the report says how many of each kind it ran.

### Rejected: model-written cases

They're fast to make, but the eval would partly measure how well the model agrees with itself.

## Why anyone would care in real life

- **The eval's numbers mean something.** "0 false accepts in 320 lines" is only reassuring if the lines weren't chosen, even unknowingly, to be easy for the model.
- **Runs are comparable.** A fixed seed means the same cases every run, so a change in the numbers comes from the code, the prompt or the model, not from new test data.
- **The hand-written cases set the threshold.** Until the set has cases that show where errors start, the threshold can't safely come down from its cautious default (ADR 0018).

## Consequences

- **Cost:** less natural variety in phrasing than a model would produce. The hand-written cases are meant to make up some of it.
- **Cost:** a generator to maintain alongside the catalog.
- **Not done yet:** about 20 hand-written cases. Until they exist, the eval shows that intake handles the patterns the generator knows, not that it handles real suppliers' documents.
