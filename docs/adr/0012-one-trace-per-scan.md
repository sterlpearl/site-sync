# ADR 0012: One trace per scan, with the batch as a link

- **Status:** Accepted
- **Date:** 2026-11-19
- **Spec:** sections 5 and 6.7

## Context

Following one scan from the edge through ingest-api, SQS, and the processor into Postgres meant searching each service's logs for its `eventId` (issue #9). Tracing has to cross two gaps that normal HTTP tracing doesn't cover:

- **Time and batching at the edge.** A scan is acknowledged at once, but it reaches the cloud later, possibly hours later after an outage, inside a batch of up to 500 other scans.
- **The queue.** SQS isn't HTTP, so trace context has to travel in the message.

## Why you'd care

When a store says "we scanned that delivery, but HQ doesn't show it", support can look up that one scan and see where it got to: still waiting at the store, queued, or failed on its way into the database. The scan's response includes its trace ID, so the store can quote it. Without this, answering means searching each service's logs by hand for that scan.

## Decision

OpenTelemetry through Micronaut's tracing module (`micronaut-tracing-opentelemetry-http`, exporting OTLP), in all three services. Export is off unless `otel.traces.exporter` is set, so an edge with no collector exports nothing.

**A trace follows one scan, not one request.**
1. The edge's `POST /scans` server span is the root. Its context is stored in the event as an optional `traceparent` field, so it waits in the outbox with the event and travels in the batch.
2. Each batch request to ingest-api is its own trace.
3. ingest-api starts a `PRODUCER` span per event. Its parent is the event's `traceparent`, and it links to the batch request. The span's context goes on the SQS message as a `traceparent` attribute, and the event body is published without the field.
4. event-processor starts a `CONSUMER` span from that attribute, with a child span around the Postgres transaction.

A missing or malformed `traceparent` starts a new trace. It never fails the event.

Context goes into SQS by hand (a few lines with `W3CTraceContextPropagator`), not through the OpenTelemetry AWS SDK instrumentation. That would be another dependency, and it traces SDK calls rather than our events.

Locally, compose runs Jaeger (`jaegertracing/jaeger:2.22.0`), and every service exports to it. The end-to-end test runs Jaeger too, and reads the trace back from its API.

### Alternatives considered

- **One trace per batch** (only HTTP and SQS spans, with events as attributes): no change to the event contract, but one trace holds up to 500 scans and the scan request isn't in it. Finding one scan would mean searching attributes, which is the problem we started with.
- **The OpenTelemetry Java agent:** no code, but it can't know that a scan and its later batch belong together, it's harder to test, and coroutine context is less reliable.

## Consequences

- One scan is one connected trace across edge-agent, ingest-api, and event-processor. The end-to-end test asserts this against real services and Jaeger.
- **Cost:** the event contract has a field that exists only for tracing. It's optional, never stored in Postgres, and left out of the SQS body.
- **Cost:** a producer span per event at ingest-api, up to 500 per batch. Every span is kept (no sampling), which is fine locally. A deployment should sample.
- A trace can span hours. A scan made during an outage shows its publish and process spans long after the scan span. That gap is the outage, and it's visible.
- The edge returns `traceparent` in the scan response, so a scanner or support person can look the scan up.
