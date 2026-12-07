CREATE TABLE IF NOT EXISTS scope_catalog (name VARCHAR(50) PRIMARY KEY, content TEXT NOT NULL, fetched_at TIMESTAMP NOT NULL);
COMMENT ON COLUMN scope_catalog.name IS 'Where the list comes from (currently only ''slack_docs'')';
COMMENT ON COLUMN scope_catalog.content IS 'The list of scopes as JSON (name, description, token_types)';
COMMENT ON COLUMN scope_catalog.fetched_at IS 'When the list was fetched';
