use rusqlite::{params, Connection, OpenFlags};
use std::{
    ffi::OsString,
    io::{self, BufRead, IsTerminal, Write},
    path::{Component, Path, PathBuf},
    process::ExitCode,
};

mod terminal;

const PAGE_SIZE: i64 = 20;
const UTC_TIMESTAMP_FORMAT: &str = "%Y-%m-%d %H:%M:%S";
const HELP: &str = "Usage:
  twig-index query [TEXT] [--db FILE] [--path PATH] [--min-size BYTES]
                   [--max-size BYTES] [--modified-after-ms MS]
                   [--modified-before-ms MS] [--limit N]
  twig-index du [PATH] [--db FILE] [--summary] [--depth N]
  twig-index browse [PATH] [--db FILE] [--root DIRECTORY]

Paths are virtual paths inside the index. The default database is .twigindex.db.
query matches literal filename text (ASCII case-insensitive), largest files first.
It displays readable sizes and UTC modification times.
Size and Unix millisecond time bounds are inclusive. The default limit is 100.
du opens a disk usage browser on a terminal. --summary or --depth prints totals.
browse opens a three-column file browser. Press c to open a shell in the selected directory.
--root maps the virtual root to a local directory (default: parent of the database).";

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

struct Options {
    db: PathBuf,
    path: String,
    text: String,
    min_size: Option<i64>,
    max_size: Option<i64>,
    after: Option<i64>,
    before: Option<i64>,
    limit: i64,
    depth: i64,
    summary: bool,
    root: Option<PathBuf>,
}

fn parse(
    command: &str,
    args: impl Iterator<Item = OsString>,
) -> std::result::Result<Options, String> {
    let mut options = Options {
        db: ".twigindex.db".into(),
        path: "/".into(),
        text: String::new(),
        min_size: None,
        max_size: None,
        after: None,
        before: None,
        limit: 100,
        depth: 1,
        summary: false,
        root: None,
    };
    let mut args = args;
    let mut positional = None;
    let mut options_ended = false;
    while let Some(arg) = args.next() {
        let arg = arg.to_str().ok_or("Expected UTF-8 argument")?;
        if !options_ended && arg == "--" {
            options_ended = true;
        } else if !options_ended && arg.starts_with('-') {
            if command == "du" && arg == "--summary" {
                options.summary = true;
                continue;
            }
            let value = args
                .next()
                .ok_or_else(|| format!("Missing value for {arg}"))?;
            if arg == "--db" {
                options.db = value.into();
                continue;
            }
            if command == "browse" && arg == "--root" {
                options.root = Some(value.into());
                continue;
            }
            let value = value.to_str().ok_or("Expected UTF-8 option value")?;
            let number = || {
                value
                    .parse::<i64>()
                    .map_err(|_| format!("Invalid integer for {arg}"))
            };
            let nonnegative = || {
                number().and_then(|n| {
                    if n >= 0 {
                        Ok(n)
                    } else {
                        Err(format!("{arg} must be nonnegative"))
                    }
                })
            };
            match (command, arg) {
                ("query", "--path") => options.path = value.into(),
                ("query", "--min-size") => options.min_size = Some(nonnegative()?),
                ("query", "--max-size") => options.max_size = Some(nonnegative()?),
                ("query", "--modified-after-ms") => options.after = Some(number()?),
                ("query", "--modified-before-ms") => options.before = Some(number()?),
                ("query", "--limit") => {
                    options.limit = nonnegative()?;
                    if options.limit == 0 {
                        return Err("--limit must be positive".into());
                    }
                }
                ("du", "--depth") => {
                    options.depth = nonnegative()?;
                    options.summary = true;
                }
                _ => return Err(format!("Unknown option for {command}: {arg}")),
            }
        } else if positional.replace(arg.to_owned()).is_some() {
            return Err("Expected at most one positional argument".into());
        }
    }

    if let Some(value) = positional {
        if command == "query" {
            options.text = value;
        } else {
            options.path = value;
        }
    }
    if !options.path.starts_with('/') {
        return Err("Expected a virtual path starting with /".into());
    }
    options.path = format!("/{}", options.path.trim_matches('/'));
    if matches!((options.min_size, options.max_size), (Some(min), Some(max)) if min > max)
        || matches!((options.after, options.before), (Some(after), Some(before)) if after > before)
    {
        return Err("Lower bound must not exceed upper bound".into());
    }
    Ok(options)
}

