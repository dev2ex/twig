-- Shared Android schema v11; one optional server-only reuse hint column.
PRAGMA user_version=11;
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
            interrupted INTEGER NOT NULL DEFAULT 0,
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
            size_bytes INTEGER, mtime_ms INTEGER, seen_run INTEGER NOT NULL,
            PRIMARY KEY(directory_id,name)) WITHOUT ROWID;
-- Keep reuse snapshots independent of the number of regular files.
CREATE INDEX portable_symlinks ON index_entries(directory_id,name) WHERE kind=2;
CREATE TABLE index_records (
            directory_id INTEGER PRIMARY KEY REFERENCES index_directories(id), run_id INTEGER NOT NULL,
            started_ms INTEGER NOT NULL, finished_ms INTEGER, trigger TEXT NOT NULL, state INTEGER NOT NULL);

-- Keep these inspection views in sync with FileIndexDatabase.
CREATE VIEW index_files AS
SELECT d.path AS directory_path, e.name,
    CASE e.kind
        WHEN 0 THEN 'file'
        WHEN 2 THEN 'symlink'
        WHEN 3 THEN 'special'
        WHEN 4 THEN 'unsupported'
        WHEN 5 THEN 'directory_symlink'
        ELSE 'unknown'
    END AS kind,
    e.size_bytes,
    strftime('%Y-%m-%dT%H:%M:%fZ', e.mtime_ms / 1000.0, 'unixepoch') AS modified_at_utc,
    e.directory_id
FROM index_entries e
JOIN index_directories d ON d.id = e.directory_id;

CREATE VIEW index_folders AS
SELECT d.path, p.path AS parent_path, t.path AS target_path,
    CASE d.listing_state
        WHEN 0 THEN 'unvisited'
        WHEN 1 THEN 'complete'
        WHEN 2 THEN 'partial'
        WHEN 3 THEN 'unreadable'
        ELSE 'unknown'
    END AS listing_state,
    CASE d.scan_state
        WHEN 0 THEN 'unvisited'
        WHEN 1 THEN 'complete'
        WHEN 2 THEN 'interrupted'
        WHEN 3 THEN 'failed'
        ELSE 'unknown'
    END AS scan_state,
    d.total_files, d.total_dirs, d.total_bytes,
    d.present, d.is_link, d.excluded_from_parent, d.rules_excluded,
    d.id AS directory_id, d.parent_id, d.target_id
FROM index_directories d
LEFT JOIN index_directories p ON p.id = d.parent_id
LEFT JOIN index_directories t ON t.id = d.target_id;
