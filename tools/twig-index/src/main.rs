use std::{
    env,
    fs::{self, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
    process::ExitCode,
    sync::{
        mpsc::{self, Receiver, RecvTimeoutError},
        Arc,
    },
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use twig_index::{Progress, ProgressSnapshot};

mod inspect;

fn human_bytes(bytes: u64) -> String {
    let mut size = bytes as f64;
    for unit in ["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"] {
        if size < 1024.0 || unit == "EiB" {
            return format!("{size:.2} {unit}");
        }
        size /= 1024.0;
    }
    unreachable!()
}

fn report_progress(
    progress: &Progress,
    stop: Receiver<()>,
    interval: Duration,
    mut output: impl FnMut(ProgressSnapshot),
) {
    while matches!(stop.recv_timeout(interval), Err(RecvTimeoutError::Timeout)) {
        output(progress.snapshot());
    }
}

fn write_failure_log(
    directory: &Path,
    error: &dyn std::fmt::Display,
    state: &ProgressSnapshot,
) -> io::Result<PathBuf> {
    let root = fs::canonicalize(directory)?;
    let path = root.join("twig-index-error.log");
    let mut options = OpenOptions::new();
    options.create(true).append(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let mut log = options.open(&path)?;
    if !log.metadata()?.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Failure log must be a regular file",
        ));
    }
    let timestamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    writeln!(log, "time_unix_ms={timestamp} root={}\nFailed: {error}\nProgress: {} dirs | {} files | {} | skip {}\nCurrent directory: {}\n",
        root.display(), state.directories, state.files, human_bytes(state.bytes),
        state.skipped_errors, state.current_directory)?;
    log.sync_data()?;
    Ok(path)
}

fn main() -> ExitCode {
    let mut args = env::args_os().skip(1).peekable();
    let command = match args.peek().and_then(|arg| arg.to_str()) {
        Some("query") => Some("query"),
        Some("du") => Some("du"),
        Some("browse") => Some("browse"),
        _ => None,
    };
    if let Some(command) = command {
        args.next();
        return inspect::run(command, args);
    }
    let mut directory = None;
    let mut positional = false;
    let mut full_scan = false;
    for arg in args {
        if !positional {
            if arg == "--" {
                positional = true;
                continue;
            }
            if arg == "--full" {
                full_scan = true;
                continue;
            }
            if arg == "--help" || arg == "-h" {
                println!("Usage: twig-index [--full] [DIRECTORY]\n       twig-index <query|du|browse> --help\n\nRecursively index DIRECTORY (default: current directory).\nUpdate DIRECTORY/.twigindex.db in one transaction after a successful scan.\nInternal symlinks are ignored; other symlinks are never followed.\nInaccessible, missing and stale descendants are skipped with a warning.\nShow counts, size and current directory every 2 seconds on stderr.\nReuse unchanged directory listings and stored file metadata by default.\nRead .twigignore files for gitignore-style directory rules.\n\nOptions:\n  --full         Refresh all file metadata without reuse\n  -h, --help     Show help\n  -V, --version  Show version\n  --             Treat remaining arguments as a directory");
                return ExitCode::SUCCESS;
            }
            if arg == "--version" || arg == "-V" {
                println!("twig-index {}", env!("CARGO_PKG_VERSION"));
                return ExitCode::SUCCESS;
            }
            if arg.to_string_lossy().starts_with('-') {
                eprintln!(
                    "twig-index: unknown option: {} (use --help)",
                    arg.to_string_lossy()
                );
                return ExitCode::from(2);
            }
        }
        if directory.replace(PathBuf::from(arg)).is_some() {
            eprintln!("twig-index: expected at most one directory (use --help)");
            return ExitCode::from(2);
        }
    }
    let directory = directory.as_deref().unwrap_or(std::path::Path::new("."));
    let progress = Arc::new(Progress::default());
    let worker_progress = Arc::clone(&progress);
    let (stop, receiver) = mpsc::channel();
    eprintln!("Scanning {} ...", directory.display());
    let reporter = thread::spawn(move || {
        report_progress(
            &worker_progress,
            receiver,
            Duration::from_secs(2),
            |state| {
                eprintln!(
                    "{} dirs | {} files | {} | skip {} | {}",
                    state.directories,
                    state.files,
                    human_bytes(state.bytes),
                    state.skipped_errors,
                    state.current_directory
                );
            },
        );
    });
    let result = twig_index::generate_with_options(directory, &progress, full_scan);
    let _ = stop.send(());
    let _ = reporter.join();
    match result {
        Ok(report) => {
            println!(
                "Created {} ({} dirs | {} files | {} | skip {} | reuse {})",
                report.output.display(),
                report.directories,
                report.files,
                human_bytes(report.bytes as u64),
                report.skipped_errors,
                report.reused_directories
            );
            ExitCode::SUCCESS
        }
        Err(error) => {
            eprintln!("twig-index: scan failed: {error}");
            match write_failure_log(directory, error.as_ref(), &progress.snapshot()) {
                Ok(path) => eprintln!("twig-index: failure log: {}", path.display()),
                Err(log_error) => eprintln!("twig-index: cannot write failure log: {log_error}"),
            }
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timer_reports_while_scan_counters_are_idle_and_stops_promptly() {
        let progress = Progress::default();
        let (stop, receiver) = mpsc::channel();
        let (updates, received) = mpsc::channel();
        thread::scope(|scope| {
            let reporter = scope.spawn(|| {
                report_progress(&progress, receiver, Duration::from_millis(10), |state| {
                    updates.send(state).unwrap();
                });
            });
            assert_eq!(
                received.recv_timeout(Duration::from_secs(2)).unwrap(),
                ProgressSnapshot::default()
            );
            assert_eq!(
                received.recv_timeout(Duration::from_secs(2)).unwrap(),
                ProgressSnapshot::default()
            );
            stop.send(()).unwrap();
            reporter.join().unwrap();
        });
    }
}
