CREATE TABLE human_import_commands (
    vault_id TEXT NOT NULL,
    namespace_id TEXT NOT NULL,
    principal TEXT NOT NULL,
    command_id TEXT NOT NULL,
    target_hash TEXT NOT NULL,
    page_count INTEGER NOT NULL CHECK(page_count BETWEEN 1 AND 100),
    skipped_count INTEGER NOT NULL CHECK(skipped_count BETWEEN 0 AND 100),
    created_at TEXT NOT NULL,
    PRIMARY KEY(vault_id, namespace_id, principal, command_id),
    FOREIGN KEY(namespace_id) REFERENCES namespaces(namespace_id),
    FOREIGN KEY(vault_id) REFERENCES vaults(vault_id)
);
CREATE TABLE human_import_pages (
    vault_id TEXT NOT NULL,
    namespace_id TEXT NOT NULL,
    principal TEXT NOT NULL,
    command_id TEXT NOT NULL,
    ordinal INTEGER NOT NULL,
    item_id TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision=1),
    PRIMARY KEY(vault_id, namespace_id, principal, command_id, ordinal),
    FOREIGN KEY(vault_id, namespace_id, principal, command_id) REFERENCES human_import_commands(vault_id, namespace_id, principal, command_id),
    FOREIGN KEY(item_id) REFERENCES knowledge_items(item_id)
);
CREATE TRIGGER immutable_human_import_commands_update BEFORE UPDATE ON human_import_commands BEGIN SELECT RAISE(ABORT,'human import receipt is immutable'); END;
CREATE TRIGGER immutable_human_import_commands_delete BEFORE DELETE ON human_import_commands BEGIN SELECT RAISE(ABORT,'human import receipt is immutable'); END;
CREATE TRIGGER immutable_human_import_pages_update BEFORE UPDATE ON human_import_pages BEGIN SELECT RAISE(ABORT,'human import mapping is immutable'); END;
CREATE TRIGGER immutable_human_import_pages_delete BEFORE DELETE ON human_import_pages BEGIN SELECT RAISE(ABORT,'human import mapping is immutable'); END;