pub(super) fn run(command: &str, args: impl Iterator<Item = OsString>) -> ExitCode {
    let mut args = args.peekable();
    if args
        .peek()
        .is_some_and(|arg| arg == "--help" || arg == "-h")
    {
        println!("{HELP}");
        return ExitCode::SUCCESS;
    }
    let options = match parse(command, args) {
        Ok(options) => options,
        Err(error) => {
            eprintln!("twig-index {command}: {error} (use --help)");
            return ExitCode::from(2);
        }
    };
    match inspect(command, &options) {
        Ok(()) => ExitCode::SUCCESS,
        Err(error)
            if error
                .downcast_ref::<io::Error>()
                .is_some_and(|error| error.kind() == io::ErrorKind::BrokenPipe) =>
        {
            ExitCode::SUCCESS
        }
        Err(error) => {
            eprintln!("twig-index {command}: {error}");
            ExitCode::FAILURE
        }
    }
}

fn inspect(command: &str, options: &Options) -> Result<()> {
    let db = Connection::open_with_flags(&options.db, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .map_err(|error| format!("Cannot open {}: {error}", options.db.display()))?;
    db.execute_batch("PRAGMA trusted_schema=OFF")?;
    let format: i64 = db.query_row("PRAGMA application_id", [], |row| row.get(0))?;
    let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    if format != 1415006535 || version != 11 {
        return Err("Expected a portable Twig index with schema version 11".into());
    }
    let interactive = io::stdin().is_terminal() && io::stdout().is_terminal();
    if interactive && (command == "browse" || (command == "du" && !options.summary)) {
        directory_exists(&db, &options.path)?;
        let root = (command == "browse").then(|| {
            options.root.as_deref().unwrap_or_else(|| {
                options
                    .db
                    .parent()
                    .filter(|p| !p.as_os_str().is_empty())
                    .unwrap_or(Path::new("."))
            })
        });
        if let Some(destination) = terminal::run(&db, &options.path, root, io::stdout().lock())? {
            drop(db);
            return open_shell(&destination);
        }
        return Ok(());
    }
    let stdout = io::stdout().lock();
    match command {
        "query" => query(&db, options, stdout),
        "du" => du(&db, options, stdout),
        _ => browse(&db, options, io::stdin().lock(), stdout),
    }
}

#[cfg(unix)]
fn open_shell(directory: &Path) -> Result<()> {
    use std::os::unix::process::CommandExt;

    let shell = std::env::var_os("SHELL")
        .filter(|shell| !shell.is_empty())
        .unwrap_or_else(|| "/bin/sh".into());
    let error = std::process::Command::new(&shell)
        .arg("-i")
        .current_dir(directory)
        .exec();
    Err(format!("Cannot open shell {}: {error}", Path::new(&shell).display()).into())
}

#[cfg(not(unix))]
fn open_shell(directory: &Path) -> Result<()> {
    let shell = std::env::var_os("COMSPEC")
        .filter(|shell| !shell.is_empty())
        .unwrap_or_else(|| "cmd.exe".into());
    let status = std::process::Command::new(shell)
        .current_dir(directory)
        .status()?;
    if !status.success() {
        return Err(format!("Shell exited with {status}").into());
    }
    Ok(())
}

fn local_directory(root: &Path, virtual_path: &str) -> Result<PathBuf> {
    let relative = virtual_path
        .strip_prefix('/')
        .ok_or("Expected an absolute virtual path")?;
    let relative = Path::new(relative);
    if relative
        .components()
        .any(|part| !matches!(part, Component::Normal(_)))
    {
        return Err("Invalid virtual directory path".into());
    }
    let root = root.canonicalize()?;
    let path = root.join(relative);
    let destination = path
        .canonicalize()
        .map_err(|error| format!("Cannot open local directory {}: {error}", path.display()))?;
    if !destination.starts_with(root) || !destination.is_dir() {
        return Err("Selected path is not a directory inside the local root".into());
    }
    Ok(destination)
}

fn query(db: &Connection, options: &Options, mut out: impl Write) -> Result<()> {
    directory_exists(db, &options.path)?;
    let prefix = format!("{}/", options.path.trim_end_matches('/'));
    let end = format!("{}0", options.path.trim_end_matches('/'));
    let mut statement = db.prepare(
        "SELECT rtrim(d.path, '/') || '/' || e.name, e.size_bytes,
                strftime(?10, e.mtime_ms / 1000.0, 'unixepoch')
         FROM index_directories d JOIN index_entries e ON e.directory_id=d.id
         WHERE d.present=1 AND (d.path=?1 OR (d.path>=?2 AND d.path<?3))
         AND instr(lower(e.name), lower(?4))>0
         AND (?5 IS NULL OR e.size_bytes>=?5) AND (?6 IS NULL OR e.size_bytes<=?6)
         AND (?7 IS NULL OR e.mtime_ms>=?7) AND (?8 IS NULL OR e.mtime_ms<=?8)
         ORDER BY e.size_bytes DESC, d.path, e.name LIMIT ?9",
    )?;
    let mut rows = statement.query(params![
        options.path,
        prefix,
        end,
        options.text,
        options.min_size,
        options.max_size,
        options.after,
        options.before,
        options.limit,
        UTC_TIMESTAMP_FORMAT
    ])?;
    while let Some(row) = rows.next()? {
        let path: String = row.get(0)?;
        let bytes: Option<i64> = row.get(1)?;
        let modified: Option<String> = row.get(2)?;
        writeln!(
            out,
            "{}\t{}\t{}",
            human_size(bytes),
            modified.as_deref().unwrap_or("-"),
            path.escape_debug()
        )?;
    }
    Ok(())
}

fn human_size(bytes: Option<i64>) -> String {
    bytes
        .and_then(|bytes| u64::try_from(bytes).ok())
        .map_or_else(|| "-".into(), super::human_bytes)
}

fn number(value: Option<i64>) -> String {
    value.map_or_else(|| "-".into(), |value| value.to_string())
}

fn directory_exists(db: &Connection, path: &str) -> Result<()> {
    let exists = db.query_row(
        "SELECT EXISTS(SELECT 1 FROM index_directories WHERE path=?1 AND present=1)",
        [path],
        |row| row.get::<_, bool>(0),
    )?;
    if !exists {
        return Err(format!(
            "Directory is absent from the index: {}",
            path.escape_debug()
        )
        .into());
    }
    Ok(())
}

fn du(db: &Connection, options: &Options, mut out: impl Write) -> Result<()> {
    directory_exists(db, &options.path)?;
    let mut statement = db.prepare(
        "WITH RECURSIVE tree(id, depth) AS (
             SELECT id, 0 FROM index_directories WHERE path=?1 AND present=1
             UNION ALL
             SELECT d.id, t.depth+1 FROM tree t JOIN index_directories d ON d.parent_id=t.id
             WHERE t.depth<?2 AND d.present=1 AND d.excluded_from_parent=0 AND d.rules_excluded=0
         )
         SELECT d.path, d.total_bytes, d.total_files, d.total_dirs
         FROM tree t JOIN index_directories d ON d.id=t.id
         ORDER BY (t.depth=0) DESC, d.total_bytes DESC, d.path",
    )?;
    let mut rows = statement.query(params![options.path, options.depth])?;
    while let Some(row) = rows.next()? {
        let path: String = row.get(0)?;
        let bytes: i64 = row.get(1)?;
        let files: i64 = row.get(2)?;
        let dirs: i64 = row.get(3)?;
        writeln!(out, "{bytes}\t{files}\t{dirs}\t{}", path.escape_debug())?;
    }
    Ok(())
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Sort {
    Name = 0,
    Size = 1,
    Modified = 2,
}

impl Sort {
    fn next(self) -> Self {
        match self {
            Self::Name => Self::Size,
            Self::Size => Self::Modified,
            Self::Modified => Self::Name,
        }
    }

    fn label(self) -> &'static str {
        match self {
            Self::Name => "name",
            Self::Size => "size",
            Self::Modified => "modified",
        }
    }
}

