use crate::Result;
use rusqlite::{params, Connection, OpenFlags, OptionalExtension};
use std::{
    collections::VecDeque,
    fs::{DirEntry, Metadata, ReadDir},
    io,
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

pub(super) struct CachedEntry {
    pub key: String,
    pub name: String,
    pub kind: i64,
    pub mtime: Option<i64>,
}

pub(super) enum Child {
    Live(DirEntry),
    Cached(CachedEntry),
}

pub(super) enum Children {
    Live(ReadDir),
    Cached {
        after: String,
        pending: VecDeque<CachedEntry>,
        finished: bool,
    },
}

impl Children {
    pub fn cached() -> Self {
        Self::Cached {
            after: String::new(),
            pending: VecDeque::new(),
            finished: false,
        }
    }

    pub fn next(
        &mut self,
        previous: Option<&Connection>,
        parent: &str,
    ) -> Result<Option<io::Result<Child>>> {
        match self {
            Self::Live(children) => Ok(children.next().map(|entry| entry.map(Child::Live))),
            Self::Cached {
                after,
                pending,
                finished,
            } => {
                if pending.is_empty() && !*finished {
                    let mut stmt = previous
                        .expect("Cached traversal requires a previous database")
                        .prepare_cached(
                            "SELECT entry_key,name,kind,mtime_ms
                            FROM previous_entries WHERE parent_key=?1 AND entry_key>?2
                            AND kind IN (1,2) AND dead_rev IS NULL ORDER BY entry_key LIMIT 256",
                        )?;
                    let rows = stmt.query_map(params![parent, after.as_str()], |row| {
                        Ok(CachedEntry {
                            key: row.get(0)?,
                            name: row.get(1)?,
                            kind: row.get(2)?,
                            mtime: row.get(3)?,
                        })
                    })?;
                    for row in rows {
                        let entry = row?;
                        // Never turn malformed cached names into filesystem traversal.
                        let expected = format!("{parent}/{}", entry.name);
                        if entry.name.is_empty()
                            || entry.name.contains('/')
                            || entry.name == "."
                            || entry.name == ".."
                            || entry.key != expected
                            || !matches!(entry.kind, 1 | 2)
                        {
                            return Err("Invalid cached directory entry; rerun with --full".into());
                        }
                        pending.push_back(entry);
                    }
                    *finished = pending.len() < 256;
                }
                Ok(pending.pop_front().map(|entry| {
                    after.clone_from(&entry.key);
                    Ok(Child::Cached(entry))
                }))
            }
        }
    }
}

#[derive(Clone, Copy, Default)]
pub(super) struct DirectCounts {
    pub files: i64,
    pub bytes: i64,
    pub unsupported: i64,
}

pub(super) fn direct_counts(previous: &Connection, key: &str) -> Result<DirectCounts> {
    let counts = previous
        .prepare_cached(
            "SELECT total_files - COALESCE((SELECT SUM(total_files) FROM previous_entries
             WHERE parent_key=?1 AND kind IN (1,2)),0), direct_bytes,
             unsupported_entries - COALESCE((SELECT SUM(unsupported_entries) FROM previous_entries
             WHERE parent_key=?1 AND kind IN (1,2)),0)
         FROM previous_entries WHERE entry_key=?1 AND dead_rev IS NULL",
        )?
        .query_row([key], |row| {
            Ok(DirectCounts {
                files: row.get(0)?,
                bytes: row.get(1)?,
                unsupported: row.get(2)?,
            })
        })?;
    if counts.files < 0 || counts.bytes < 0 || counts.unsupported < 0 {
        return Err("Invalid cached counts; rerun with --full".into());
    }
    Ok(counts)
}

#[derive(PartialEq, Eq)]
pub(super) struct Signature {
    fingerprint: String,
    changed_sec: i64,
    changed_nsec: i64,
}

impl Signature {
    pub fn with_context(mut self, context: &str) -> Self {
        self.fingerprint.push_str(context);
        self
    }

