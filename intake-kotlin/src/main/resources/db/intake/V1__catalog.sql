-- SPEC 6.8, 6.9: the catalog intake matches document lines against, in schema intake_kt. The same
-- table as intake-service's 1_catalog.sql.

-- pgvector exists once per database. When intake-service created it first, it lives in schema intake
-- and this does nothing; the connections' search path finds it there (application.yml).
CREATE EXTENSION IF NOT EXISTS vector SCHEMA intake_kt;

CREATE TABLE sku_catalog (
  sku         text PRIMARY KEY,
  description text NOT NULL,
  unit        text NOT NULL,
  -- Units per supplier case, when the supplier sells it by the case.
  pack_size   integer CHECK (pack_size > 0),
  -- all-MiniLM-L6-v2, mean-pooled and normalized. About 200 rows, so nearest-neighbor queries scan
  -- them all and are exact.
  embedding   vector(384) NOT NULL
);
