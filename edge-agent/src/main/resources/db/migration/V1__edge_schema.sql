-- SQLite. Micronaut Data stores UUIDs and JSON as text and timestamps as epoch milliseconds.

-- Local on-hand per SKU. Updated in the same transaction as the outbox write.
CREATE TABLE local_inventory (
    sku         TEXT    PRIMARY KEY,
    on_hand     INTEGER NOT NULL,
    updated_at  TIMESTAMP NOT NULL
);

-- Transactional outbox: every scan event, waiting for the sync worker.
CREATE TABLE outbox (
    event_id    TEXT    PRIMARY KEY,
    site_seq    INTEGER NOT NULL UNIQUE,
    payload     TEXT    NOT NULL,
    created_at  TIMESTAMP NOT NULL,
    sent_at     TIMESTAMP
);

-- One row holding the next siteSeq to assign. Incremented first inside the scan transaction.
-- The transaction holds SQLite's single write lock, so scans run one at a time and the
-- sequence stays gapless.
CREATE TABLE site_sequence (
    id        INTEGER PRIMARY KEY CHECK (id = 1),
    next_seq  INTEGER NOT NULL
);

INSERT INTO site_sequence (id, next_seq) VALUES (1, 1);
