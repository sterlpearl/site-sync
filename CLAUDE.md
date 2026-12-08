# CLAUDE.md

## Project

site-sync: multi-site inventory sync in Kotlin and Micronaut. The full design is in `SPEC.md`. Read it before doing anything, and treat it as the source of truth.

## How to work

- Build one milestone at a time, in the order in SPEC.md section 8. Tell me which milestone you're starting.
- After every change, run `./gradlew build`. Don't move on while anything fails.
- A milestone is done only when its "Done when" tests exist and pass. Show me the test output.
- Commit at the end of each milestone with a message like `M3: ingest API with auth, validation, SQS publish`.
- If the spec is wrong or unclear, stop and ask. Don't invent behavior it doesn't describe.

## Code style

- Idiomatic Kotlin: data classes, value classes, coroutines, null safety. No Java-style getters or builders.
- Constructor injection only.
- Configuration in `application.yml`, never hard-coded endpoints, tokens, or queue names.
- Tests use Testcontainers. No mocks for Postgres or SQS.

## intake-service (TypeScript, M8)

- Strict TypeScript, ES modules, no `any`. Validate every model response and request body with zod.
- After every change there, also run `npm ci && npm test` in `intake-service/`.
- Tests use Testcontainers for Postgres (the pgvector image). The LLM is the one thing faked in tests: use the `fake` `LlmClient` (`INTAKE_LLM=fake`). Only the eval suite (`npm run eval`) calls the real model.
- Never put `ANTHROPIC_API_KEY` anywhere but `.env`.

## Never

- Name a real client, city, or company anywhere. Sites are "Site A" and "Site B."
- Commit secrets. Local tokens go in `.env`, which is gitignored; commit `.env.example`.
- Add a dependency the spec doesn't need without asking.
