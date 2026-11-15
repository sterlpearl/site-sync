-- Every event ever accepted. event_id is the dedupe key; (site_id, site_seq) must be unique too,
-- so a site that reuses a sequence number with a different event fails loudly.
CREATE TABLE inventory_event (
    event_id     uuid        PRIMARY KEY,
    site_id      text        NOT NULL,
    site_seq     bigint      NOT NULL,
    sku          text        NOT NULL,
    type         text        NOT NULL,
    quantity     int         NOT NULL,
    occurred_at  timestamptz NOT NULL,
    received_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (site_id, site_seq)
);
CREATE INDEX ON inventory_event (site_id, sku, site_seq);

-- Current on-hand per site and SKU, recomputed from the events after each new one.
CREATE TABLE inventory_level (
    site_id     text,
    sku         text,
    on_hand     int         NOT NULL,
    as_of_seq   bigint      NOT NULL,
    updated_at  timestamptz NOT NULL,
    PRIMARY KEY (site_id, sku)
);

-- How far each site's sequence is complete, with no gaps.
-- last_event_at is the cloud's clock when it last stored a new event for the site.
CREATE TABLE site_sync_state (
    site_id               text PRIMARY KEY,
    complete_through_seq  bigint NOT NULL DEFAULT 0,
    last_event_at         timestamptz
);

-- On-hand per SKU across all sites.
CREATE VIEW v_on_hand_by_sku AS
SELECT sku, SUM(on_hand) AS on_hand
FROM inventory_level
GROUP BY sku;

-- Per site: how far the sequence is complete, the highest sequence received, and the gap between them.
-- A gap above zero means events are missing; an old last_event_at means the site is quiet or offline.
CREATE VIEW v_site_freshness AS
SELECT s.site_id,
       s.complete_through_seq,
       COALESCE(MAX(e.site_seq), 0)                          AS highest_seq_received,
       COALESCE(MAX(e.site_seq), 0) - s.complete_through_seq AS gap,
       s.last_event_at
FROM site_sync_state s
LEFT JOIN inventory_event e ON e.site_id = s.site_id
GROUP BY s.site_id, s.complete_through_seq, s.last_event_at;
