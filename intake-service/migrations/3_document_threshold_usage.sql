-- Up Migration
-- What decided a document, beside its model and prompt version (SPEC 6.8): the auto-accept
-- threshold it was decided at, and the tokens its model calls used, per model, for the evals to
-- price (M8.5). usage is null when the client reported none (the fake model). Documents stored
-- before this migration have neither.

ALTER TABLE document
  ADD COLUMN threshold double precision CHECK (threshold BETWEEN 0 AND 1),
  ADD COLUMN usage     jsonb;

-- Down Migration
ALTER TABLE document DROP COLUMN usage, DROP COLUMN threshold;
