# ADR 0023: Each intake implementation owns its schema

- **Status:** Accepted
- **Date:** 2026-12-10
- **Spec:** sections 6.8, 6.9, 9.21

## Context

Both intake implementations (ADR 0022) keep the same tables (`sku_catalog`, `document`, `line`) in the shared Postgres. The TypeScript service migrates schema `intake` with node-pg-migrate. The Kotlin service uses Flyway, like the rest of the JVM services.

Each migration tool keeps its own history table, which records which migrations have run. Two tools pointed at one schema each see the other's tables as unexplained changes. A migration from one could then fail on, or quietly undo, the other's.

## Decision

1. **Each implementation has its own schema.** The TypeScript service uses `intake`, and the Kotlin service uses `intake_kt`. Each migrates its own schema at startup with its own tool, and never writes to the other's.
2. **The table layout is kept the same by the spec,** not by shared migration files. Kotlin's `V1__catalog.sql` and `V2__documents.sql` match TypeScript's migrations column for column.
3. **pgvector is installed once per database,** in the schema of whichever service created it first. Each service looks that schema up in `pg_extension` and adds it to its search path after its own. Then either service can start first, and neither one writes to the other's schema. Tests cover both start orders.
4. **Each seeds its own catalog.** The Kotlin service embeds and writes any SKU that's missing from its table or different from the seed, so it needs no separate seed step. Vectors from one implementation are never mixed with the other's.

### Rejected: one schema, one migration tool for both

Making one tool own both would tie the releases together. A Kotlin-only deployment would need Node to migrate, or the reverse. Each implementation should be deployable on its own.

### Rejected: one schema, two tools with separate history tables

This works until a migration in one implementation changes a table the other one relies on. Then the failure shows up at run time, in the other service.

## Why anyone would care in real life

- **A team can deploy either one alone,** with nothing from the other runtime: no Node in a JVM-only deployment, and no Flyway in a Node one.
- **Switching won't break the database.** Turning on the Kotlin service in a database where the TypeScript one has run leaves the TypeScript schema untouched, so switching back is still possible.
- **No mixed vectors.** Nearest-neighbor search compares only vectors made by the same code, so a small numeric difference between the two embedders can't change which SKUs a line is matched to.

## Consequences

- **Cost:** switching a running deployment starts from an empty schema. Documents, review history and receipts stay in the old one. Before switching, let the old service's READY receipts be applied (SPEC 6.9).
- **Cost:** the two migration sets can drift. The spec, and a review of both whenever a table changes, are the only things keeping them the same.
- **Cost:** the catalog is stored and embedded twice in a database where both have run.
