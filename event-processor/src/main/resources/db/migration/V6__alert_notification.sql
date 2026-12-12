-- SPEC 6.5 notifications: one row per alert that fires or resolves, written in the same transaction
-- as the change, and sent to Teams by the notifier. Only written when a webhook URL is set.
CREATE TABLE alert_notification (
    id               bigserial   PRIMARY KEY,
    alert_id         bigint      NOT NULL REFERENCES alert (id) ON DELETE CASCADE,
    event            text        NOT NULL CHECK (event IN ('FIRED', 'RESOLVED')),
    created_at       timestamptz NOT NULL DEFAULT now(),
    attempts         int         NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL DEFAULT now(),
    last_error       text,                  -- status or exception type of the last failure, never the URL
    sent_at          timestamptz,
    given_up_at      timestamptz,
    UNIQUE (alert_id, event)
);

-- The notifier's question: what is due and not yet done?
CREATE INDEX alert_notification_due ON alert_notification (next_attempt_at) WHERE sent_at IS NULL AND given_up_at IS NULL;
