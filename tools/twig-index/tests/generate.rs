use rusqlite::Connection;
use std::{fs, process::Command};

#[test]
fn cli_defaults_to_current_directory_and_replaces_old_entries() {
    let root = tempfile::tempdir().unwrap();
    fs::create_dir_all(root.path().join("音乐/empty")).unwrap();
    fs::write(root.path().join("音乐/song.txt"), b"hello").unwrap();
    fs::write(root.path().join(".hidden"), b"abc").unwrap();
    let run = || {
        Command::new(env!("CARGO_BIN_EXE_twig-index"))
            .current_dir(root.path())
            .output()
            .unwrap()
    };
    let first = run();
    assert!(
        first.status.success(),
        "{}",
        String::from_utf8_lossy(&first.stderr)
    );
    let db = Connection::open(root.path().join("twig-index.db")).unwrap();
    let totals: (i64, i64, i64, i64) = db.query_row(
        "SELECT total_files,total_dirs,total_bytes,scan_state FROM index_entries WHERE entry_key='.'",
        [], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))).unwrap();
    assert_eq!(totals, (2, 2, 8, 1));
    let empty: (i64, i64) = db
        .query_row(
            "SELECT listing_state,total_bytes FROM index_entries WHERE entry_key='音乐/empty'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    assert_eq!(empty, (1, 0));
    let time: i64 = db
        .query_row(
            "SELECT mtime_ms FROM index_entries WHERE entry_key='.hidden'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert!(time > 0);
    let integrity: String = db
        .query_row("PRAGMA integrity_check", [], |r| r.get(0))
        .unwrap();
    assert_eq!(integrity, "ok");
    fs::remove_file(root.path().join(".hidden")).unwrap();
    assert!(run().status.success());
    // An idle reader sees the committed in-place update on its next query.
    assert_eq!(
        db.query_row(
            "SELECT total_bytes FROM index_entries WHERE entry_key='.'",
            [],
            |r| r.get::<_, i64>(0)
        )
        .unwrap(),
        5
    );
    let next = Connection::open(root.path().join("twig-index.db")).unwrap();
    assert_eq!(
        next.query_row(
            "SELECT total_bytes FROM index_entries WHERE entry_key='.'",
            [],
            |r| r.get::<_, i64>(0)
        )
        .unwrap(),
        5
    );
    assert_eq!(next.query_row("SELECT COUNT(*) FROM index_entries WHERE name LIKE '.twig-index-%' OR name='twig-index.db'", [], |r| r.get::<_, i64>(0)).unwrap(), 0);
}

#[cfg(unix)]
#[test]
fn output_symlink_is_replaced_without_updating_its_external_target() {
    use std::os::unix::fs::symlink;
    let outside = tempfile::tempdir().unwrap();
    fs::write(outside.path().join("external"), b"keep").unwrap();
    let external_index = twig_index::generate(outside.path()).unwrap().output;
    let before = fs::read(&external_index).unwrap();
    let root = tempfile::tempdir().unwrap();
    fs::write(root.path().join("local"), b"hello").unwrap();
    symlink(&external_index, root.path().join("twig-index.db")).unwrap();
    let report = twig_index::generate(root.path()).unwrap();
    assert_eq!((report.files, report.bytes), (1, 5));
    assert_eq!(fs::read(&external_index).unwrap(), before);
    assert!(!fs::symlink_metadata(report.output).unwrap().is_symlink());
}

#[test]
fn explicit_directory_and_invalid_arguments() {
    let root = tempfile::tempdir().unwrap();
    let run = |args: &[&std::ffi::OsStr]| {
        Command::new(env!("CARGO_BIN_EXE_twig-index"))
            .args(args)
            .output()
            .unwrap()
    };
    assert!(run(&[root.path().as_os_str()]).status.success());
    assert!(run(&["--full".as_ref(), root.path().as_os_str()])
        .status
        .success());
    assert!(root.path().join("twig-index.db").is_file());
    assert_eq!(run(&["--unknown".as_ref()]).status.code(), Some(2));
    assert_eq!(
        run(&["one".as_ref(), "two".as_ref()]).status.code(),
        Some(2)
    );
    assert!(run(&["--help".as_ref()]).status.success());
    assert!(!run(&[root.path().join("missing").as_os_str()])
        .status
        .success());
    assert!(!run(&[root.path().join("twig-index.db").as_os_str()])
        .status
        .success());
}

#[test]
fn output_names_are_reserved_only_at_the_selected_root() {
    let root = tempfile::tempdir().unwrap();
    fs::write(root.path().join("twig-index.db"), b"previous output").unwrap();
    fs::write(
        root.path().join(".twig-index-abandoned.db"),
        b"unfinished output",
    )
    .unwrap();
    fs::create_dir(root.path().join("nested")).unwrap();
    fs::write(root.path().join("nested/twig-index.db"), b"data").unwrap();
    let report = twig_index::generate(root.path()).unwrap();
    assert_eq!((report.files, report.directories, report.bytes), (1, 1, 4));
    let db = Connection::open(report.output).unwrap();
    let format: String = db
        .query_row(
            "SELECT value FROM portable_metadata WHERE key='format'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(format, "twig-portable-index");
    assert_eq!(
        db.query_row(
            "SELECT COUNT(*) FROM index_entries WHERE entry_key='nested/twig-index.db'",
            [],
            |r| r.get::<_, i64>(0)
        )
        .unwrap(),
        1
    );
}

#[cfg(unix)]
#[test]
fn internal_symlinks_are_ignored_and_other_links_are_not_followed() {
    use std::os::unix::fs::symlink;
    let root = tempfile::tempdir().unwrap();
    let outside = tempfile::tempdir().unwrap();
    fs::write(outside.path().join("secret"), b"secret").unwrap();
    symlink(outside.path(), root.path().join("external")).unwrap();
    symlink(".", root.path().join("cycle")).unwrap();
    symlink("missing", root.path().join("dangling")).unwrap();
    let report = twig_index::generate(root.path()).unwrap();
    assert_eq!((report.files, report.directories, report.bytes), (0, 0, 0));
    let db = Connection::open(report.output).unwrap();
    assert_eq!(
        db.query_row("SELECT COUNT(*) FROM index_entries WHERE kind=2", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        2
    );
    assert_eq!(
        db.query_row("SELECT COUNT(*) FROM index_entries", [], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        3
    );
}

#[cfg(unix)]
#[test]
fn failed_scan_preserves_published_database_and_cleans_temporary_file() {
    use std::{ffi::OsString, os::unix::ffi::OsStringExt};
    let root = tempfile::tempdir().unwrap();
    twig_index::generate(root.path()).unwrap();
    let before = fs::read(root.path().join("twig-index.db")).unwrap();
    fs::write(
        root.path().join(OsString::from_vec(vec![0xff])),
        b"invalid name",
    )
    .unwrap();
    assert!(twig_index::generate(root.path()).is_err());
    assert_eq!(fs::read(root.path().join("twig-index.db")).unwrap(), before);
    assert!(!fs::read_dir(root.path()).unwrap().any(|entry| entry
        .unwrap()
        .file_name()
        .to_string_lossy()
        .starts_with(".twig-index-")));
}

#[cfg(unix)]
#[test]
fn unreadable_descendant_is_recorded_as_failed_and_scan_continues() {
    use std::os::unix::fs::PermissionsExt;
    let root = tempfile::tempdir().unwrap();
    twig_index::generate(root.path()).unwrap();
    let blocked = root.path().join("parent/lost+found");
    fs::create_dir_all(&blocked).unwrap();
    fs::write(blocked.join("secret"), b"secret").unwrap();
    fs::write(root.path().join("visible"), b"hello").unwrap();
    fs::set_permissions(&blocked, fs::Permissions::from_mode(0o000)).unwrap();
    // A privileged test process can still list mode-000 directories.
    let denied = fs::read_dir(&blocked).is_err();
    let result = Command::new(env!("CARGO_BIN_EXE_twig-index"))
        .arg(root.path())
        .output()
        .unwrap();
    fs::set_permissions(&blocked, fs::Permissions::from_mode(0o700)).unwrap();
    if denied {
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stderr)
        );
        assert!(String::from_utf8_lossy(&result.stderr).contains("lost+found"));
        let db = Connection::open(root.path().join("twig-index.db")).unwrap();
        let root_state: (i64,i64,i64,i64) = db.query_row(
            "SELECT total_files,total_bytes,skipped_dirs,scan_state FROM index_entries WHERE entry_key='.'", [],
            |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).unwrap();
        assert_eq!(root_state, (1, 5, 1, 1));
        let blocked_state: (i64,i64,i64) = db.query_row(
            "SELECT listing_state,scan_state,total_files FROM index_entries WHERE entry_key='parent/lost+found'", [],
            |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?))).unwrap();
        assert_eq!(blocked_state, (3, 3, 0));
        assert_eq!(
            db.query_row(
                "SELECT skipped_dirs FROM index_entries WHERE entry_key='parent'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            1
        );
    }
}

#[cfg(unix)]
#[test]
fn symlink_classification_uses_resolved_targets_and_path_boundaries() {
    use std::os::unix::fs::symlink;
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path().join("tree");
    let sibling = temp.path().join("tree-other");
    fs::create_dir_all(root.join("sub")).unwrap();
    fs::create_dir(&sibling).unwrap();
    fs::write(root.join("data"), b"hello").unwrap();
    symlink("../data", root.join("sub/relative")).unwrap();
    symlink(root.join("data"), root.join("absolute")).unwrap();
    symlink("absolute", root.join("chain")).unwrap();
    symlink(&root, sibling.join("back")).unwrap();
    symlink(sibling.join("back/data"), root.join("via-outside")).unwrap();
    symlink(&sibling, root.join("outside")).unwrap();
    symlink("outside/nonexistent", root.join("unresolved")).unwrap();
    let report = twig_index::generate(&root).unwrap();
    assert_eq!((report.files, report.directories, report.bytes), (1, 1, 5));
    let db = Connection::open(report.output).unwrap();
    let mut stmt = db
        .prepare("SELECT entry_key FROM index_entries WHERE kind=2 ORDER BY entry_key")
        .unwrap();
    let links: Vec<String> = stmt
        .query_map([], |r| r.get(0))
        .unwrap()
        .map(|r| r.unwrap())
        .collect();
    assert_eq!(links, ["outside", "unresolved"]);
}

#[cfg(unix)]
#[test]
fn unreadable_scan_root_still_fails_and_preserves_old_index() {
    use std::os::unix::fs::PermissionsExt;
    let root = tempfile::tempdir().unwrap();
    twig_index::generate(root.path()).unwrap();
    let before = fs::read(root.path().join("twig-index.db")).unwrap();
    fs::set_permissions(root.path(), fs::Permissions::from_mode(0o300)).unwrap();
    let denied = fs::read_dir(root.path()).is_err();
    let result = twig_index::generate(root.path());
    fs::set_permissions(root.path(), fs::Permissions::from_mode(0o700)).unwrap();
    if denied {
        assert!(result.is_err());
        assert_eq!(fs::read(root.path().join("twig-index.db")).unwrap(), before);
    }
}

#[cfg(unix)]
#[test]
fn readable_but_unsearchable_directory_is_skipped_when_rule_file_presence_cannot_be_checked() {
    use std::os::unix::fs::PermissionsExt;
    let root = tempfile::tempdir().unwrap();
    let blocked = root.path().join("data.bk/log");
    fs::create_dir_all(&blocked).unwrap();
    fs::write(blocked.join("secret"), b"secret").unwrap();
    fs::write(root.path().join("visible"), b"hello").unwrap();
    twig_index::generate(root.path()).unwrap();
    fs::set_permissions(&blocked, fs::Permissions::from_mode(0o400)).unwrap();
    let denied = fs::symlink_metadata(blocked.join("twig-excludes"))
        .is_err_and(|error| error.kind() == std::io::ErrorKind::PermissionDenied);
    let result = Command::new(env!("CARGO_BIN_EXE_twig-index"))
        .arg(root.path())
        .output()
        .unwrap();
    fs::set_permissions(&blocked, fs::Permissions::from_mode(0o700)).unwrap();
    if denied {
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stderr)
        );
        assert!(String::from_utf8_lossy(&result.stderr).contains("skipping"));
        assert!(!root.path().join("twig-index-error.log").exists());
        let db = Connection::open(root.path().join("twig-index.db")).unwrap();
        let totals: (i64, i64, i64) = db.query_row(
            "SELECT total_files,total_bytes,skipped_dirs FROM index_entries WHERE entry_key='.'",
            [], |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?))).unwrap();
        assert_eq!(totals, (1, 5, 1));
        assert_eq!(
            db.query_row(
                "SELECT listing_state,scan_state FROM index_entries WHERE entry_key='data.bk/log'",
                [],
                |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))
            )
            .unwrap(),
            (3, 3)
        );
        assert_eq!(
            db.query_row(
                "SELECT COUNT(*) FROM index_entries WHERE entry_key='data.bk/log/secret'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            0
        );
    }
}

