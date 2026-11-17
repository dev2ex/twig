use rusqlite::{params, Connection};
use std::{
    error::Error,
    fs::{self, File, Metadata},
    io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

mod cache;
mod excludes;
use cache::{Child, Children, DirectCounts, Signature};

type Result<T> = std::result::Result<T, Box<dyn Error>>;
const OUTPUT: &str = "twig-index.db";
const TEMP_PREFIX: &str = ".twig-index-";
// Secondary entry indexes are only needed by readers or incremental updates.
const DEFERRED_INDEXES: [&str; 4] = [
    "CREATE INDEX index_entry_parent ON index_entries(parent_key,born_rev,dead_rev);",
    "CREATE UNIQUE INDEX index_entry_current ON index_entries(entry_key) WHERE dead_rev IS NULL;",
    "CREATE INDEX portable_entry_parent_key ON index_entries(parent_key,entry_key);",
    "CREATE INDEX portable_directory_children ON index_entries(parent_key,entry_key) WHERE kind IN (1,2);",
];

pub struct Report {
    pub output: PathBuf,
    pub files: i64,
    pub directories: i64,
    pub bytes: i64,
    pub skipped_errors: u64,
    pub reused_directories: u64,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ProgressSnapshot {
    pub files: u64,
    pub directories: u64,
    pub bytes: u64,
    pub skipped_errors: u64,
    pub reused_directories: u64,
    /// Relative to the selected scan root; "." identifies the root itself.
    pub current_directory: String,
}

/// Counters can be read by a timer even while a filesystem call is blocked.
#[derive(Default)]
pub struct Progress {
    state: Mutex<ProgressSnapshot>,
}

impl Progress {
    pub fn snapshot(&self) -> ProgressSnapshot {
        self.state.lock().unwrap().clone()
    }

    fn set_directory(&self, directory: &str) {
        let mut state = self.state.lock().unwrap();
        if state.current_directory != directory {
            state.current_directory.clear();
            state.current_directory.push_str(directory);
        }
    }

    fn record(&self, kind: i64, size: Option<i64>) {
        let mut state = self.state.lock().unwrap();
        if kind == 0 {
            state.files += 1;
            state.bytes += size.unwrap_or(0) as u64;
        } else if kind == 1 {
            state.directories += 1;
        }
    }

    fn record_reused(&self, counts: DirectCounts) {
        let mut state = self.state.lock().unwrap();
        state.files += counts.files as u64;
        state.bytes += counts.bytes as u64;
        state.reused_directories += 1;
    }
}

struct Frame {
    key: String,
    directory: File,
    reused: bool,
    incremental: bool,
    children: Children,
    partial: bool,
    signature: Option<Signature>,
    cacheable: bool,
    summary: Summary,
    rules: Arc<excludes::Rules>,
    dirty: bool,
}

#[derive(Clone, Copy, Default)]
struct Summary {
    files: i64,
    directories: i64,
    bytes: i64,
    unsupported: i64,
    direct_leaves: i64,
    direct_bytes: i64,
    direct_directories: i64,
    skipped: i64,
    interrupted: bool,
}

impl Summary {
    fn cached(counts: DirectCounts) -> Self {
        Self {
            files: counts.files,
            bytes: counts.bytes,
            unsupported: counts.unsupported,
            direct_leaves: counts.files + counts.unsupported,
            direct_bytes: counts.bytes,
            ..Self::default()
        }
    }

    fn leaf(&mut self, meta: &Metadata) -> Result<()> {
        self.direct_leaves += 1;
        if meta.is_file() {
            let bytes = i64::try_from(meta.len())?;
            self.files += 1;
            self.bytes += bytes;
            self.direct_bytes += bytes;
        } else if !meta.is_symlink() {
            self.unsupported += 1;
        }
        Ok(())
    }

    fn directory(&mut self, child: Self, unreadable: bool) {
        self.files += child.files;
        self.directories += 1 + child.directories;
        self.bytes += child.bytes;
        self.unsupported += child.unsupported;
        self.direct_directories += 1;
        self.skipped += child.skipped + i64::from(unreadable);
        self.interrupted |= child.interrupted;
    }
}

fn timestamp(time: SystemTime) -> Option<i64> {
    i64::try_from(time.duration_since(UNIX_EPOCH).ok()?.as_millis()).ok()
}

fn now() -> Result<i64> {
    timestamp(SystemTime::now()).ok_or_else(|| "System clock outside supported range".into())
}

fn contextual<T>(path: &Path, result: io::Result<T>) -> io::Result<T> {
    result.map_err(|error| path_error(path, error))
}

fn path_error(path: &Path, error: io::Error) -> io::Error {
    io::Error::new(error.kind(), format!("{}: {error}", path.display()))
}

fn utf8(path: &Path) -> Result<&str> {
    path.to_str()
        .ok_or_else(|| format!("Non-UTF-8 path cannot be represented: {}", path.display()).into())
}

fn entry_metadata(path: &Path, directory: Option<&File>) -> io::Result<Metadata> {
    match directory {
        Some(directory) => directory.metadata(),
        None => fs::symlink_metadata(path),
    }
}

fn directory_signature(meta: &Metadata, rules: &excludes::Rules) -> Option<Signature> {
    cache::signature(meta).map(|stamp| stamp.with_context(rules.context()))
}

fn read_excludes(
    parent: &Arc<excludes::Rules>,
    directory: &File,
    path: &Path,
) -> Result<Arc<excludes::Rules>> {
    Ok(contextual(
        &path.join(excludes::FILE_NAME),
        excludes::Rules::read(parent, directory, path),
    )?)
}

fn changed_directory_kind(error: &io::Error) -> bool {
    #[cfg(unix)]
    {
        matches!(error.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP))
    }
    #[cfg(not(unix))]
    {
        error.kind() == io::ErrorKind::NotADirectory
    }
}

fn open_directory(parent: Option<&File>, path: &Path) -> io::Result<File> {
    #[cfg(unix)]
    {
        use std::{
            ffi::CString,
            os::{
                fd::{AsRawFd, FromRawFd},
                unix::ffi::OsStrExt,
            },
        };
        let name = if parent.is_some() {
            Path::new(path.file_name().ok_or(io::ErrorKind::InvalidInput)?)
        } else {
            path
        };
        let name = CString::new(name.as_os_str().as_bytes())?;
        let parent_fd = parent.map_or(libc::AT_FDCWD, AsRawFd::as_raw_fd);
        // SAFETY: name is NUL-terminated and parent remains open throughout the call.
        let fd = unsafe {
            libc::openat(
                parent_fd,
                name.as_ptr(),
                libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: openat returned a fresh descriptor, whose sole owner is this File.
        Ok(unsafe { File::from_raw_fd(fd) })
    }
    #[cfg(not(unix))]
    {
        let _ = parent;
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            fs::OpenOptions::new()
                .read(true)
                .custom_flags(0x02000000)
                .open(path)
        }
        #[cfg(not(windows))]
        File::open(path)
    }
}

fn insert(
    db: &Connection,
    key: &str,
    parent: Option<&str>,
    name: &str,
    meta: &Metadata,
) -> Result<()> {
    // IndexKind ordinals are shared with the development Android schema v3.
    let kind = if meta.is_symlink() {
        2
    } else if meta.is_dir() {
        1
    } else if meta.is_file() {
        0
    } else {
        3
    };
    let size = if kind == 0 {
        Some(i64::try_from(meta.len())?)
    } else {
        None
    };
    insert_values(
        db,
        key,
        parent,
        name,
        kind,
        size,
        meta.modified().ok().and_then(timestamp),
    )
}

#[allow(clippy::too_many_arguments)]
fn insert_values(
    db: &Connection,
    key: &str,
    parent: Option<&str>,
    name: &str,
    kind: i64,
    size: Option<i64>,
    mtime: Option<i64>,
) -> Result<()> {
    db.prepare_cached(
        "INSERT INTO index_entries
         (entry_key,born_rev,parent_key,path,name,kind,size_bytes,mtime_ms,metadata_rev,
          total_files,total_bytes,unsupported_entries)
         VALUES (?1,1,?2,?1,?3,?4,?5,?6,1,?7,?8,?9)
         ON CONFLICT(entry_key,born_rev) DO UPDATE SET
         parent_key=excluded.parent_key,path=excluded.path,name=excluded.name,
         kind=excluded.kind,size_bytes=excluded.size_bytes,mtime_ms=excluded.mtime_ms,
         total_files=CASE WHEN excluded.kind=1 THEN total_files ELSE excluded.total_files END,
         total_bytes=CASE WHEN excluded.kind=1 THEN total_bytes ELSE excluded.total_bytes END,
         unsupported_entries=CASE WHEN excluded.kind=1 THEN unsupported_entries ELSE excluded.unsupported_entries END",
    )?
    .execute(params![
        key,
        parent,
        name,
        kind,
        size,
        mtime,
        i64::from(kind == 0),
        size.unwrap_or(0),
        i64::from(kind == 3)
    ])?;
    Ok(())
}

fn finish_directory(db: &Connection, key: &str, partial: bool, summary: Summary) -> Result<()> {
    db.prepare_cached(
        "UPDATE index_entries SET total_files=?3,total_dirs=?4,total_bytes=?5,
         unsupported_entries=?6,direct_leaves=?7,direct_bytes=?8,direct_dirs=?9,
         skipped_dirs=?10,scan_state=CASE WHEN ?11 THEN 2 ELSE 1 END,
         listing_rev=1,listing_state=CASE WHEN ?12 THEN 2 ELSE 1 END,listed_ms=?2
         WHERE entry_key=?1",
    )?
    .execute(params![
        key,
        now()?,
        summary.files,
        summary.directories,
        summary.bytes,
        summary.unsupported,
        summary.direct_leaves,
        summary.direct_bytes,
        summary.direct_directories,
        summary.skipped,
        summary.interrupted,
        partial
    ])?;
    Ok(())
}

fn finish_frame(
    db: &Connection,
    root: &Path,
    mut frame: Frame,
    progress: &Progress,
    metadata: &mut impl FnMut(&Path, Option<&File>) -> io::Result<Metadata>,
    safety_age: Duration,
) -> Result<(bool, Summary)> {
    if !frame.partial && !frame.reused {
        if let Some(before) = frame.signature.as_ref() {
            let path = root.join(&frame.key);
            match metadata(&path, Some(&frame.directory)) {
                Ok(after) => {
                    if directory_signature(&after, &frame.rules).as_ref() != Some(before) {
                        frame.partial = true;
                        frame.dirty = true;
                        eprintln!(
                            "twig-index: {} changed during scanning; refresh required",
                            path.display()
                        );
                    } else if frame.dirty && frame.cacheable && before.old_enough(safety_age) {
                        cache::save_signature(db, &frame.key, before)?;
                    }
                }
                Err(error) if skippable(&error) => {
                    warn_skipped(progress, &path, &error);
                    frame.partial = true;
                    frame.dirty = true;
                }
                Err(error) => return Err(path_error(&path, error).into()),
            }
        }
    }
    frame.summary.interrupted |= frame.partial;
    if frame.dirty {
        if frame.incremental {
            prune_missing_directories(db, &frame.key)?;
        }
        if frame.partial {
            db.prepare_cached("DELETE FROM portable_directories WHERE entry_key=?1")?
                .execute([&frame.key])?;
        }
        finish_directory(db, &frame.key, frame.partial, frame.summary)?;
    }
    Ok((frame.dirty, frame.summary))
}

fn remove_tree(db: &Connection, key: &str, include_root: bool) -> Result<()> {
    // Both queries finish collecting their keys before modifying the tree.
    for table in ["portable_directories", "index_entries"] {
        db.prepare_cached(&format!(
            "WITH RECURSIVE subtree(entry_key) AS (
                 SELECT ?1 UNION ALL SELECT e.entry_key FROM index_entries e
                 JOIN subtree p ON e.parent_key=p.entry_key)
             DELETE FROM {table} WHERE entry_key IN
                 (SELECT entry_key FROM subtree WHERE ?2 OR entry_key!=?1)"
        ))?
        .execute(params![key, include_root])?;
    }
    Ok(())
}

fn begin_listing(db: &Connection, key: &str, reused: bool) -> Result<()> {
    db.prepare_cached("DELETE FROM portable_directories WHERE entry_key=?1")?
        .execute([key])?;
    if !reused {
        // Keep directory subtrees until each directory is checked or found missing.
        db.prepare_cached("DELETE FROM index_entries WHERE parent_key=?1 AND kind!=1")?
            .execute([key])?;
    }
    Ok(())
}

fn prune_missing_directories(db: &Connection, key: &str) -> Result<()> {
    let missing = {
        let mut stmt = db.prepare_cached(
            "SELECT entry_key FROM index_entries e
            WHERE parent_key=?1 AND kind IN (1,2) AND kind=1 AND NOT EXISTS
            (SELECT 1 FROM visited_directories v WHERE v.entry_key=e.entry_key)",
        )?;
        let rows = stmt.query_map([key], |row| row.get::<_, String>(0))?;
        rows.collect::<std::result::Result<Vec<_>, _>>()?
    };
    for key in missing {
        remove_tree(db, &key, true)?;
    }
    Ok(())
}

fn skippable(error: &io::Error) -> bool {
    matches!(error.kind(), io::ErrorKind::PermissionDenied | io::ErrorKind::NotFound)
        // Linux ESTALE, including aarch64: network mounts can invalidate handles.
        || (cfg!(target_os = "linux") && error.raw_os_error() == Some(116))
}

fn warn_skipped(progress: &Progress, path: &Path, error: &io::Error) {
    progress.state.lock().unwrap().skipped_errors += 1;
    eprintln!("twig-index: skipping {}: {error}", path.display());
}

fn unreadable_directory(db: &Connection, key: &str) -> Result<()> {
    remove_tree(db, key, false)?;
    db.prepare_cached("DELETE FROM portable_directories WHERE entry_key=?1")?
        .execute([key])?;
    db.execute(
        "UPDATE index_entries SET listing_rev=1,listing_state=3,scan_state=3,listed_ms=?2,
         total_files=0,total_dirs=0,total_bytes=0,unsupported_entries=0,skipped_dirs=0,
         direct_leaves=0,direct_bytes=0,direct_dirs=0
         WHERE entry_key=?1",
        params![key, now()?],
    )?;
    Ok(())
}

fn reserved(name: &str) -> bool {
    name == OUTPUT
        || name == "twig-index-error.log"
        || name == "twig-index.db-journal"
        || name == "twig-index.db-wal"
        || name == "twig-index.db-shm"
        || name.starts_with(TEMP_PREFIX)
}

/// Update a compatible index in one rollback-protected transaction without copying it.
/// First/full builds use a temporary replacement. Fatal traversal/database errors preserve
/// the previously published index; inaccessible, missing or stale descendants are skipped.
pub fn generate(directory: &Path) -> Result<Report> {
    generate_with_progress(directory, &Progress::default())
}

pub fn generate_with_progress(directory: &Path, progress: &Progress) -> Result<Report> {
    generate_with_options(directory, progress, false)
}

/// Default updates reuse unchanged direct listings and their stored leaf metadata.
/// Use full_scan to refresh every file's size/time, including in-place changes.
pub fn generate_with_options(
    directory: &Path,
    progress: &Progress,
    full_scan: bool,
) -> Result<Report> {
    generate_impl(
        directory,
        progress,
        full_scan,
        Duration::from_secs(3),
        entry_metadata,
    )
}

fn generate_impl(
    directory: &Path,
    progress: &Progress,
    full_scan: bool,
    safety_age: Duration,
    mut metadata: impl FnMut(&Path, Option<&File>) -> io::Result<Metadata>,
) -> Result<Report> {
    *progress.state.lock().unwrap() = ProgressSnapshot {
        current_directory: ".".into(),
        ..ProgressSnapshot::default()
    };
    let root = contextual(directory, fs::canonicalize(directory))?;
    let root_directory = contextual(&root, open_directory(None, &root))?;
    let meta = contextual(&root, root_directory.metadata())?;
    if !meta.is_dir() {
        return Err(format!("Not a directory: {}", root.display()).into());
    }
    let rules = read_excludes(
        &Arc::new(excludes::Rules::default()),
        &root_directory,
        &root,
    )?;
    let started = now()?;
    let output = root.join(OUTPUT);
    // The probe connection is dropped before opening the writer, avoiding a held read lock.
    let incremental = !full_scan
        && fs::symlink_metadata(&output).is_ok_and(|meta| meta.is_file())
        && cache::open_previous(&output).is_some();
    let temporary = if incremental {
        None
    } else {
        Some(
            tempfile::Builder::new()
                .prefix(TEMP_PREFIX)
                .suffix(".db")
                .tempfile_in(&root)?
                .into_temp_path(),
        )
    };
    let database_path = temporary.as_deref().unwrap_or(&output);
    let mut db = Connection::open(database_path)?;
    db.busy_timeout(Duration::from_secs(5))?;
    // Keep durable rollback journaling and a standalone database after successful close.
    db.execute_batch(
        "PRAGMA journal_mode=DELETE; PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON;",
    )?;
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    if incremental {
        cache::snapshot(&tx)?;
    }
    if incremental {
        tx.execute_batch(
            "DELETE FROM portable_metadata; DELETE FROM index_attempts;
            DELETE FROM index_staging; DELETE FROM index_tombstones;
            CREATE INDEX IF NOT EXISTS portable_directory_children
            ON index_entries(parent_key,entry_key) WHERE kind IN (1,2);",
        )?;
    } else {
        let mut schema = include_str!("schema.sql").to_owned();
        for index in DEFERRED_INDEXES {
            schema = schema.replace(index, "");
        }
        tx.execute_batch(&schema)?;
    }
    tx.execute_batch("CREATE TEMP TABLE visited_directories (entry_key TEXT PRIMARY KEY)")?;
    for (key, value) in [
        ("format", "twig-portable-index".to_string()),
        ("format_version", "1".to_string()),
        ("generator_version", env!("CARGO_PKG_VERSION").to_string()),
        ("root_path", ".".to_string()),
        ("path_encoding", "utf-8-relative-slash".to_string()),
        ("started_ms", started.to_string()),
        ("incremental_version", "1".to_string()),
        ("excludes_version", "1".to_string()),
        (
            "scan_mode",
            if full_scan { "full" } else { "incremental" }.to_string(),
        ),
    ] {
        tx.execute(
            "INSERT INTO portable_metadata VALUES (?1,?2)",
            params![key, value],
        )?;
    }
    insert(&tx, ".", None, ".", &meta)?;
    if incremental {
        begin_listing(&tx, ".", false)?;
    }
    progress.set_directory(".");
    let mut stack = vec![Frame {
        key: ".".into(),
        directory: root_directory,
        reused: false,
        incremental,
        // Publishing the database changes the root's own timestamps every run.
        children: Children::Live(contextual(&root, fs::read_dir(&root))?),
        partial: false,
        signature: None,
        cacheable: false,
        summary: Summary::default(),
        rules,
        dirty: true,
    }];
    while let Some(frame) = stack.last_mut() {
        progress.set_directory(&frame.key);
        match frame
            .children
            .next(incremental.then_some(&*tx), &frame.key)?
        {
            Some(child) => {
                let child = match child {
                    Ok(child) => child,
                    Err(error) if skippable(&error) => {
                        warn_skipped(progress, &root.join(&frame.key), &error);
                        // Stop this iterator; retrying it may repeat the same error.
                        let mut frame = stack.pop().unwrap();
                        frame.partial = true;
                        frame.dirty = true;
                        let (dirty, summary) =
                            finish_frame(&tx, &root, frame, progress, &mut metadata, safety_age)?;
                        if let Some(parent) = stack.last_mut() {
                            parent.dirty |= dirty;
                            parent.summary.directory(summary, false);
                        }
                        continue;
                    }
                    Err(error) => return Err(path_error(&root.join(&frame.key), error).into()),
                };
                let (name, cached, directory_hint) = match child {
                    Child::Live(child) => (
                        utf8(Path::new(&child.file_name()))?.to_string(),
                        None,
                        child.file_type().is_ok_and(|kind| kind.is_dir()),
                    ),
                    Child::Cached(entry) => {
                        let directory_hint = entry.kind == 1;
                        (entry.name, Some((entry.kind, entry.mtime)), directory_hint)
                    }
                };
                if name == excludes::FILE_NAME || (frame.key == "." && reserved(&name)) {
                    continue;
                }
                if directory_hint && frame.rules.matches(&name) {
                    frame.dirty = true;
                    continue;
                }
                let key = if frame.key == "." {
                    name.clone()
                } else {
                    format!("{}/{name}", frame.key)
                };
                let path = root.join(&key);
                // Known directories need only openat + fstat, without a preceding lstat.
                // A stale kind hint may now name a file/link; inspect it without following it.
                let mut opened =
                    directory_hint.then(|| open_directory(Some(&frame.directory), &path));
                if opened
                    .as_ref()
                    .is_some_and(|result| result.as_ref().is_err_and(changed_directory_kind))
                {
                    opened = None;
                }
                let handle = opened.as_ref().and_then(|result| result.as_ref().ok());
                let meta = match metadata(&path, handle) {
                    Ok(meta) => meta,
                    Err(error) if skippable(&error) => {
                        warn_skipped(progress, &path, &error);
                        frame.partial = true;
                        frame.dirty = true;
                        if incremental {
                            remove_tree(&tx, &key, true)?;
                        }
                        continue;
                    }
                    Err(error) => return Err(path_error(&path, error).into()),
                };
                if meta.is_dir() && frame.rules.matches(&name) {
                    // No visited marker or summary contribution: pruning removes any old subtree.
                    frame.dirty = true;
                    continue;
                }
                if meta.is_symlink()
                    && fs::canonicalize(&path).is_ok_and(|target| target.starts_with(&root))
                {
                    if incremental {
                        remove_tree(&tx, &key, true)?;
                    }
                    if cached.is_some() {
                        frame.dirty = true;
                    }
                    continue;
                }
                progress.record(
                    if meta.is_dir() {
                        1
                    } else if meta.is_file() {
                        0
                    } else {
                        3
                    },
                    if meta.is_file() {
                        Some(i64::try_from(meta.len())?)
                    } else {
                        None
                    },
                );
                if meta.is_dir() {
                    if incremental {
                        tx.prepare_cached("INSERT OR IGNORE INTO visited_directories VALUES (?1)")?
                            .execute([&key])?;
                    }
                    progress.set_directory(&key);
                    let directory =
                        opened.unwrap_or_else(|| open_directory(Some(&frame.directory), &path));
                    match directory {
                        Ok(directory) => {
                            let rules = match read_excludes(&frame.rules, &directory, &path) {
                                Ok(rules) => rules,
                                Err(error) => {
                                    // A readable directory can still deny searching its entries.
                                    // Do not confuse that with an existing but unreadable rule file.
                                    if let Some(io_error) = error.downcast_ref::<io::Error>() {
                                        if skippable(io_error)
                                            && fs::symlink_metadata(path.join(excludes::FILE_NAME))
                                                .is_err_and(|probe| skippable(&probe))
                                        {
                                            warn_skipped(progress, &path, io_error);
                                            frame.dirty = true;
                                            insert(&tx, &key, Some(&frame.key), &name, &meta)?;
                                            unreadable_directory(&tx, &key)?;
                                            frame.summary.directory(Summary::default(), true);
                                            continue;
                                        }
                                    }
                                    return Err(error);
                                }
                            };
                            let signature = directory_signature(&meta, &rules);
                            let cacheable = signature
                                .as_ref()
                                .is_some_and(|stamp| stamp.old_enough(safety_age));
                            let reuse = cache::reusable(
                                incremental.then_some(&*tx),
                                &key,
                                signature.as_ref(),
                                safety_age,
                            )?;
                            if !reuse {
                                insert(&tx, &key, Some(&frame.key), &name, &meta)?;
                            }
                            let children = if reuse {
                                Children::cached()
                            } else {
                                match fs::read_dir(&path) {
                                    Ok(children) => Children::Live(children),
                                    Err(error) if skippable(&error) => {
                                        warn_skipped(progress, &path, &error);
                                        frame.dirty = true;
                                        unreadable_directory(&tx, &key)?;
                                        frame.summary.directory(Summary::default(), true);
                                        continue;
                                    }
                                    Err(error) => return Err(path_error(&path, error).into()),
                                }
                            };
                            let summary = if reuse {
                                let counts = cache::direct_counts(&tx, &key)?;
                                progress.record_reused(counts);
                                Summary::cached(counts)
                            } else {
                                Summary::default()
                            };
                            if !reuse && incremental {
                                begin_listing(&tx, &key, false)?;
                            }
                            stack.push(Frame {
                                key,
                                directory,
                                reused: reuse,
                                incremental,
                                children,
                                partial: false,
                                signature,
                                cacheable,
                                summary,
                                rules,
                                dirty: !reuse,
                            });
                        }
                        Err(error) if skippable(&error) => {
                            warn_skipped(progress, &path, &error);
                            frame.dirty = true;
                            insert(&tx, &key, Some(&frame.key), &name, &meta)?;
                            unreadable_directory(&tx, &key)?;
                            frame.summary.directory(Summary::default(), true);
                        }
                        Err(error) => return Err(path_error(&path, error).into()),
                    }
                } else {
                    frame.summary.leaf(&meta)?;
                    let unchanged_link = cached.is_some_and(|(kind, mtime)| {
                        kind == 2
                            && meta.is_symlink()
                            && mtime == meta.modified().ok().and_then(timestamp)
                    });
                    if !unchanged_link {
                        frame.dirty = true;
                        if incremental {
                            let was_directory: bool = tx.prepare_cached(
                                "SELECT EXISTS(SELECT 1 FROM index_entries WHERE entry_key=?1 AND kind=1)"
                            )?.query_row([&key], |row| row.get(0))?;
                            if was_directory {
                                remove_tree(&tx, &key, true)?;
                            }
                        }
                        insert(&tx, &key, Some(&frame.key), &name, &meta)?;
                    }
                }
            }
            None => {
                let frame = stack.pop().unwrap();
                let (dirty, summary) =
                    finish_frame(&tx, &root, frame, progress, &mut metadata, safety_age)?;
                if let Some(parent) = stack.last_mut() {
                    parent.dirty |= dirty;
                    parent.summary.directory(summary, false);
                }
            }
        }
    }

    if !incremental {
        for index in DEFERRED_INDEXES {
            tx.execute_batch(index)?;
        }
    }
    let finished = now()?;
    tx.execute("UPDATE index_state SET revision=1 WHERE id=1", [])?;
    tx.execute(
        "INSERT INTO index_attempts
        (root_key,start_revision,start_mutation,started_ms,finished_ms,trigger,state)
        VALUES ('.',0,0,?1,?2,'server',1)",
        params![started, finished],
    )?;
    tx.execute(
        "INSERT INTO portable_metadata VALUES ('finished_ms',?1)",
        [finished.to_string()],
    )?;
    let (files, directories, bytes) = tx.query_row(
        "SELECT total_files,total_dirs,total_bytes FROM index_entries WHERE entry_key='.'",
        [],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )?;
    tx.commit()?;
    db.close().map_err(|(_, error)| error)?;
    if let Some(temporary) = temporary {
        fs::File::open(&temporary)?.sync_all()?;
        temporary.persist(&output)?;
        // Persist the rename for first/full builds. Incremental commit already synced its journal.
        #[cfg(unix)]
        fs::File::open(&root)?.sync_all()?;
    }
    Ok(Report {
        output,
        files,
        directories,
        bytes,
        skipped_errors: progress.snapshot().skipped_errors,
        reused_directories: progress.snapshot().reused_directories,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "linux")]
    #[test]
    fn stale_metadata_is_skipped_and_partial_state_propagates_to_root() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("TV")).unwrap();
        fs::write(root.path().join("TV/stale.mkv"), b"unavailable").unwrap();
        fs::write(root.path().join("TV/good.mkv"), b"hello").unwrap();
        let progress = Progress::default();
        let report = generate_impl(
            root.path(),
            &progress,
            false,
            Duration::ZERO,
            |path, handle| {
                if path.file_name().unwrap() == "stale.mkv" {
                    assert_eq!(progress.snapshot().current_directory, "TV");
                    Err(io::Error::from_raw_os_error(116))
                } else {
                    entry_metadata(path, handle)
                }
            },
        )
        .unwrap();
        assert_eq!(
            (
                report.files,
                report.directories,
                report.bytes,
                report.skipped_errors
            ),
            (1, 1, 5, 1)
        );
        assert_eq!(
            progress.snapshot(),
            ProgressSnapshot {
                files: 1,
                directories: 1,
                bytes: 5,
                skipped_errors: 1,
                reused_directories: 0,
                current_directory: ".".into(),
            }
        );
        let db = Connection::open(report.output).unwrap();
        let state: (i64, i64) = db
            .query_row(
                "SELECT listing_state,scan_state FROM index_entries WHERE entry_key='TV'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!(state, (2, 2));
        assert_eq!(
            db.query_row(
                "SELECT scan_state FROM index_entries WHERE entry_key='.'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            2
        );
        assert_eq!(
            db.query_row(
                "SELECT COUNT(*) FROM index_entries WHERE entry_key='TV/stale.mkv'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            0
        );
    }

    #[test]
    fn disappearing_entries_allow_publication_but_other_io_errors_preserve_old_index() {
        let root = tempfile::tempdir().unwrap();
        fs::write(root.path().join("vanished"), b"gone").unwrap();
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |_, _| Err(io::Error::from(io::ErrorKind::NotFound)),
        )
        .unwrap();
        assert_eq!(
            (report.files, report.bytes, report.skipped_errors),
            (0, 0, 1)
        );
        let db = Connection::open(&report.output).unwrap();
        assert_eq!(
            db.query_row(
                "SELECT listing_state FROM index_entries WHERE entry_key='.'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            2
        );
        drop(db);
        let before = fs::read(&report.output).unwrap();
        for kind in [io::ErrorKind::StorageFull, io::ErrorKind::Other] {
            let result = generate_impl(
                root.path(),
                &Progress::default(),
                false,
                Duration::ZERO,
                |_, _| Err(io::Error::from(kind)),
            );
            assert!(result.is_err());
            assert_eq!(fs::read(&report.output).unwrap(), before);
        }
    }
}

#[cfg(all(test, unix))]
mod incremental_tests {
    use super::*;

    fn scan(root: &Path, full: bool) -> Report {
        generate_impl(
            root,
            &Progress::default(),
            full,
            Duration::ZERO,
            entry_metadata,
        )
        .unwrap()
    }

    #[test]
    fn directory_exclusions_inherit_and_local_rules_do_not_affect_siblings_or_files() {
        let root = tempfile::tempdir().unwrap();
        for directory in [
            "log",
            "logs",
            "mylog-backup",
            "LOG",
            "media/cache",
            "media/sub/cache",
            "media/sub/log",
            "sibling/cache",
        ] {
            fs::create_dir_all(root.path().join(directory)).unwrap();
            fs::write(root.path().join(directory).join("file"), b"data").unwrap();
        }
        fs::write(
            root.path().join("twig-excludes"),
            "\u{feff}# Ignore log directories\r\n\r\nlog\r\nlog*\r\n*log*\r\n",
        )
        .unwrap();
        fs::write(root.path().join("media/twig-excludes"), "cache/\n").unwrap();
        fs::write(root.path().join("media/log-file"), b"keep").unwrap();
        for full in [false, false, true] {
            let report = scan(root.path(), full);
            assert_eq!(
                (
                    report.files,
                    report.directories,
                    report.bytes,
                    report.skipped_errors
                ),
                (3, 5, 12, 0)
            );
            let db = Connection::open(report.output).unwrap();
            let paths = db
                .prepare("SELECT entry_key FROM index_entries ORDER BY entry_key")
                .unwrap()
                .query_map([], |r| r.get::<_, String>(0))
                .unwrap()
                .collect::<std::result::Result<Vec<_>, _>>()
                .unwrap();
            assert_eq!(
                paths,
                [
                    ".",
                    "LOG",
                    "LOG/file",
                    "media",
                    "media/log-file",
                    "media/sub",
                    "sibling",
                    "sibling/cache",
                    "sibling/cache/file"
                ]
            );
        }
    }

    #[test]
    fn anchored_exclusions_apply_only_to_direct_children_of_the_rule_file_directory() {
        let root = tempfile::tempdir().unwrap();
        for directory in [
            "log",
            "tmp/log",
            "media/log",
            "media/logs",
            "media/nested/log",
            "media/nested/logs",
            "media/cache",
            "media/nested/cache",
        ] {
            fs::create_dir_all(root.path().join(directory)).unwrap();
            fs::write(root.path().join(directory).join("file"), b"data").unwrap();
        }
        fs::write(root.path().join("twig-excludes"), "/log\ncache\n").unwrap();
        fs::write(root.path().join("media/twig-excludes"), "/log*/\n").unwrap();
        for full in [false, false, true] {
            let report = scan(root.path(), full);
            assert_eq!((report.files, report.directories, report.bytes), (3, 6, 12));
            let db = Connection::open(report.output).unwrap();
            let files = db
                .prepare("SELECT entry_key FROM index_entries WHERE kind=0 ORDER BY entry_key")
                .unwrap()
                .query_map([], |r| r.get::<_, String>(0))
                .unwrap()
                .collect::<std::result::Result<Vec<_>, _>>()
                .unwrap();
            assert_eq!(
                files,
                [
                    "media/nested/log/file",
                    "media/nested/logs/file",
                    "tmp/log/file"
                ]
            );
        }
    }

    #[test]
    fn switching_between_anchored_and_inherited_rules_restores_and_prunes_cached_descendants() {
        let root = tempfile::tempdir().unwrap();
        for directory in ["log", "tmp/log", "tmp/deep/log"] {
            fs::create_dir_all(root.path().join(directory)).unwrap();
            fs::write(root.path().join(directory).join("file"), b"data").unwrap();
        }
        let rules = root.path().join("twig-excludes");
        fs::write(&rules, "log\n").unwrap();
        assert_eq!(scan(root.path(), false).files, 0);
        let before = cache::signature(&fs::metadata(root.path().join("tmp")).unwrap());
        fs::write(&rules, "/log\n").unwrap();
        assert!(before == cache::signature(&fs::metadata(root.path().join("tmp")).unwrap()));
        let restored = scan(root.path(), false);
        assert_eq!(
            (restored.files, restored.directories, restored.bytes),
            (2, 4, 8)
        );
        assert_eq!(scan(root.path(), false).files, 2);
        fs::write(&rules, "log\n").unwrap();
        assert_eq!(scan(root.path(), false).files, 0);
        fs::write(&rules, "/log\n").unwrap();
        assert_eq!(scan(root.path(), false).files, 2);
    }

    #[test]
    fn editing_local_rules_without_changing_directory_times_prunes_and_restores_cached_subtrees() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/log/sub")).unwrap();
        fs::write(root.path().join("media/log/sub/file"), b"hello").unwrap();
        fs::write(root.path().join("media/twig-excludes"), "# Empty\n").unwrap();
        let first = scan(root.path(), false);
        assert_eq!((first.files, first.directories, first.bytes), (1, 3, 5));
        let before = cache::signature(&fs::metadata(root.path().join("media")).unwrap());
        fs::write(root.path().join("media/twig-excludes"), "log*\n").unwrap();
        assert!(before == cache::signature(&fs::metadata(root.path().join("media")).unwrap()));
        let excluded = scan(root.path(), false);
        assert_eq!(
            (excluded.files, excluded.directories, excluded.bytes),
            (0, 1, 0)
        );
        let db = Connection::open(&excluded.output).unwrap();
        assert_eq!(
            db.query_row(
                "SELECT COUNT(*) FROM portable_directories WHERE entry_key LIKE 'media/log%'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            0
        );
        drop(db);
        fs::write(root.path().join("media/twig-excludes"), "# No exclusions\n").unwrap();
        assert!(before == cache::signature(&fs::metadata(root.path().join("media")).unwrap()));
        let restored = scan(root.path(), false);
        assert_eq!(
            (restored.files, restored.directories, restored.bytes),
            (1, 3, 5)
        );
    }

    #[test]
    fn ancestor_rule_edits_and_removal_refresh_unchanged_descendants() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/log")).unwrap();
        fs::write(root.path().join("media/log/file"), b"hello").unwrap();
        fs::write(root.path().join("twig-excludes"), "# Empty\n").unwrap();
        scan(root.path(), false);
        let before = cache::signature(&fs::metadata(root.path().join("media")).unwrap());
        fs::write(root.path().join("twig-excludes"), "*log*\n").unwrap();
        let excluded = scan(root.path(), false);
        assert!(before == cache::signature(&fs::metadata(root.path().join("media")).unwrap()));
        assert_eq!((excluded.files, excluded.directories), (0, 1));
        fs::remove_file(root.path().join("twig-excludes")).unwrap();
        let restored = scan(root.path(), false);
        assert_eq!(
            (restored.files, restored.directories, restored.bytes),
            (1, 2, 5)
        );
    }

    #[test]
    fn excluded_unreadable_directory_is_not_recorded_or_reported_as_an_error() {
        use std::os::unix::fs::PermissionsExt;
        let root = tempfile::tempdir().unwrap();
        let blocked = root.path().join("lost+found");
        fs::create_dir(&blocked).unwrap();
        fs::set_permissions(&blocked, fs::Permissions::from_mode(0o0)).unwrap();
        fs::write(root.path().join("twig-excludes"), "lost+found\n").unwrap();
        let result = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                assert_ne!(path, blocked, "Excluded directories must not be inspected");
                entry_metadata(path, handle)
            },
        );
        fs::set_permissions(&blocked, fs::Permissions::from_mode(0o700)).unwrap();
        let report = result.unwrap();
        assert_eq!(
            (report.files, report.directories, report.skipped_errors),
            (0, 0, 0)
        );
    }

    #[test]
    fn invalid_or_unreadable_exclusion_files_abort_and_roll_back_updates() {
        use std::os::unix::{
            fs::{symlink, PermissionsExt},
            net::UnixListener,
        };
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        let first = scan(root.path(), false);
        let before = fs::read(&first.output).unwrap();
        let rules = root.path().join("media/twig-excludes");
        for bytes in [b"nested/path\n".as_slice(), &[0xff]] {
            fs::write(&rules, bytes).unwrap();
            assert!(generate(root.path()).is_err());
            assert_eq!(fs::read(&first.output).unwrap(), before);
        }
        fs::set_permissions(&rules, fs::Permissions::from_mode(0o0)).unwrap();
        if File::open(&rules).is_err() {
            assert!(generate(root.path()).is_err());
            assert_eq!(fs::read(&first.output).unwrap(), before);
        }
        fs::set_permissions(&rules, fs::Permissions::from_mode(0o600)).unwrap();
        fs::remove_file(&rules).unwrap();
        symlink(root.path().join("media/file"), &rules).unwrap();
        assert!(generate(root.path()).is_err());
        assert_eq!(fs::read(&first.output).unwrap(), before);
        fs::remove_file(&rules).unwrap();
        let _socket = UnixListener::bind(&rules).unwrap();
        assert!(generate(root.path()).is_err());
        assert_eq!(fs::read(&first.output).unwrap(), before);
    }

    #[test]
    fn pre_exclusions_indexes_refresh_once_and_remove_old_control_file_records() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        let rules = root.path().join("media/twig-excludes");
        fs::write(&rules, "# Empty\n").unwrap();
        let first = scan(root.path(), false);
        let db = Connection::open(&first.output).unwrap();
        db.execute(
            "DELETE FROM portable_metadata WHERE key='excludes_version'",
            [],
        )
        .unwrap();
        insert(
            &db,
            "media/twig-excludes",
            Some("media"),
            "twig-excludes",
            &fs::metadata(&rules).unwrap(),
        )
        .unwrap();
        finish_directory(
            &db,
            "media",
            false,
            Summary {
                files: 1,
                bytes: 8,
                direct_leaves: 1,
                direct_bytes: 8,
                ..Summary::default()
            },
        )
        .unwrap();
        drop(db);
        let updated = scan(root.path(), false);
        assert_eq!(
            (updated.files, updated.bytes, updated.reused_directories),
            (0, 0, 0)
        );
        let updated = scan(root.path(), false);
        assert_eq!(
            (updated.files, updated.bytes, updated.reused_directories),
            (0, 0, 1)
        );
    }

    #[test]
    fn incremental_update_keeps_the_database_inode_and_changes_idle_reader_results() {
        use std::os::unix::fs::MetadataExt;
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        let first = scan(root.path(), false);
        let before = fs::metadata(&first.output).unwrap();
        let reader = Connection::open(&first.output).unwrap();
        assert_eq!(
            reader
                .query_row(
                    "SELECT total_bytes FROM index_entries WHERE entry_key='.'",
                    [],
                    |r| r.get::<_, i64>(0)
                )
                .unwrap(),
            5
        );
        fs::write(root.path().join("media/added"), b"new").unwrap();
        scan(root.path(), false);
        let after = fs::metadata(&first.output).unwrap();
        assert_eq!((before.dev(), before.ino()), (after.dev(), after.ino()));
        assert_eq!(
            reader
                .query_row(
                    "SELECT total_bytes FROM index_entries WHERE entry_key='.'",
                    [],
                    |r| r.get::<_, i64>(0)
                )
                .unwrap(),
            8
        );
        assert!(!root.path().join("twig-index.db-journal").exists());
        assert!(!fs::read_dir(root.path()).unwrap().any(|entry| entry
            .unwrap()
            .file_name()
            .to_string_lossy()
            .starts_with(TEMP_PREFIX)));
    }

    #[test]
    fn sql_failure_after_changed_listings_rolls_back_all_persistent_changes() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        fs::write(root.path().join("media/sub/old"), b"old").unwrap();
        let first = scan(root.path(), false);
        let db = Connection::open(&first.output).unwrap();
        db.execute_batch(
            "CREATE TRIGGER reject_publication BEFORE UPDATE ON index_state
            BEGIN SELECT RAISE(ABORT,'injected publication failure'); END;",
        )
        .unwrap();
        drop(db);
        let before = fs::read(&first.output).unwrap();
        fs::remove_file(root.path().join("media/sub/old")).unwrap();
        fs::write(root.path().join("media/sub/new"), b"new content").unwrap();
        let result = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            entry_metadata,
        );
        assert!(result
            .err()
            .unwrap()
            .to_string()
            .contains("injected publication failure"));
        assert_eq!(fs::read(&first.output).unwrap(), before);
        let db = Connection::open(&first.output).unwrap();
        assert_eq!(
            db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))
                .unwrap(),
            "ok"
        );
        assert_eq!(
            db.query_row(
                "SELECT COUNT(*) FROM index_entries WHERE entry_key='media/sub/old'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            1
        );
        assert!(!root.path().join("twig-index.db-journal").exists());
    }

    #[test]
    fn unchanged_directories_reuse_bounded_pages_without_statting_regular_files() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        for i in 0..600 {
            fs::write(root.path().join(format!("media/file-{i:04}")), b"abc").unwrap();
        }
        fs::write(root.path().join("media/sub/child"), b"hello").unwrap();
        scan(root.path(), false);
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                let meta = entry_metadata(path, handle)?;
                assert!(
                    !meta.is_file(),
                    "Cached regular file was statted: {}",
                    path.display()
                );
                Ok(meta)
            },
        )
        .unwrap();
        assert_eq!(
            (
                report.reused_directories,
                report.files,
                report.directories,
                report.bytes
            ),
            (2, 601, 2, 1805)
        );
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))
                .unwrap(),
            "ok"
        );
    }

    #[test]
    fn reused_directories_use_one_handle_metadata_check_even_with_changed_descendants() {
        use std::collections::HashMap;
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        fs::write(root.path().join("media/sub/file"), b"hello").unwrap();
        scan(root.path(), false);
        fs::write(root.path().join("media/sub/added"), b"new").unwrap();
        let mut checks = HashMap::new();
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                let meta = entry_metadata(path, handle)?;
                if meta.is_dir() {
                    assert!(
                        handle.is_some(),
                        "Directory metadata must use its open handle"
                    );
                    *checks
                        .entry(path.strip_prefix(root.path()).unwrap().to_owned())
                        .or_insert(0) += 1;
                }
                Ok(meta)
            },
        )
        .unwrap();
        assert_eq!(checks[Path::new("media")], 1);
        assert_eq!(checks[Path::new("media/sub")], 2);
        assert_eq!(
            (report.reused_directories, report.files, report.bytes),
            (1, 2, 8)
        );
    }

    #[test]
    fn cached_directory_kind_replaced_by_internal_link_is_not_followed() {
        use std::os::unix::fs::symlink;
        let root = tempfile::tempdir().unwrap();
        let parent = root.path().join("media");
        let sub = parent.join("sub");
        fs::create_dir_all(&sub).unwrap();
        fs::write(sub.join("file"), b"old").unwrap();
        scan(root.path(), false);
        // Inject a replacement after reading the parent's old matching stamp.
        let mut replaced = false;
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                let meta = entry_metadata(path, handle)?;
                if path == parent && !replaced {
                    fs::remove_dir_all(&sub)?;
                    symlink(root.path(), &sub)?;
                    replaced = true;
                }
                Ok(meta)
            },
        )
        .unwrap();
        assert_eq!(
            (report.reused_directories, report.files, report.directories),
            (1, 0, 1)
        );
        let db = Connection::open(report.output).unwrap();
        assert_eq!(db.query_row("SELECT COUNT(*) FROM index_entries WHERE entry_key='media/sub' OR parent_key='media/sub'", [], |r| r.get::<_, i64>(0)).unwrap(), 0);
    }

    #[test]
    fn reused_parent_still_checks_changed_child_directory_and_removes_deleted_entries() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        fs::write(root.path().join("media/sub/old"), b"old").unwrap();
        scan(root.path(), false);
        let parent = cache::signature(&fs::metadata(root.path().join("media")).unwrap());
        fs::remove_file(root.path().join("media/sub/old")).unwrap();
        fs::write(root.path().join("media/sub/new"), b"new content").unwrap();
        assert!(parent == cache::signature(&fs::metadata(root.path().join("media")).unwrap()));
        let report = scan(root.path(), false);
        assert_eq!(
            (report.reused_directories, report.files, report.bytes),
            (1, 1, 11)
        );
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            db.query_row(
                "SELECT COUNT(*) FROM index_entries WHERE entry_key='media/sub/old'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            0
        );
    }

    #[test]
    fn full_scan_refreshes_in_place_file_changes_that_fast_updates_intentionally_reuse() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/movie"), b"hello").unwrap();
        scan(root.path(), false);
        let before = cache::signature(&fs::metadata(root.path().join("media")).unwrap());
        fs::write(root.path().join("media/movie"), b"longer content").unwrap();
        assert!(before == cache::signature(&fs::metadata(root.path().join("media")).unwrap()));
        let fast = scan(root.path(), false);
        assert_eq!((fast.reused_directories, fast.bytes), (1, 5));
        let full = scan(root.path(), true);
        assert_eq!((full.reused_directories, full.bytes), (0, 14));
    }

    #[test]
    fn incomplete_listings_are_retried_even_when_directory_time_did_not_change() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        let partial = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                if path.file_name().unwrap() == "file" {
                    Err(io::Error::from(io::ErrorKind::PermissionDenied))
                } else {
                    entry_metadata(path, handle)
                }
            },
        )
        .unwrap();
        assert_eq!(partial.files, 0);
        let retry = scan(root.path(), false);
        assert_eq!(
            (retry.reused_directories, retry.files, retry.bytes),
            (0, 1, 5)
        );
    }

    #[test]
    fn fresh_directory_times_are_not_saved_as_reusable_hints() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        for _ in 0..2 {
            let report = generate_impl(
                root.path(),
                &Progress::default(),
                false,
                Duration::from_secs(86400),
                entry_metadata,
            )
            .unwrap();
            assert_eq!(report.reused_directories, 0);
            let db = Connection::open(report.output).unwrap();
            assert_eq!(
                db.query_row("SELECT COUNT(*) FROM portable_directories", [], |r| r
                    .get::<_, i64>(0))
                    .unwrap(),
                0
            );
        }
    }

    #[test]
    fn missing_incremental_marker_falls_back_to_live_scan() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        let first = scan(root.path(), false);
        let db = Connection::open(first.output).unwrap();
        db.execute(
            "DELETE FROM portable_metadata WHERE key='incremental_version'",
            [],
        )
        .unwrap();
        drop(db);
        fs::write(root.path().join("media/file"), b"new").unwrap();
        let report = scan(root.path(), false);
        assert_eq!((report.reused_directories, report.bytes), (0, 3));
    }

    #[test]
    fn cached_names_are_not_exposed_when_directory_open_is_denied() {
        use std::os::unix::fs::PermissionsExt;
        let root = tempfile::tempdir().unwrap();
        let media = root.path().join("media");
        fs::create_dir(&media).unwrap();
        fs::write(media.join("secret"), b"hello").unwrap();
        scan(root.path(), false);
        let cached_meta = fs::symlink_metadata(&media).unwrap();
        fs::set_permissions(&media, fs::Permissions::from_mode(0o000)).unwrap();
        let denied = fs::read_dir(&media).is_err();
        // Simulate cached network attributes still matching the old signature.
        let result = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                if path == media {
                    Ok(cached_meta.clone())
                } else {
                    entry_metadata(path, handle)
                }
            },
        );
        fs::set_permissions(&media, fs::Permissions::from_mode(0o700)).unwrap();
        if denied {
            let report = result.unwrap();
            assert_eq!(
                (
                    report.reused_directories,
                    report.files,
                    report.skipped_errors
                ),
                (0, 0, 1)
            );
        }
    }

    #[test]
    fn directory_changed_during_scan_is_partial_and_not_reused_next_time() {
        let root = tempfile::tempdir().unwrap();
        let media = root.path().join("media");
        fs::create_dir(&media).unwrap();
        fs::write(media.join("file"), b"hello").unwrap();
        let first = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                if path.file_name().unwrap() == "file" {
                    fs::write(media.join("added"), b"new")?;
                }
                entry_metadata(path, handle)
            },
        )
        .unwrap();
        let db = Connection::open(first.output).unwrap();
        assert_eq!(
            db.query_row(
                "SELECT listing_state FROM index_entries WHERE entry_key='media'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            2
        );
        assert_eq!(
            db.query_row("SELECT COUNT(*) FROM portable_directories", [], |r| r
                .get::<_, i64>(0))
                .unwrap(),
            0
        );
        drop(db);
        let next = scan(root.path(), false);
        assert_eq!((next.reused_directories, next.files, next.bytes), (0, 2, 8));
    }

    #[test]
    fn cached_regular_rows_are_not_inserted_updated_or_deleted() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        let first = scan(root.path(), false);
        let db = Connection::open(first.output).unwrap();
        db.execute_batch(
            "CREATE TRIGGER reject_cached_insert BEFORE INSERT ON index_entries
            WHEN NEW.kind=0 BEGIN SELECT RAISE(ABORT,'cached leaf inserted'); END;
            CREATE TRIGGER reject_cached_update BEFORE UPDATE ON index_entries
            WHEN OLD.kind=0 BEGIN SELECT RAISE(ABORT,'cached leaf updated'); END;
            CREATE TRIGGER reject_cached_delete BEFORE DELETE ON index_entries
            WHEN OLD.kind=0 BEGIN SELECT RAISE(ABORT,'cached leaf deleted'); END;
            CREATE TRIGGER reject_unchanged_directory_update BEFORE UPDATE ON index_entries
            WHEN OLD.kind=1 AND OLD.entry_key!='.'
            BEGIN SELECT RAISE(ABORT,'unchanged directory rewritten'); END;
            CREATE TRIGGER reject_unchanged_hint_update BEFORE UPDATE ON portable_directories
            BEGIN SELECT RAISE(ABORT,'unchanged hint rewritten'); END;",
        )
        .unwrap();
        drop(db);
        let report = scan(root.path(), false);
        assert_eq!(
            (report.reused_directories, report.files, report.bytes),
            (1, 1, 5)
        );
    }

    #[test]
    fn removed_directory_subtrees_and_their_hints_are_pruned() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/removed/sub")).unwrap();
        fs::create_dir_all(root.path().join("media/keep")).unwrap();
        fs::write(root.path().join("media/removed/sub/file"), b"removed").unwrap();
        fs::write(root.path().join("media/keep/file"), b"hello").unwrap();
        scan(root.path(), false);
        fs::remove_dir_all(root.path().join("media/removed")).unwrap();
        let report = scan(root.path(), false);
        assert_eq!(
            (
                report.reused_directories,
                report.files,
                report.directories,
                report.bytes
            ),
            (1, 1, 2, 5)
        );
        let db = Connection::open(report.output).unwrap();
        for table in ["index_entries", "portable_directories"] {
            assert_eq!(
                db.query_row(
                    &format!("SELECT COUNT(*) FROM {table} WHERE entry_key LIKE 'media/removed%'"),
                    [],
                    |r| r.get::<_, i64>(0)
                )
                .unwrap(),
                0
            );
        }
    }

    #[test]
    fn directory_replaced_by_a_file_does_not_retain_old_descendants() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("old/sub")).unwrap();
        fs::write(root.path().join("old/sub/file"), b"old").unwrap();
        scan(root.path(), false);
        fs::remove_dir_all(root.path().join("old")).unwrap();
        fs::write(root.path().join("old"), b"hello").unwrap();
        let report = scan(root.path(), false);
        assert_eq!((report.files, report.directories, report.bytes), (1, 0, 5));
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            db.query_row("SELECT COUNT(*) FROM index_entries", [], |r| r
                .get::<_, i64>(0))
                .unwrap(),
            2
        );
        assert_eq!(
            db.query_row("SELECT COUNT(*) FROM portable_directories", [], |r| r
                .get::<_, i64>(0))
                .unwrap(),
            0
        );
    }

    #[test]
    fn streamed_summaries_match_stored_descendants_after_partial_and_incremental_scans() {
        use std::os::unix::{fs::symlink, net::UnixListener};
        let root = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub/empty")).unwrap();
        fs::create_dir(root.path().join("other")).unwrap();
        fs::write(root.path().join("media/sub/good"), b"abc").unwrap();
        fs::write(root.path().join("media/sub/bad"), b"hello").unwrap();
        fs::write(root.path().join("other/file"), b"data").unwrap();
        symlink(outside.path(), root.path().join("media/external")).unwrap();
        let _socket = UnixListener::bind(root.path().join("media/socket")).unwrap();
        for phase in 0..4 {
            if phase == 2 {
                fs::remove_file(root.path().join("media/sub/good")).unwrap();
                fs::write(root.path().join("media/added"), b"new content").unwrap();
            }
            let report = generate_impl(
                root.path(),
                &Progress::default(),
                phase == 3,
                Duration::ZERO,
                |path, handle| {
                    if phase == 0 && path.file_name().unwrap() == "bad" {
                        Err(io::Error::from(io::ErrorKind::PermissionDenied))
                    } else {
                        entry_metadata(path, handle)
                    }
                },
            )
            .unwrap();
            let db = Connection::open(report.output).unwrap();
            let keys = db
                .prepare("SELECT entry_key FROM index_entries WHERE kind=1")
                .unwrap()
                .query_map([], |row| row.get::<_, String>(0))
                .unwrap()
                .collect::<std::result::Result<Vec<_>, _>>()
                .unwrap();
            for key in keys {
                let recursive: (i64, i64, i64, i64) = db.query_row(
                    "WITH RECURSIVE descendants AS (
                        SELECT * FROM index_entries WHERE parent_key=?1 UNION ALL
                        SELECT e.* FROM index_entries e JOIN descendants p ON e.parent_key=p.entry_key)
                     SELECT COALESCE(SUM(kind=0),0),COALESCE(SUM(kind=1),0),
                        COALESCE(SUM(CASE WHEN kind=0 THEN size_bytes ELSE 0 END),0),
                        COALESCE(SUM(kind=3),0) FROM descendants", [&key],
                    |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).unwrap();
                let stored: (i64, i64, i64, i64) = db
                    .query_row(
                        "SELECT total_files,total_dirs,total_bytes,unsupported_entries
                     FROM index_entries WHERE entry_key=?1",
                        [&key],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                    )
                    .unwrap();
                assert_eq!(
                    stored, recursive,
                    "Recursive summary mismatch for {key}, phase {phase}"
                );
                let direct: (i64, i64, i64) = db
                    .query_row(
                        "SELECT COALESCE(SUM(kind!=1),0),
                     COALESCE(SUM(CASE WHEN kind=0 THEN size_bytes ELSE 0 END),0),
                     COALESCE(SUM(kind=1),0) FROM index_entries WHERE parent_key=?1",
                        [&key],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                    )
                    .unwrap();
                let stored: (i64, i64, i64) = db.query_row(
                    "SELECT direct_leaves,direct_bytes,direct_dirs FROM index_entries WHERE entry_key=?1", [&key],
                    |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?))).unwrap();
                assert_eq!(
                    stored, direct,
                    "Direct summary mismatch for {key}, phase {phase}"
                );
            }
        }
    }

    #[test]
    fn bulk_reused_counts_handle_special_files_links_and_nested_directories() {
        use std::os::unix::{fs::symlink, net::UnixListener};
        let root = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        fs::write(root.path().join("media/file"), b"hello").unwrap();
        fs::write(root.path().join("media/sub/file"), b"abc").unwrap();
        symlink(outside.path(), root.path().join("media/external")).unwrap();
        let _socket = UnixListener::bind(root.path().join("media/socket")).unwrap();
        scan(root.path(), false);
        let progress = Progress::default();
        let report = generate_impl(
            root.path(),
            &progress,
            false,
            Duration::ZERO,
            entry_metadata,
        )
        .unwrap();
        assert_eq!(
            (
                report.reused_directories,
                report.files,
                report.directories,
                report.bytes
            ),
            (2, 2, 2, 8)
        );
        assert_eq!(
            (progress.snapshot().files, progress.snapshot().bytes),
            (2, 8)
        );
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            db.query_row(
                "SELECT unsupported_entries FROM index_entries WHERE entry_key='.'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            1
        );
        assert_eq!(
            db.query_row(
                "SELECT direct_leaves FROM index_entries WHERE entry_key='media'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            3
        );
    }
}