struct BrowseRow {
    label: String,
    directory: String,
    is_directory: bool,
    bytes: Option<i64>,
    modified: Option<i64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SearchKind {
    File,
    Directory,
}

impl SearchKind {
    fn label(self) -> &'static str {
        match self {
            Self::File => "File search",
            Self::Directory => "Directory search",
        }
    }
}

// Materialize the ordered matches once. Subsequent pages seek by the temporary rowid.
fn prepare_search(db: &Connection, text: &str, kind: SearchKind, sort: Sort) -> Result<()> {
    db.execute_batch("PRAGMA temp_store=FILE; DROP TABLE IF EXISTS temp.browse_matches;")?;
    let sql = match kind {
        SearchKind::File =>
            "CREATE TEMP TABLE browse_matches AS
             SELECT rtrim(d.path, '/') || '/' || e.name AS label, d.path AS directory,
                    0 AS is_directory, e.size_bytes AS bytes, e.mtime_ms AS modified
             FROM index_directories d JOIN index_entries e ON e.directory_id=d.id
             WHERE d.present=1 AND instr(lower(e.name), lower(?1))>0
             ORDER BY CASE ?2 WHEN 1 THEN e.size_bytes WHEN 2 THEN e.mtime_ms END DESC, d.path, e.name",
        SearchKind::Directory =>
            "CREATE TEMP TABLE browse_matches AS
             SELECT path AS label, path AS directory,
                    1 AS is_directory, total_bytes AS bytes, mtime_ms AS modified
             FROM index_directories
             WHERE present=1 AND path<>'/' AND instr(lower(name), lower(?1))>0
             ORDER BY CASE ?2 WHEN 1 THEN total_bytes WHEN 2 THEN mtime_ms END DESC, path",
    };
    db.execute(sql, params![text, sort as i64])?;
    Ok(())
}

