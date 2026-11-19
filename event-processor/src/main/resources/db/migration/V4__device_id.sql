-- SPEC 6.4: which scanner sent each event, for auditing. Null for events from before device keys.
ALTER TABLE inventory_event ADD COLUMN device_id text;
