ALTER TABLE app_commands ADD owner_source VARCHAR(10) DEFAULT 'SNAPSHOT' NOT NULL;
ALTER TABLE app_commands ADD updated_at TIMESTAMP NULL;
COMMENT ON COLUMN app_commands.owner_source IS 'Where the ownership is from: SNAPSHOT (client.appCommands), EVENT (commands_changed) or INDEX';
COMMENT ON COLUMN app_commands.updated_at IS 'When the ownership was last changed';
