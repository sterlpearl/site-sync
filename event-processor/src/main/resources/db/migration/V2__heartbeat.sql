-- SPEC 6.4: heartbeats tell an idle site (recent heartbeat, old last_event_at) from an offline one (both old).
ALTER TABLE site_sync_state
    ADD COLUMN last_heartbeat_at timestamptz,   -- ingest-api's clock when it received the latest heartbeat
    ADD COLUMN edge_highest_seq  bigint;        -- the highest siteSeq the site has reported handing out

-- New columns go last, so the existing view can be replaced in place.
-- not_yet_received: events the site has recorded that the cloud hasn't received yet (its backlog).
CREATE OR REPLACE VIEW v_site_freshness AS
SELECT s.site_id,
       s.complete_through_seq,
       COALESCE(MAX(e.site_seq), 0)                          AS highest_seq_received,
       COALESCE(MAX(e.site_seq), 0) - s.complete_through_seq AS gap,
       s.last_event_at,
       s.last_heartbeat_at,
       s.edge_highest_seq,
       GREATEST(COALESCE(s.edge_highest_seq, 0) - COALESCE(MAX(e.site_seq), 0), 0) AS not_yet_received
FROM site_sync_state s
LEFT JOIN inventory_event e ON e.site_id = s.site_id
GROUP BY s.site_id, s.complete_through_seq, s.last_event_at, s.last_heartbeat_at, s.edge_highest_seq;
