-- Documents and their lines (SPEC 6.8, 6.9). The same tables as intake-service's 2_documents.sql
-- and 3_document_threshold_usage.sql, in schema intake_kt.

CREATE TABLE document (
  document_id    text             PRIMARY KEY,  -- SHA-256 of the site and the whitespace-normalized text
  site_id        text             NOT NULL,
  text           text             NOT NULL,
  model          text             NOT NULL,     -- the model(s) that answered, else the one asked
  prompt_version text             NOT NULL,
  threshold      double precision CHECK (threshold BETWEEN 0 AND 1),
  usage          jsonb,                         -- tokens per model; null when the client reports none
  created_at     timestamptz      NOT NULL DEFAULT now()
);

CREATE INDEX document_site ON document (site_id, created_at);

CREATE TABLE line (
  document_id    text             NOT NULL REFERENCES document,
  line_no        integer          NOT NULL CHECK (line_no > 0),
  raw_text       text             NOT NULL,
  extracted      jsonb,                     -- null when the model's reading couldn't be used
  candidates     jsonb            NOT NULL,
  matched_sku    text,
  confidence     double precision CHECK (confidence BETWEEN 0 AND 1),
  quantity       integer          CHECK (quantity > 0),
  decision       text             NOT NULL CHECK (decision IN ('AUTO', 'REVIEW', 'ACCEPTED', 'CORRECTED', 'REJECTED')),
  review_reason  text,
  receipt_id     uuid             NOT NULL UNIQUE,  -- UUIDv5 of document_id and line_no
  receipt_status text             NOT NULL CHECK (receipt_status IN ('NONE', 'READY', 'APPLIED')),
  ready_at       timestamptz,
  decided_at     timestamptz,
  applied_at     timestamptz,
  PRIMARY KEY (document_id, line_no),
  -- A receipt a site can pull always has a SKU and a quantity.
  CHECK (receipt_status = 'NONE' OR (matched_sku IS NOT NULL AND quantity IS NOT NULL AND ready_at IS NOT NULL))
);

CREATE INDEX line_ready ON line (ready_at, receipt_id) WHERE receipt_status = 'READY';
CREATE INDEX line_review ON line (document_id, line_no) WHERE decision = 'REVIEW';