fn selected_position(
    db: &Connection,
    path: &str,
    name: &str,
    is_directory: bool,
    sort: Sort,
) -> Result<i64> {
    let position = db.query_row(
        "WITH current_directory AS (
             SELECT id FROM index_directories WHERE path=?1 AND present=1
         ), siblings(name, sort_value, is_directory) AS (
             SELECT name, CASE ?4 WHEN 1 THEN total_bytes WHEN 2 THEN mtime_ms END, 1 FROM index_directories
             WHERE parent_id=(SELECT id FROM current_directory) AND present=1
             UNION ALL
             SELECT name, CASE ?4 WHEN 1 THEN size_bytes WHEN 2 THEN mtime_ms END, 0 FROM index_entries
             WHERE directory_id=(SELECT id FROM current_directory)
         ), target AS (
             SELECT sort_value, is_directory FROM siblings WHERE name=?2 AND is_directory=?3
         )
         SELECT count(*) FROM siblings s CROSS JOIN target t
         WHERE CASE WHEN s.sort_value IS NOT t.sort_value THEN
             s.sort_value IS NOT NULL AND (t.sort_value IS NULL OR s.sort_value > t.sort_value)
         ELSE s.is_directory > t.is_directory
              OR (s.is_directory = t.is_directory AND s.name < ?2) END",
        params![path, name, is_directory, sort as i64],
        |record| record.get(0),
    )?;
    Ok(position)
}

