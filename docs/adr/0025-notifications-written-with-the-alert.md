# ADR 0025: Notifications are written with the alert and sent from a table

- **Status:** Accepted
- **Date:** 2026-12-12
- **Spec:** section 6.5 (Notifications), 9.23

## Context

Alerts ([ADR 0008](0008-alerts-evaluated-in-the-processor.md)) fire and resolve in Postgres and show in a log line and a view, which only helps someone who looks. Phase 2 sends them to people. The channel is Microsoft Teams, through a Workflows webhook: Office 365 connector webhooks were retired in May 2026, and Workflows is Microsoft's replacement. It takes an Adaptive Card by HTTP POST, throttles more than four requests a second, and limits a message to 28 KB.

A notification has to:

- go out once per fire and once per resolve, not on every check;
- survive a crash or restart between "the alert fired" and "the message went out";
- not be posted twice by two processors;
- not hold up alert checks when Teams is slow or down;
- arrive in order: a RESOLVED never before its FIRED.

## Decision

The check writes an `alert_notification` row (`FIRED` or `RESOLVED`) in the same transaction that changes the alert, the transactional outbox pattern again ([ADR 0005](0005-transactional-outbox-at-the-edge.md)). A notifier in event-processor sends due rows every 5 seconds:

- It claims rows with `FOR UPDATE SKIP LOCKED`, so each row goes to one processor, and skips a row while an earlier row for the same alert is unsent.
- A 2xx marks the row sent. Anything else retries with exponential backoff and full jitter (the edge's `Backoff`, now in `common`), honouring `Retry-After`. After 24 hours a row is given up and logged at ERROR.
- Posts are at least 300 ms apart, and the detail is cut to 1,000 characters.
- With no webhook URL, no rows are written. The URL is never logged; errors keep the status or exception type.

Compose points the URL at a small local `webhook-sink` (one Java file, run by the JDK image the build already uses), so the alerts drill checks that every card arrives without a Teams account.

### Alternatives considered

- **Post from inside the check:** simplest, but a slow Teams would hold the advisory lock and delay every check, and a crash after the commit would lose the message, or a crash before it would leave a message for an alert that never fired.
- **Amazon SNS or EventBridge to a Lambda that posts:** the usual AWS shape, with retries built in. It needs the AWS deployment to run at all, so it can't be tested or drilled locally, and it adds two services for one HTTP call.
- **Alertmanager or CloudWatch alarms:** still the right home in production (ADR 0008). They don't know about these SQL-defined alerts without exporting them as metrics first.
- **Reminders while an alert stays open:** left out on purpose. One message when it starts and one when it ends; the dashboard shows what's open now.

## Consequences

- A crash or a Teams outage delays a card but doesn't lose it.
- Delivery is at least once: if a processor dies between Teams' answer and the commit, that card is sent again. A webhook can't do better without an idempotency key, and Teams Workflows don't take one.
- Cards arrive up to `send-interval` (5 s) after the alert changes.
- Nothing yet watches for given-up rows except the ERROR log line.
- In AWS the URL would come from Secrets Manager, like the database password; that wiring is a later step. Until then, notifications are local only.
