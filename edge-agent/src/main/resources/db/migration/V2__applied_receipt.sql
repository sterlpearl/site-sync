-- Receipts from intake-service already applied as RECEIVED scans (SPEC 6.1, M8). Written in the
-- same transaction as the scan, so a receipt pulled twice is applied once.
CREATE TABLE applied_receipt (
    receipt_id  TEXT      PRIMARY KEY,
    event_id    TEXT      NOT NULL,
    applied_at  TIMESTAMP NOT NULL
);
