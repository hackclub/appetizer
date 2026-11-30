CREATE TABLE IF NOT EXISTS app_config_snapshot (app_id VARCHAR(20) PRIMARY KEY, request_id VARCHAR(20) NOT NULL, snapshot TEXT NOT NULL, pending_snapshot TEXT NULL, checked_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);
COMMENT ON COLUMN app_config_snapshot.app_id IS 'The app id';
COMMENT ON COLUMN app_config_snapshot.request_id IS 'The approved request this configuration belongs to (changes are reported in its thread)';
COMMENT ON COLUMN app_config_snapshot.snapshot IS 'The last known (and reported) configuration as JSON';
COMMENT ON COLUMN app_config_snapshot.pending_snapshot IS 'A changed configuration that was seen once, it is reported when it is seen a second time';
COMMENT ON COLUMN app_config_snapshot.checked_at IS 'When the app was last checked';
COMMENT ON COLUMN app_config_snapshot.updated_at IS 'When the snapshot was last changed';