fn browse_page(
    db: &Connection,
    path: &str,
    search: bool,
    offset: i64,
    limit: i64,
    sort: Sort,
) -> Result<Vec<BrowseRow>> {
    let sql = if search {
        "SELECT label, directory, is_directory, bytes, modified FROM temp.browse_matches
         WHERE rowid>?1 ORDER BY rowid LIMIT ?2"
    } else {
        "SELECT * FROM (
             SELECT name, path, 1 AS is_directory, total_bytes AS bytes, mtime_ms
             FROM index_directories
             WHERE parent_id=(SELECT id FROM index_directories WHERE path=?1) AND present=1
             UNION ALL
             SELECT name, ?1, 0, size_bytes, mtime_ms FROM index_entries
             WHERE directory_id=(SELECT id FROM index_directories WHERE path=?1)
         )
         ORDER BY CASE ?4 WHEN 1 THEN bytes WHEN 2 THEN mtime_ms END DESC,
                  is_directory DESC, name LIMIT ?2 OFFSET ?3"
    };
    let mut statement = db.prepare(sql)?;
    let read = |row: &rusqlite::Row| {
        Ok(BrowseRow {
            label: row.get(0)?,
            directory: row.get(1)?,
            is_directory: row.get(2)?,
            bytes: row.get(3)?,
            modified: row.get(4)?,
        })
    };
    let rows = if search {
        statement.query_map(params![offset, limit], read)?
    } else {
        statement.query_map(params![path, limit, offset, sort as i64], read)?
    };
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

fn browse(
    db: &Connection,
    options: &Options,
    mut input: impl BufRead,
    mut out: impl Write,
) -> Result<()> {
    let mut path = options.path.clone();
    directory_exists(db, &path)?;
    let mut offset = 0;
    let mut search: Option<String> = None;
    let mut message = String::new();
    let mut line = String::new();
    loop {
        let rows = browse_page(
            db,
            &path,
            search.is_some(),
            offset,
            PAGE_SIZE + 1,
            Sort::Name,
        )?;
        if let Some(text) = &search {
            writeln!(out, "Search: {}", text.escape_debug())?;
        } else {
            writeln!(out, "Directory: {}", path.escape_debug())?;
        }
        for (index, row) in rows.iter().take(PAGE_SIZE as usize).enumerate() {
            let suffix = if row.is_directory { "/" } else { "" };
            let size = row.bytes.map_or_else(
                || "-".into(),
                |bytes| u64::try_from(bytes).map_or_else(|_| bytes.to_string(), super::human_bytes),
            );
            writeln!(
                out,
                "{:>2}  {:>12}  {}{suffix}",
                index + 1,
                size,
                row.label.escape_debug()
            )?;
        }
        if rows.is_empty() {
            writeln!(out, "(empty)")?;
        }
        if !message.is_empty() {
            writeln!(out, "{message}")?;
        }
        write!(
            out,
            "Page {} | number: select | n/p: next/previous | u: up | /text: search | q: quit\n> ",
            offset / PAGE_SIZE + 1
        )?;
        out.flush()?;

        line.clear();
        if input.read_line(&mut line)? == 0 {
            return Ok(());
        }
        message.clear();
        match line.trim() {
            "q" => return Ok(()),
            "n" if rows.len() > PAGE_SIZE as usize => offset += PAGE_SIZE,
            "p" if offset > 0 => offset -= PAGE_SIZE,
            "n" | "p" => message.push_str("No more pages in that direction."),
            "u" => {
                if search.take().is_none() {
                    path.truncate(path.rfind('/').unwrap_or(0).max(1));
                }
                offset = 0;
            }
            command if command.starts_with('/') && command.len() > 1 => {
                prepare_search(db, &command[1..], SearchKind::File, Sort::Name)?;
                search = Some(command[1..].to_owned());
                offset = 0;
            }
            command => {
                let selection = command
                    .parse::<usize>()
                    .ok()
                    .filter(|index| (1..=PAGE_SIZE as usize).contains(index))
                    .and_then(|index| rows.get(index - 1));
                match selection {
                    Some(row) if row.is_directory || search.is_some() => {
                        path.clone_from(&row.directory);
                        offset = if search.take().is_some() {
                            selected_position(
                                db,
                                &row.directory,
                                row.label.rsplit('/').next().unwrap_or_default(),
                                false,
                                Sort::Name,
                            )? / PAGE_SIZE
                                * PAGE_SIZE
                        } else {
                            0
                        };
                    }
                    Some(row) => {
                        message = format!(
                            "{} | {} bytes | modified (Unix ms): {}",
                            row.label.escape_debug(),
                            number(row.bytes),
                            number(row.modified)
                        );
                    }

                    None => message.push_str("Unknown command or row number."),
                }
            }
        }
    }
}
