# ADR 0019: Arithmetic and IDs in code, not in the model

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.8, 9.17

## Context

A packing slip says things like "2 cases of 12" or "3 dz". The quantity a site should receive depends on the catalog's unit: 24 if the catalog counts each item, 2 if it counts cases. Models read text well and can do this arithmetic most of the time. But when they slip, the wrong answer looks just as plausible as a right one.

Retries need stable names. If a request times out and is sent again, or a site pulls the same receipt twice, each step must recognize the work it has already done. A model can't produce the same ID twice reliably.

## Decision

The model reads, and code does everything else.

1. **Extraction gives text, not numbers.** The model returns each line as `{ rawText, description, count, unit, packSize }`, with the count and pack size as the strings written on the document.
2. **Code computes the quantity** from those strings and the catalog item's unit and pack size, by a small set of rules: the same unit, cases of N, or dozens of an item counted singly. Anything else, or a pack size on the line that contradicts the catalog, sends the line to review instead of guessing.
3. **Code validates every model answer** against the output schema, and also checks what only code can know: the SKU is one of the candidates it was offered, and the confidence is between 0 and 1. Invalid output gets one retry; then the line goes to review.
4. **Code builds the IDs.**
   - `documentId` is the SHA-256 of the site and the whitespace-normalized text, so the same document submitted again finds the first result and creates nothing.
   - `receiptId` is a UUIDv5 of the document ID and the line number, so every retry and every pull names the same receipt.

The quantity rules are shared test data (`contract/quantity-cases.json`), which both implementations' tests run (ADR 0022).

### Rejected: ask the model for the quantity

It would be simpler, and right most of the time. But a wrong quantity with high confidence is exactly the silent error ADR 0018 is about, and nothing would catch it.

## Why anyone would care in real life

- **Quantities are right or flagged, never quietly wrong.** "2 cases of 12" is 24 because code says so. A slip that code can't interpret goes to a person instead of becoming a guess.
- **Resubmitting is safe.** An operator who pastes the same packing slip twice, or a client that retries after a timeout, gets the first result back. No stock is received twice.
- **The rules can be read and tested.** When someone asks "why did this become 24?", the answer is a few lines of code and a test case, not a model's reasoning.

## Consequences

- **Cost:** more parsing code for units and pack sizes, in both implementations, and a shared list of cases to keep them in step.
- **Cost:** documents written in a way the rules don't cover (for example, unusual units) go to review even when the model read them correctly. New rules are added when the eval or reviewers show they're common.