    pub fn old_enough(&self, safety_age: Duration) -> bool {
        let Ok(current) = SystemTime::now().duration_since(UNIX_EPOCH) else {
            return false;
        };
        let changed = i128::from(self.changed_sec) * 1_000_000_000 + i128::from(self.changed_nsec);
        (current.as_nanos() as i128) - changed > safety_age.as_nanos() as i128
    }
}

pub(super) fn signature(meta: &Metadata) -> Option<Signature> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let (sec, nsec) = (meta.mtime(), meta.mtime_nsec()).max((meta.ctime(), meta.ctime_nsec()));
        Some(Signature {
            fingerprint: format!("{}:{}:{sec}:{nsec}", meta.dev(), meta.ino()),
            changed_sec: sec,
            changed_nsec: nsec,
        })
    }
    #[cfg(not(unix))]
    {
        let _ = meta;
        None
    }
}

pub(super) fn open_previous(path: &Path) -> Option<Connection> {
    if !path.exists() {
        return None;
    }
    let open = || -> Result<Option<Connection>> {
        let db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
        db.execute_batch("BEGIN")?;
        let compatible: bool = db.query_row(
            "SELECT
            (SELECT value FROM portable_metadata WHERE key='format')='twig-portable-index'
            AND (SELECT value FROM portable_metadata WHERE key='format_version')='1'
            AND (SELECT value FROM portable_metadata WHERE key='incremental_version')='1'",
            [],
            |row| Ok(row.get::<_, Option<bool>>(0)?.unwrap_or(false)),
        )?;
        if !compatible {
            return Ok(None);
        }
        db.prepare("SELECT entry_key,signature FROM portable_directories LIMIT 0")?;
        Ok(Some(db))
    };
    match open() {
        Ok(db) => db,
        Err(error) => {
            eprintln!(
                "twig-index: cannot reuse {}: {error}; scanning live",
                path.display()
            );
            None
        }
    }
}

/// Freeze only directory/link reuse data before the writer mutates the main tables.
/// TEMP tables are private to this connection and do not change the published schema.
pub(super) fn snapshot(db: &Connection) -> Result<()> {
    db.execute_batch(
        "CREATE TEMP TABLE previous_entries AS
         SELECT e.entry_key,e.parent_key,e.name,e.kind,e.mtime_ms,e.total_files,
                e.direct_bytes,e.unsupported_entries,e.dead_rev,e.listing_state,
                e.known_changed,
                CASE WHEN (SELECT value FROM portable_metadata WHERE key='excludes_version')='1'
                     THEN d.signature ELSE NULL END AS signature
         FROM index_entries e LEFT JOIN portable_directories d ON d.entry_key=e.entry_key
         WHERE e.kind IN (1,2) AND e.dead_rev IS NULL;
         CREATE UNIQUE INDEX temp.previous_entry_key ON previous_entries(entry_key);
         CREATE INDEX temp.previous_entry_parent ON previous_entries(parent_key,entry_key);",
    )?;
    Ok(())
}

pub(super) fn reusable(
    previous: Option<&Connection>,
    key: &str,
    current: Option<&Signature>,
    safety_age: Duration,
) -> Result<bool> {
    let (Some(previous), Some(current)) = (previous, current) else {
        return Ok(false);
    };
    if !current.old_enough(safety_age) {
        return Ok(false);
    }
    let saved: Option<String> = previous
        .prepare_cached(
            "SELECT signature FROM previous_entries
         WHERE entry_key=?1 AND dead_rev IS NULL
         AND kind=1 AND listing_state=1 AND known_changed=0",
        )?
        .query_row([key], |row| row.get::<_, Option<String>>(0))
        .optional()?
        .flatten();
    Ok(saved.as_deref() == Some(&current.fingerprint))
}

pub(super) fn save_signature(db: &Connection, key: &str, signature: &Signature) -> Result<()> {
    db.prepare_cached(
        "INSERT INTO portable_directories VALUES (?1,?2)
         ON CONFLICT(entry_key) DO UPDATE SET signature=excluded.signature
         WHERE signature!=excluded.signature",
    )?
    .execute(params![key, signature.fingerprint])?;
    Ok(())
}
