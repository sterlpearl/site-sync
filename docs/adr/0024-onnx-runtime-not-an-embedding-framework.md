# ADR 0024: ONNX Runtime and a tokenizer, not an embedding framework

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.8, 6.9, 9.22

## Context

Intake finds candidate SKUs for each document line by embedding the line's description and searching the catalog's embeddings with pgvector. The TypeScript service computes embeddings locally, with transformers.js and all-MiniLM-L6-v2 (384 dimensions). That way the catalog never leaves the machine, and no second API key is needed.

The Kotlin service needs the same embeddings. It doesn't have to produce identical vectors, since each implementation searches only its own (ADR 0023). But it should rank candidates the same way, or the shared eval stops comparing like with like.

## Decision

The Kotlin service runs the same model file, at the same Hugging Face revision, with:

- **ONNX Runtime** to run `model.onnx`;
- **DJL's Hugging Face tokenizer** to read the model's own `tokenizer.json`;
- **our own code** for the last two steps: mean pooling over the tokens, then L2 normalization.

The model files are downloaded at build time from a pinned revision and checked by SHA-256. The Docker image holds them, so the service never downloads at run time.

A test embeds the reference texts in `intake-service/contract/embedding-reference.json` and requires every dimension to be within 1e-4 of the TypeScript embedder's output.

### Rejected: an embedding framework (LangChain4j)

A framework's embedding module would hide the steps that decide what a vector means: tokenization, pooling and normalization. It would bring many dependencies for what is about 40 lines of our own code. A framework upgrade could also change its pooling or normalization without anyone noticing, and the vectors would no longer match the TypeScript service's.

### Rejected: a hosted embeddings API

It would send the catalog and every document line to another service, and need another key and another bill. It would also make the Kotlin service's embeddings differ from the TypeScript service's by design.

## Why anyone would care in real life

- **Supplier documents and the catalog stay on our machines.** No product data goes to an embeddings provider, which matters when a supplier's prices or a customer's catalog are confidential.
- **Matches can't silently change.** The model is pinned by revision and hash, and the pooling code is ours, so a dependency upgrade can't quietly change which SKUs a line matches. The parity test fails first.
- **No per-call cost and no outage risk** for this step: embedding runs in-process and works without a network.

## Consequences

- **Cost:** we own the pooling and normalization code, and the model download and its checks.
- **Cost:** changing the model means changing both implementations, the pinned revision and hashes, and the reference embeddings, then rerunning both evals.
- **Cost:** ONNX Runtime and DJL ship native libraries, which makes the jar larger and limits it to the platforms those libraries support (Linux x86-64 and ARM64, macOS ARM64, Windows x86-64).
- Verified by `EmbedderTest` (parity within 1e-4), and by the first Kotlin eval, whose match precision (100%) and coverage (96.0% at 0.90) are in line with the TypeScript service's (95.7%).
