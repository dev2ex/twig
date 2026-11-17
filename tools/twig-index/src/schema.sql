-- Mirrors the Twig development cache schema; portable metadata is separate.
PRAGMA user_version = 3;
CREATE TABLE index_state (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, mutation_seq INTEGER NOT NULL);

INSERT INTO index_state VALUES (1,0,0);

CREATE TABLE index_entries (
            entry_key TEXT NOT NULL, born_rev INTEGER NOT NULL, dead_rev INTEGER,
            parent_key TEXT, path TEXT NOT NULL, name TEXT NOT NULL, kind INTEGER NOT NULL,
            size_bytes INTEGER, mtime_ms INTEGER, metadata_rev INTEGER NOT NULL,
            listing_rev INTEGER NOT NULL DEFAULT 0, listing_state INTEGER NOT NULL DEFAULT 0,
            scan_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER, interrupted INTEGER NOT NULL DEFAULT 0,
            known_changed INTEGER NOT NULL DEFAULT 0,
            total_files INTEGER NOT NULL DEFAULT 0, total_dirs INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER NOT NULL DEFAULT 0, unknown_sizes INTEGER NOT NULL DEFAULT 0,
            unsupported_entries INTEGER NOT NULL DEFAULT 0, skipped_dirs INTEGER NOT NULL DEFAULT 0,
            direct_leaves INTEGER NOT NULL DEFAULT 0, direct_bytes INTEGER NOT NULL DEFAULT 0,
            direct_unknown INTEGER NOT NULL DEFAULT 0, direct_dirs INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(entry_key,born_rev));

CREATE UNIQUE INDEX index_entry_current ON index_entries(entry_key) WHERE dead_rev IS NULL;

CREATE INDEX index_entry_parent ON index_entries(parent_key,born_rev,dead_rev);

CREATE TABLE index_attempts (
            id INTEGER PRIMARY KEY AUTOINCREMENT, root_key TEXT NOT NULL UNIQUE,
            start_revision INTEGER NOT NULL, start_mutation INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL);

CREATE TABLE index_staging (
            job_id INTEGER NOT NULL REFERENCES index_attempts(id) ON DELETE CASCADE,
            entry_key TEXT NOT NULL, parent_key TEXT, path TEXT NOT NULL, name TEXT NOT NULL,
            kind INTEGER NOT NULL, size_bytes INTEGER, mtime_ms INTEGER, depth INTEGER NOT NULL,
            listing_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER,
            PRIMARY KEY(job_id,entry_key));

CREATE INDEX index_stage_parent ON index_staging(job_id,parent_key);

CREATE TABLE index_tombstones (entry_key TEXT PRIMARY KEY, revision INTEGER NOT NULL);

CREATE TABLE portable_metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);

-- Optional incremental hints; absent hints always require a live listing.
CREATE TABLE portable_directories (entry_key TEXT PRIMARY KEY, signature TEXT NOT NULL);
CREATE INDEX portable_entry_parent_key ON index_entries(parent_key,entry_key);
CREATE INDEX portable_directory_children ON index_entries(parent_key,entry_key) WHERE kind IN (1,2);
