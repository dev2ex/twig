-- Shared Android schema v9; one optional server-only reuse hint column.
PRAGMA user_version=9;
PRAGMA application_id=1415006535;
CREATE TABLE index_directories (
            id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL UNIQUE, parent_id INTEGER REFERENCES index_directories(id),
            target_id INTEGER REFERENCES index_directories(id),
            is_link INTEGER NOT NULL DEFAULT 0,
            excluded_from_parent INTEGER NOT NULL DEFAULT 0,
            rules_excluded INTEGER NOT NULL DEFAULT 0,
            name TEXT NOT NULL, size_bytes INTEGER, mtime_ms INTEGER, present INTEGER NOT NULL DEFAULT 1,
            seen_run INTEGER NOT NULL DEFAULT 0, refresh_run INTEGER,
            listing_state INTEGER NOT NULL DEFAULT 0, scan_state INTEGER NOT NULL DEFAULT 0, listed_ms INTEGER,
            interrupted INTEGER NOT NULL DEFAULT 0, known_changed INTEGER NOT NULL DEFAULT 0,
            total_files INTEGER NOT NULL DEFAULT 0, total_dirs INTEGER NOT NULL DEFAULT 0,
            total_bytes INTEGER NOT NULL DEFAULT 0, unknown_sizes INTEGER NOT NULL DEFAULT 0,
            unsupported_entries INTEGER NOT NULL DEFAULT 0, skipped_dirs INTEGER NOT NULL DEFAULT 0,
            direct_leaves INTEGER NOT NULL DEFAULT 0, direct_bytes INTEGER NOT NULL DEFAULT 0,
            direct_unknown INTEGER NOT NULL DEFAULT 0, direct_dirs INTEGER NOT NULL DEFAULT 0,
            direct_files INTEGER NOT NULL DEFAULT 0, direct_unsupported INTEGER NOT NULL DEFAULT 0,
            portable_signature TEXT);
CREATE INDEX index_directory_parent ON index_directories(parent_id,present);
CREATE INDEX index_directory_target ON index_directories(target_id);
CREATE TABLE index_entries (
            directory_id INTEGER NOT NULL REFERENCES index_directories(id) ON DELETE CASCADE,
            name TEXT NOT NULL, display_name TEXT, kind INTEGER NOT NULL CHECK(kind<>1),
            size_bytes INTEGER, mtime_ms INTEGER, seen_run INTEGER NOT NULL, known_changed INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(directory_id,name)) WITHOUT ROWID;
-- Keep reuse snapshots independent of the number of regular files.
CREATE INDEX portable_symlinks ON index_entries(directory_id,name) WHERE kind=2;
CREATE TABLE index_records (
            directory_id INTEGER PRIMARY KEY REFERENCES index_directories(id), run_id INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL,
            traversal_done INTEGER NOT NULL DEFAULT 0);
