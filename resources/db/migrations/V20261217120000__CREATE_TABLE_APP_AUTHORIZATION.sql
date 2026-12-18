CREATE TABLE IF NOT EXISTS app_authorization (app_id VARCHAR(20), user_id VARCHAR(20), authorized_at BIGINT NULL, CONSTRAINT pk_app_authorization PRIMARY KEY (app_id, user_id));
COMMENT ON COLUMN app_authorization.app_id IS 'The app id';
COMMENT ON COLUMN app_authorization.user_id IS 'The user who authorized the app';
COMMENT ON COLUMN app_authorization.authorized_at IS 'When the user authorized the app (unix seconds, as the marketplace page shows it)';
CREATE INDEX IF NOT EXISTS app_authorization_user_id ON app_authorization (user_id);
CREATE TABLE IF NOT EXISTS app_authorization_check (app_id VARCHAR(20) PRIMARY KEY, checked_at TIMESTAMP NOT NULL);
COMMENT ON COLUMN app_authorization_check.app_id IS 'The app id';
COMMENT ON COLUMN app_authorization_check.checked_at IS 'When the marketplace page of the app was last read successfully';
