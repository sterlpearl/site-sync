-- Local on-hand per SKU. Updated in the same transaction as the outbox write.
CREATE TABLE local_inventory (
    sku         VARCHAR                  PRIMARY KEY,
    on_hand     INT                      NOT NULL,
    updated_at  TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Transactional outbox: every scan event, waiting for the sync worker.
CREATE TABLE outbox (
    event_id    UUID                     PRIMARY KEY,
    site_seq    BIGINT                   NOT NULL UNIQUE,
    payload     JSON                     NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    sent_at     TIMESTAMP WITH TIME ZONE
);

-- One row holding the next siteSeq to assign. Incremented inside the scan
-- transaction, so its row lock serializes scans and keeps the sequence gapless.
CREATE TABLE site_sequence (
    id        INT    PRIMARY KEY CHECK (id = 1),
    next_seq  BIGINT NOT NULL
);

INSERT INTO site_sequence (id, next_seq) VALUES (1, 1);
