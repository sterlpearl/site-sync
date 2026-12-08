-- Up Migration
-- SPEC 6.8. The catalog intake matches document lines against. The document and line tables
-- come with the steps that use them (M8.2 to M8.4).

-- In schema intake, with everything else here: intake-service's connections use search_path=intake,
-- so the vector type and its operators resolve.
CREATE EXTENSION IF NOT EXISTS vector SCHEMA intake;

CREATE TABLE sku_catalog (
  sku         text PRIMARY KEY,
  description text NOT NULL,
  unit        text NOT NULL,
  -- Units per supplier case, when the supplier sells it by the case.
  pack_size   integer CHECK (pack_size > 0),
  -- all-MiniLM-L6-v2, mean-pooled and normalized. About 200 rows, so nearest-neighbor queries scan
  -- them all and are exact; an HNSW index would only make them approximate.
  embedding   vector(384) NOT NULL
);

-- Down Migration
DROP TABLE sku_catalog;
DROP EXTENSION vector;
