use rusqlite::{named_params, params, Connection};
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
pub const SCHEMA_VERSION: i64 = 11;
pub const APPLICATION_ID: i64 = 1415006535;

pub fn has_portable_header(db: &Connection) -> rusqlite::Result<bool> {
    let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    let format: i64 = db.query_row("PRAGMA application_id", [], |row| row.get(0))?;
    Ok(version == SCHEMA_VERSION && format == APPLICATION_ID)
}

const OUTPUT: &str = ".twigindex.db";
const TEMP_PREFIX: &str = ".twig-index-";
fn stored_path(key: &str) -> String {
    if key == "." {
        "/".into()
    } else {
        format!("/{key}")
    }
}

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
    direct_files: i64,
    direct_unsupported: i64,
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
            direct_files: counts.files,
            direct_unsupported: counts.unsupported,
            ..Self::default()
        }
    }

    fn leaf(&mut self, meta: &Metadata) -> Result<()> {
        self.direct_leaves += 1;
        if meta.is_file() {
            let bytes = i64::try_from(meta.len())?;
            self.files += 1;
            self.direct_files += 1;
            self.bytes += bytes;
            self.direct_bytes += bytes;
        } else if !meta.is_symlink() {
            self.unsupported += 1;
            self.direct_unsupported += 1;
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
    key: &str,
) -> Result<Arc<excludes::Rules>> {
    Ok(contextual(
        &path.join(excludes::FILE_NAME),
        excludes::Rules::read(parent, directory, path, key),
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
    run: i64,
) -> Result<()> {
    // IndexKind ordinals are shared with Android FileIndexModel.kt.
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
    let mtime = meta.modified().ok().and_then(timestamp);
    let path = stored_path(key);
    let parent = parent.map(stored_path);
    if kind == 1 {
        db.prepare_cached(
            "INSERT INTO index_directories(path,parent_id,name,size_bytes,mtime_ms,seen_run)
            VALUES (:path,(SELECT id FROM index_directories WHERE path=:parent),:name,:size,:mtime,:run)
            ON CONFLICT(path) DO UPDATE SET parent_id=excluded.parent_id,name=excluded.name,
                size_bytes=excluded.size_bytes,mtime_ms=excluded.mtime_ms,present=1,seen_run=excluded.seen_run",
        )?
        .execute(named_params! {
            ":path": path,
            ":parent": parent,
            ":name": name,
            ":size": size,
            ":mtime": mtime,
            ":run": run,
        })?;
    } else {
        db.prepare_cached("INSERT INTO index_entries(directory_id,name,kind,size_bytes,mtime_ms,seen_run)
            VALUES ((SELECT id FROM index_directories WHERE path=:parent),:name,:kind,:size,:mtime,:run)
            ON CONFLICT(directory_id,name) DO UPDATE SET kind=excluded.kind,
                size_bytes=excluded.size_bytes,mtime_ms=excluded.mtime_ms,seen_run=excluded.seen_run")?
        .execute(named_params! {
            ":parent": parent,
            ":name": name,
            ":kind": kind,
            ":size": size,
            ":mtime": mtime,
            ":run": run,
        })?;
    }
    Ok(())
}

fn finish_directory(
    db: &Connection,
    key: &str,
    partial: bool,
    summary: Summary,
    fresh: bool,
) -> Result<()> {
    db.prepare_cached(
        "UPDATE index_directories SET total_files=:files,total_dirs=:directories,total_bytes=:bytes,
         unsupported_entries=:unsupported,direct_leaves=:direct_leaves,direct_bytes=:direct_bytes,direct_dirs=:direct_directories,
         skipped_dirs=:skipped,scan_state=CASE WHEN :interrupted THEN 2 ELSE 1 END,
         listing_state=CASE WHEN :partial THEN 2 ELSE 1 END,listed_ms=CASE WHEN :fresh THEN :listed_ms ELSE listed_ms END,
         direct_files=:direct_files,direct_unsupported=:direct_unsupported,interrupted=:interrupted
         WHERE path=:path",
    )?
    .execute(named_params! {
        ":path": stored_path(key),
        ":listed_ms": now()?,
        ":files": summary.files,
        ":directories": summary.directories,
        ":bytes": summary.bytes,
        ":unsupported": summary.unsupported,
        ":direct_leaves": summary.direct_leaves,
        ":direct_bytes": summary.direct_bytes,
        ":direct_directories": summary.direct_directories,
        ":skipped": summary.skipped,
        ":interrupted": summary.interrupted,
        ":partial": partial,
        ":direct_files": summary.direct_files,
        ":direct_unsupported": summary.direct_unsupported,
        ":fresh": fresh,
    })?;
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
            db.prepare_cached(
                "UPDATE index_directories SET portable_signature=NULL WHERE path=?1",
            )?
            .execute([stored_path(&frame.key)])?;
        }
        finish_directory(db, &frame.key, frame.partial, frame.summary, !frame.reused)?;
    }
    Ok((frame.dirty, frame.summary))
}

fn remove_tree(db: &Connection, key: &str, include_root: bool) -> Result<()> {
    let path = stored_path(key);
    let subtree = "WITH RECURSIVE subtree(id) AS (
        SELECT id FROM index_directories WHERE path=?1
        UNION ALL SELECT d.id FROM index_directories d JOIN subtree p ON d.parent_id=p.id)";
    db.prepare_cached(&format!(
        "{subtree} DELETE FROM index_entries WHERE directory_id IN (SELECT id FROM subtree)"
    ))?
    .execute([&path])?;
    for table in ["index_records", "index_directories"] {
        let column = if table == "index_records" {
            "directory_id"
        } else {
            "id"
        };
        db.prepare_cached(&format!("{subtree} DELETE FROM {table} WHERE {column} IN
            (SELECT s.id FROM subtree s JOIN index_directories d ON d.id=s.id WHERE ?2 OR d.path!=?1)"))?
            .execute(params![path,include_root])?;
    }
    Ok(())
}

// An omitted child must be reconsidered even if the parent stamp stays unchanged.
fn omit_child(db: &Connection, frame: &mut Frame, key: &str, name: &str) -> Result<()> {
    frame.cacheable = false;
    frame.dirty = true;
    if frame.incremental {
        remove_tree(db, key, true)?;
    }
    // A fresh listing already cleared the old leaves and signature in begin_listing.
    if frame.reused {
        let parent = stored_path(&frame.key);
        db.prepare_cached(
            "DELETE FROM index_entries WHERE directory_id =
            (SELECT id FROM index_directories WHERE path=?1) AND name=?2",
        )?
        .execute(params![parent, name])?;
        db.prepare_cached("UPDATE index_directories SET portable_signature=NULL WHERE path=?1")?
            .execute([parent])?;
    }
    Ok(())
}

fn begin_listing(db: &Connection, key: &str) -> Result<()> {
    let path = stored_path(key);
    db.prepare_cached("UPDATE index_directories SET portable_signature=NULL WHERE path=?1")?
        .execute([&path])?;
    db.prepare_cached("DELETE FROM index_entries WHERE directory_id=(SELECT id FROM index_directories WHERE path=?1)")?.execute([path])?;
    Ok(())
}

fn prune_missing_directories(db: &Connection, key: &str) -> Result<()> {
    let missing = {
        let mut stmt = db.prepare_cached(
            "SELECT substr(d.path,2) FROM index_directories d
            WHERE parent_id=(SELECT id FROM index_directories WHERE path=?1) AND NOT EXISTS
            (SELECT 1 FROM visited_directories v WHERE v.entry_key=substr(d.path,2))",
        )?;
        let rows = stmt.query_map([stored_path(key)], |r| r.get::<_, String>(0))?;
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
    db.execute("UPDATE index_directories SET portable_signature=NULL,listing_state=3,scan_state=3,listed_ms=?2,
        total_files=0,total_dirs=0,total_bytes=0,unsupported_entries=0,skipped_dirs=0,
        direct_leaves=0,direct_bytes=0,direct_dirs=0,direct_files=0,direct_unsupported=0
        WHERE path=?1",params![stored_path(key),now()?])?;
    Ok(())
}

fn reserved(name: &str) -> bool {
    name == OUTPUT
        || name == "twig-index-error.log"
        || name == ".twigindex.db-journal"
        || name == ".twigindex.db-wal"
        || name == ".twigindex.db-shm"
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
        ".",
    )?;
    let started = now()?;
    let output = root.join(OUTPUT);
    // Lock a stable object across probing, scanning and atomic replacement.
    #[cfg(unix)]
    let writer_lock = root_directory.try_clone()?;
    #[cfg(not(unix))]
    let writer_lock = File::options()
        .create(true)
        .truncate(false)
        .write(true)
        .open(root.join(".twig-index-writer.lock"))?;
    writer_lock
        .try_lock()
        .map_err(|e| format!("Cannot lock {}: {e}", root.display()))?;
    let incremental = match fs::symlink_metadata(&output) {
        Ok(meta) if meta.is_file() => match cache::is_compatible(&output) {
            Ok(compatible) => compatible && !full_scan,
            Err(e)
                if full_scan
                    && e.sqlite_error_code() == Some(rusqlite::ErrorCode::NotADatabase) =>
            {
                false
            }
            Err(e) => return Err(e.into()),
        },
        Ok(_) => false,
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(e.into()),
    };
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
    } else {
        tx.pragma_update(None, "user_version", SCHEMA_VERSION)?;
        tx.pragma_update(None, "application_id", APPLICATION_ID)?;
        tx.execute_batch(include_str!("schema.sql"))?;
    }
    tx.execute_batch("CREATE TEMP TABLE visited_directories (entry_key TEXT PRIMARY KEY)")?;
    let run: i64 = tx.query_row(
        "SELECT COALESCE(MAX(run_id),0)+1 FROM index_records",
        [],
        |row| row.get(0),
    )?;
    insert(&tx, ".", None, "/", &meta, run)?;
    if incremental {
        begin_listing(&tx, ".")?;
    }
    let root_frame = Frame {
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
    };
    scan_tree(
        &tx,
        &root,
        root_frame,
        run,
        progress,
        &mut metadata,
        safety_age,
    )?;

    let finished = now()?;
    tx.execute("INSERT INTO index_records(directory_id,run_id,started_ms,finished_ms,trigger,state)
        SELECT id,?1,?2,?3,'server',CASE WHEN scan_state=1 THEN 1 ELSE 4 END
        FROM index_directories WHERE path='/'
        ON CONFLICT(directory_id) DO UPDATE SET run_id=excluded.run_id,started_ms=excluded.started_ms,
            finished_ms=excluded.finished_ms,trigger=excluded.trigger,state=excluded.state",
        params![run,started,finished])?;
    let (files, directories, bytes) = tx.query_row(
        "SELECT total_files,total_dirs,total_bytes FROM index_directories WHERE path='/'",
        [],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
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

fn scan_tree(
    db: &Connection,
    root: &Path,
    root_frame: Frame,
    run: i64,
    progress: &Progress,
    metadata: &mut impl FnMut(&Path, Option<&File>) -> io::Result<Metadata>,
    safety_age: Duration,
) -> Result<()> {
    let incremental = root_frame.incremental;
    let mut stack = vec![root_frame];
    while let Some(frame) = stack.last_mut() {
        progress.set_directory(&frame.key);
        let child = match frame.children.next(incremental.then_some(db), &frame.key)? {
            Some(Ok(child)) => Some(child),
            Some(Err(error)) if skippable(&error) => {
                warn_skipped(progress, &root.join(&frame.key), &error);
                // Stop this iterator; retrying it may repeat the same error.
                frame.partial = true;
                frame.dirty = true;
                None
            }
            Some(Err(error)) => return Err(path_error(&root.join(&frame.key), error).into()),
            None => None,
        };
        match child {
            Some(child) => {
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
                let key = if frame.key == "." {
                    name.clone()
                } else {
                    format!("{}/{name}", frame.key)
                };
                if directory_hint && frame.rules.matches(&key) {
                    frame.dirty = true;
                    continue;
                }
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
                        omit_child(db, frame, &key, &name)?;
                        continue;
                    }
                    Err(error) => return Err(path_error(&path, error).into()),
                };
                if meta.is_dir() && frame.rules.matches(&key) {
                    // No visited marker or summary contribution: pruning removes any old subtree.
                    frame.dirty = true;
                    continue;
                }
                if meta.is_symlink()
                    && fs::canonicalize(&path).is_ok_and(|target| target.starts_with(root))
                {
                    omit_child(db, frame, &key, &name)?;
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
                        db.prepare_cached("INSERT OR IGNORE INTO visited_directories VALUES (?1)")?
                            .execute([&key])?;
                    }
                    progress.set_directory(&key);
                    let directory =
                        opened.unwrap_or_else(|| open_directory(Some(&frame.directory), &path));
                    match directory {
                        Ok(directory) => {
                            let rules = match read_excludes(&frame.rules, &directory, &path, &key) {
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
                                            insert(db, &key, Some(&frame.key), &name, &meta, run)?;
                                            unreadable_directory(db, &key)?;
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
                                incremental.then_some(db),
                                &key,
                                signature.as_ref(),
                                safety_age,
                            )?;
                            if !reuse {
                                insert(db, &key, Some(&frame.key), &name, &meta, run)?;
                            }
                            let children = if reuse {
                                Children::cached()
                            } else {
                                match fs::read_dir(&path) {
                                    Ok(children) => Children::Live(children),
                                    Err(error) if skippable(&error) => {
                                        warn_skipped(progress, &path, &error);
                                        frame.dirty = true;
                                        unreadable_directory(db, &key)?;
                                        frame.summary.directory(Summary::default(), true);
                                        continue;
                                    }
                                    Err(error) => return Err(path_error(&path, error).into()),
                                }
                            };
                            let summary = if reuse {
                                let counts = cache::direct_counts(db, &key)?;
                                progress.record_reused(counts);
                                Summary::cached(counts)
                            } else {
                                Summary::default()
                            };
                            if !reuse && incremental {
                                begin_listing(db, &key)?;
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
                            insert(db, &key, Some(&frame.key), &name, &meta, run)?;
                            unreadable_directory(db, &key)?;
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
                            let was_directory: bool = db
                                .prepare_cached(
                                    "SELECT EXISTS(SELECT 1 FROM index_directories WHERE path=?1)",
                                )?
                                .query_row([stored_path(&key)], |row| row.get(0))?;
                            if was_directory {
                                remove_tree(db, &key, true)?;
                            }
                        }
                        insert(db, &key, Some(&frame.key), &name, &meta, run)?;
                    }
                }
            }
            None => {
                let frame = stack.pop().unwrap();
                let (dirty, summary) =
                    finish_frame(db, root, frame, progress, metadata, safety_age)?;
                if let Some(parent) = stack.last_mut() {
                    parent.dirty |= dirty;
                    parent.summary.directory(summary, false);
                }
            }
        }
    }

    Ok(())
}

#[cfg(test)]
mod tests {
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
    fn fixture() -> tempfile::TempDir {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir_all(root.path().join("media/sub")).unwrap();
        fs::write(root.path().join("top"), b"123").unwrap();
        fs::write(root.path().join("media/a"), b"12345").unwrap();
        fs::write(root.path().join("media/sub/b"), b"1234567").unwrap();
        root
    }
    fn number(db: &Connection, sql: &str) -> i64 {
        db.query_row(sql, [], |r| r.get(0)).unwrap()
    }
    fn check(db: &Connection) {
        assert_eq!(
            db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))
                .unwrap(),
            "ok"
        );
        assert_eq!(
            number(db, "SELECT COUNT(*) FROM pragma_foreign_key_check"),
            0
        );
        assert_eq!(number(db,"SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"),3);
        assert_eq!(number(db, "PRAGMA user_version"), 11);
        assert_eq!(
            number(db, "SELECT COUNT(*) FROM index_entries WHERE kind=1"),
            0
        );
    }
    #[cfg(unix)]
    #[test]
    fn links_follow_target_changes_outside_their_parent_listing() {
        let root = fixture();
        let target = root.path().join("top");
        std::os::unix::fs::symlink("../top", root.path().join("media/link")).unwrap();
        for (step, expected) in [0, 1, 0, 1].into_iter().enumerate() {
            if expected == 1 {
                fs::remove_file(&target).unwrap();
            } else if step != 0 {
                fs::write(&target, b"123").unwrap();
            }
            let report = scan(root.path(), false);
            if step == 2 {
                assert_eq!(report.reused_directories, 2);
            }
            let db = Connection::open(report.output).unwrap();
            assert_eq!(
                number(
                    &db,
                    "SELECT count(*) FROM index_entries WHERE name='link' AND kind=2"
                ),
                expected
            );
            check(&db);
        }
    }

    #[test]
    fn schema_direct_totals_and_stable_directory_ids() {
        let root = fixture();
        let first = scan(root.path(), false);
        assert_eq!((first.files, first.directories, first.bytes), (3, 2, 15));
        let db = Connection::open(&first.output).unwrap();
        check(&db);
        let id = number(&db, "SELECT id FROM index_directories WHERE path='/media'");
        assert_eq!(
            number(
                &db,
                "SELECT direct_files FROM index_directories WHERE path='/media'"
            ),
            1
        );
        assert_eq!(
            number(
                &db,
                "SELECT direct_bytes FROM index_directories WHERE path='/media'"
            ),
            5
        );
        assert_eq!(
            number(
                &db,
                "SELECT direct_dirs FROM index_directories WHERE path='/media'"
            ),
            1
        );
        assert_eq!(number(&db, "SELECT state FROM index_records"), 1);
        assert_eq!(number(&db, "SELECT run_id FROM index_records"), 1);
        assert_eq!(
            number(&db, "SELECT COUNT(*) FROM index_entries WHERE seen_run!=1"),
            0
        );
        scan(root.path(), false);
        assert_eq!(number(&db, "SELECT run_id FROM index_records"), 2);
        assert_eq!(
            id,
            number(&db, "SELECT id FROM index_directories WHERE path='/media'")
        );
        assert_eq!(number(&db, "SELECT COUNT(*) FROM index_records"), 1);
    }
    #[test]
    fn cached_files_are_neither_statted_nor_rewritten() {
        let root = fixture();
        let report = scan(root.path(), false);
        let db = Connection::open(&report.output).unwrap();
        // The root is always enumerated and rewritten; avoid a root leaf in this fixture.
        db.execute_batch("CREATE TRIGGER no_directory_update BEFORE UPDATE ON index_directories WHEN OLD.path!='/' BEGIN SELECT RAISE(ABORT,'directory rewritten');END;
            CREATE TRIGGER no_insert BEFORE INSERT ON index_entries WHEN NEW.directory_id!=(SELECT id FROM index_directories WHERE path='/') BEGIN SELECT RAISE(ABORT,'cached inserted');END;
            CREATE TRIGGER no_delete BEFORE DELETE ON index_entries WHEN OLD.directory_id!=(SELECT id FROM index_directories WHERE path='/') BEGIN SELECT RAISE(ABORT,'cached deleted');END;
            CREATE TRIGGER no_update BEFORE UPDATE ON index_entries BEGIN SELECT RAISE(ABORT,'cached updated');END;").unwrap();
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                assert!(
                    handle.is_some() || path == root.path().join("top"),
                    "Cached leaf stat: {}",
                    path.display()
                );
                entry_metadata(path, handle)
            },
        )
        .unwrap();
        assert_eq!(
            (report.reused_directories, report.files, report.bytes),
            (2, 3, 15)
        );
        check(&db);
    }
    #[test]
    fn fast_updates_keep_in_place_sizes_and_full_scan_refreshes_them() {
        let root = fixture();
        scan(root.path(), false);
        fs::write(root.path().join("media/a"), b"changed contents").unwrap();
        assert_eq!(scan(root.path(), false).bytes, 15);
        let full = scan(root.path(), true);
        assert_eq!((full.reused_directories, full.bytes), (0, 26));
    }
    #[test]
    fn child_changes_refresh_under_a_reused_parent_and_prune_removed_subtrees() {
        let root = fixture();
        let first = scan(root.path(), false);
        fs::write(root.path().join("media/sub/new"), b"1234").unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.reused_directories, next.bytes), (1, 19));
        fs::remove_dir_all(root.path().join("media/sub")).unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.files, next.bytes), (2, 8));
        let db = Connection::open(first.output).unwrap();
        check(&db);
        assert_eq!(
            number(
                &db,
                "SELECT COUNT(*) FROM index_directories WHERE path LIKE '/media/sub%'"
            ),
            0
        );
    }
    #[test]
    fn directories_can_be_replaced_with_files_and_back() {
        let root = fixture();
        scan(root.path(), false);
        fs::remove_dir_all(root.path().join("media")).unwrap();
        fs::write(root.path().join("media"), b"x").unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.directories, next.files, next.bytes), (0, 2, 4));
        fs::remove_file(root.path().join("media")).unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.directories, next.files, next.bytes), (1, 1, 3));
        check(&Connection::open(next.output).unwrap());
    }
    #[test]
    fn fatal_metadata_and_sql_failures_roll_back_the_existing_database() {
        let root = fixture();
        let first = scan(root.path(), false);
        let before = fs::read(&first.output).unwrap();
        let result = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                if path == root.path().join("top") {
                    Err(io::Error::other("injected metadata failure"))
                } else {
                    entry_metadata(path, handle)
                }
            },
        );
        assert!(result.is_err());
        assert_eq!(fs::read(&first.output).unwrap(), before);
        let db = Connection::open(&first.output).unwrap();
        db.execute_batch("CREATE TRIGGER fail_publish BEFORE UPDATE ON index_records BEGIN SELECT RAISE(ABORT,'injected SQL failure');END;").unwrap();
        let before = fs::read(&first.output).unwrap();
        assert!(generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            entry_metadata
        )
        .is_err());
        assert_eq!(fs::read(first.output).unwrap(), before);
        check(&db);
    }
    #[cfg(unix)]
    #[test]
    fn skipped_cached_link_is_removed_and_retried() {
        for errno in [
            libc::EACCES,
            libc::ENOENT,
            #[cfg(target_os = "linux")]
            libc::ESTALE,
        ] {
            let root = fixture();
            let link = root.path().join("media/link");
            std::os::unix::fs::symlink("../missing", &link).unwrap();
            let count = |report: Report| {
                number(
                    &Connection::open(report.output).unwrap(),
                    "SELECT COUNT(*) FROM index_entries WHERE name='link'",
                )
            };
            assert_eq!(count(scan(root.path(), true)), 1);
            let next = generate_impl(
                root.path(),
                &Progress::default(),
                false,
                Duration::ZERO,
                |path, handle| {
                    if path == link {
                        Err(io::Error::from_raw_os_error(errno))
                    } else {
                        entry_metadata(path, handle)
                    }
                },
            )
            .unwrap();
            assert_eq!(next.reused_directories, 2);
            assert_eq!(next.skipped_errors, 1);
            assert_eq!(count(next), 0);
            assert_eq!(count(scan(root.path(), false)), 1);
        }
    }

    #[test]
    fn skipped_entry_errors_complete_the_record_but_retry_metadata() {
        for errno in [13, 2, 116] {
            let root = fixture();
            let next = generate_impl(
                root.path(),
                &Progress::default(),
                true,
                Duration::ZERO,
                |path, handle| {
                    if path == root.path().join("media/sub/b") {
                        Err(io::Error::from_raw_os_error(errno))
                    } else {
                        entry_metadata(path, handle)
                    }
                },
            )
            .unwrap();
            assert_eq!((next.files, next.bytes, next.skipped_errors), (2, 8, 1));
            let db = Connection::open(next.output).unwrap();
            assert_eq!(number(&db, "SELECT state FROM index_records"), 1);
            assert_eq!(number(&db, "SELECT COUNT(*) FROM index_directories WHERE interrupted<>0 OR scan_state<>1 OR listing_state<>1"), 0);
            assert_eq!(number(&db, "SELECT COUNT(*) FROM index_directories WHERE path='/media/sub' AND portable_signature IS NOT NULL"), 0);
            check(&db);
            // No directory timestamps changed after the failed metadata read.
            assert_eq!(scan(root.path(), false).bytes, 15);
        }
    }
    #[test]
    fn changed_during_listing_is_partial_and_gets_no_reuse_hint() {
        let root = fixture();
        let mut changed = false;
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            true,
            Duration::ZERO,
            |path, handle| {
                let meta = entry_metadata(path, handle)?;
                if path == root.path().join("media/sub/b") && !changed {
                    fs::write(root.path().join("media/sub/later"), b"x")?;
                    changed = true;
                }
                Ok(meta)
            },
        )
        .unwrap();
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            number(
                &db,
                "SELECT listing_state FROM index_directories WHERE path='/media/sub'"
            ),
            2
        );
        assert_eq!(number(&db,"SELECT COUNT(*) FROM index_directories WHERE path='/media/sub' AND portable_signature IS NOT NULL"),0);
        assert_eq!(scan(root.path(), false).bytes, 16);
    }
    #[test]
    fn cached_directory_pages_are_bounded_and_all_children_are_visited() {
        let root = tempfile::tempdir().unwrap();
        fs::create_dir(root.path().join("media")).unwrap();
        for i in 0..600 {
            fs::create_dir_all(root.path().join(format!("media/d{i}"))).unwrap();
        }
        scan(root.path(), false);
        let next = scan(root.path(), false);
        assert_eq!((next.directories, next.reused_directories), (601, 601));
    }
    #[test]
    fn edited_rule_contents_invalidate_reuse_and_prune_or_restore_subtrees() {
        let root = fixture();
        scan(root.path(), false);
        let rule = root.path().join(".twigignore");
        fs::write(&rule, "media/sub/\n").unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.files, next.directories, next.bytes), (2, 1, 8));
        fs::write(&rule, "media/a/\n").unwrap();
        let next = scan(root.path(), false);
        assert_eq!((next.files, next.directories, next.bytes), (3, 2, 15));
        fs::write(root.path().join("media/.twigignore"), "sub/\n!sub/\n").unwrap();
        assert_eq!(scan(root.path(), false).bytes, 15);
        fs::write(root.path().join("media/.twigignore"), "sub/\n").unwrap();
        assert_eq!(scan(root.path(), false).bytes, 8);
        fs::remove_file(root.path().join("media/.twigignore")).unwrap();
        assert_eq!(scan(root.path(), false).bytes, 15);
    }
    #[cfg(unix)]
    #[test]
    fn special_files_and_external_links_keep_direct_counts_during_reuse() {
        use std::{ffi::CString, os::unix::fs::symlink};
        let root = fixture();
        let outside = tempfile::tempdir().unwrap();
        let fifo = CString::new(root.path().join("media/pipe").to_str().unwrap()).unwrap();
        // SAFETY: fifo is NUL-terminated and mode contains only permission bits.
        assert_eq!(unsafe { libc::mkfifo(fifo.as_ptr(), 0o600) }, 0);
        symlink(outside.path(), root.path().join("media/external")).unwrap();
        scan(root.path(), false);
        let next = scan(root.path(), false);
        assert_eq!(
            (next.files, next.bytes, next.reused_directories),
            (3, 15, 2)
        );
        let db = Connection::open(next.output).unwrap();
        assert_eq!(
            number(
                &db,
                "SELECT direct_leaves FROM index_directories WHERE path='/media'"
            ),
            3
        );
        assert_eq!(
            number(
                &db,
                "SELECT direct_unsupported FROM index_directories WHERE path='/media'"
            ),
            1
        );
        assert_eq!(
            number(&db, "SELECT COUNT(*) FROM index_entries WHERE kind=2"),
            1
        );
        check(&db);
    }
    #[cfg(unix)]
    #[test]
    fn cached_child_replaced_by_an_internal_link_is_not_followed() {
        use std::os::unix::fs::symlink;
        let root = fixture();
        scan(root.path(), false);
        let mut replaced = false;
        let report = generate_impl(
            root.path(),
            &Progress::default(),
            false,
            Duration::ZERO,
            |path, handle| {
                let meta = entry_metadata(path, handle)?;
                if path == root.path().join("media") && !replaced {
                    fs::remove_dir_all(root.path().join("media/sub"))?;
                    symlink(root.path(), root.path().join("media/sub"))?;
                    replaced = true;
                }
                Ok(meta)
            },
        )
        .unwrap();
        assert_eq!((report.files, report.directories, report.bytes), (2, 1, 8));
        let db = Connection::open(report.output).unwrap();
        assert_eq!(
            number(
                &db,
                "SELECT COUNT(*) FROM index_directories WHERE path LIKE '/media/sub%'"
            ),
            0
        );
        check(&db);
    }
    #[cfg(unix)]
    #[test]
    fn hints_check_directory_permissions_and_keep_database_inode() {
        use std::os::unix::fs::{MetadataExt, PermissionsExt};
        let root = fixture();
        let first = scan(root.path(), false);
        let inode = fs::metadata(&first.output).unwrap().ino();
        let next = scan(root.path(), false);
        assert_eq!(fs::metadata(&next.output).unwrap().ino(), inode);
        assert_eq!(next.reused_directories, 2);
        let path = root.path().join("media");
        fs::set_permissions(&path, fs::Permissions::from_mode(0o0)).unwrap();
        let next = generate(root.path());
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
        if unsafe { libc::geteuid() } != 0 {
            let next = next.unwrap();
            assert!(next.skipped_errors > 0);
            assert_eq!(next.bytes, 3);
        }
    }
}
