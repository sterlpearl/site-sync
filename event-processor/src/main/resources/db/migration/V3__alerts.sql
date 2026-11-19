-- SPEC 6.5: alert state. A row with fired_at null is pending (its condition hasn't held long enough).
CREATE TABLE alert (
    id               bigserial   PRIMARY KEY,
    kind             text        NOT NULL,
    site_id          text,                  -- null for alerts that aren't about one site (DLQ_NOT_EMPTY)
    detail           text        NOT NULL,
    condition_since  timestamptz NOT NULL,  -- when a check first saw the condition
    fired_at         timestamptz,
    resolved_at      timestamptz
);

-- At most one open alert per kind and site.
CREATE UNIQUE INDEX alert_one_open ON alert (kind, COALESCE(site_id, '')) WHERE resolved_at IS NULL;

CREATE VIEW v_active_alerts AS
SELECT kind, site_id, detail, condition_since, fired_at
FROM alert
WHERE fired_at IS NOT NULL AND resolved_at IS NULL;