#[cfg(unix)]
#[test]
fn unreadable_existing_rule_file_logs_failure_and_rolls_back_without_indexing_the_log() {
    use std::os::unix::fs::PermissionsExt;
    let root = tempfile::tempdir().unwrap();
    fs::create_dir(root.path().join("media")).unwrap();
    fs::write(root.path().join("media/file"), b"hello").unwrap();
    let output = twig_index::generate(root.path()).unwrap().output;
    let before = fs::read(&output).unwrap();
    let rules = root.path().join("media/twig-excludes");
    fs::write(&rules, "log\n").unwrap();
    fs::set_permissions(&rules, fs::Permissions::from_mode(0o000)).unwrap();
    let denied = fs::File::open(&rules).is_err();
    let run = || {
        Command::new(env!("CARGO_BIN_EXE_twig-index"))
            .arg(root.path())
            .output()
            .unwrap()
    };
    let first = run();
    let second = run();
    fs::set_permissions(&rules, fs::Permissions::from_mode(0o600)).unwrap();
    if denied {
        assert_eq!(first.status.code(), Some(1));
        assert_eq!(second.status.code(), Some(1));
        let stderr = String::from_utf8_lossy(&first.stderr);
        assert!(stderr.contains("scan failed:"));
        assert!(stderr.contains("failure log:"));
        let log_path = root.path().join("twig-index-error.log");
        let log = fs::read_to_string(&log_path).unwrap();
        assert!(log.contains("media/twig-excludes"));
        assert!(log.contains("Permission denied"));
        assert!(log.contains("Current directory: media"));
        assert_eq!(log.matches("time_unix_ms=").count(), 2);
        assert_eq!(
            fs::metadata(log_path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        assert_eq!(fs::read(&output).unwrap(), before);
        let next = run();
        assert!(
            next.status.success(),
            "{}",
            String::from_utf8_lossy(&next.stderr)
        );
        let db = Connection::open(output).unwrap();
        assert_eq!(db.query_row("SELECT COUNT(*) FROM index_entries WHERE name='twig-index-error.log' OR name='twig-excludes'",
            [], |r| r.get::<_, i64>(0)).unwrap(), 0);
        assert_eq!(
            db.query_row(
                "SELECT total_files,total_bytes FROM index_entries WHERE entry_key='.'",
                [],
                |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))
            )
            .unwrap(),
            (1, 5)
        );
    }
}

#[cfg(unix)]
#[test]
fn failure_logging_does_not_follow_an_existing_log_symlink() {
    use std::os::unix::fs::symlink;
    let root = tempfile::tempdir().unwrap();
    let outside = tempfile::tempdir().unwrap();
    let target = outside.path().join("keep");
    fs::write(&target, b"unchanged").unwrap();
    symlink(&target, root.path().join("twig-index-error.log")).unwrap();
    fs::write(root.path().join("twig-excludes"), "invalid/path\n").unwrap();
    let result = Command::new(env!("CARGO_BIN_EXE_twig-index"))
        .arg(root.path())
        .output()
        .unwrap();
    assert_eq!(result.status.code(), Some(1));
    assert!(String::from_utf8_lossy(&result.stderr).contains("cannot write failure log"));
    assert_eq!(fs::read(&target).unwrap(), b"unchanged");
}
