use rusqlite::Connection;
use std::{
    fs,
    path::Path,
    process::{Command, Output},
};
fn run(root: &Path, args: &[&str]) -> Output {
    Command::new(env!("CARGO_BIN_EXE_twig-index"))
        .current_dir(root)
        .args(args)
        .output()
        .unwrap()
}
fn rows(db: &Connection, sql: &str) -> i64 {
    db.query_row(sql, [], |r| r.get(0)).unwrap()
}
#[test]
fn cli_defaults_schema_paths_and_repeated_updates() {
    let root = tempfile::tempdir().unwrap();
    fs::create_dir_all(root.path().join("音乐/empty")).unwrap();
    fs::write(root.path().join("音乐/song.txt"), b"hello").unwrap();
    fs::write(root.path().join(".hidden"), b"abc").unwrap();
    for args in [vec![], vec![], vec!["--full"]] {
        let out = run(root.path(), &args);
        assert!(
            out.status.success(),
            "{}",
            String::from_utf8_lossy(&out.stderr)
        );
        assert!(String::from_utf8_lossy(&out.stdout).contains(".twigindex.db"));
        let db = Connection::open(root.path().join(".twigindex.db")).unwrap();
        assert_eq!(
            rows(
                &db,
                "SELECT total_bytes FROM index_directories WHERE path='/'"
            ),
            8
        );
        assert_eq!(rows(&db, "SELECT COUNT(*) FROM index_entries"), 2);
        assert_eq!(
            rows(
                &db,
                "SELECT listing_state FROM index_directories WHERE path='/音乐/empty'"
            ),
            1
        );
        assert_eq!(
            rows(
                &db,
                "SELECT COUNT(*) FROM index_records WHERE state=1 AND finished_ms IS NOT NULL"
            ),
            1
        );
        assert_eq!(
            rows(&db, "SELECT COUNT(*) FROM pragma_foreign_key_check"),
            0
        );
        assert_eq!(rows(&db,"SELECT COUNT(*) FROM pragma_table_info('index_entries') WHERE name IN ('path','entry_key','parent_key')"),0);
        assert_eq!(rows(&db,"SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"),3);
    }
    fs::remove_file(root.path().join(".hidden")).unwrap();
    assert!(run(root.path(), &[]).status.success());
    assert_eq!(
        rows(
            &Connection::open(root.path().join(".twigindex.db")).unwrap(),
            "SELECT total_bytes FROM index_directories WHERE path='/'"
        ),
        5
    );
}
#[test]
fn cli_arguments_and_missing_roots() {
    let root = tempfile::tempdir().unwrap();
    assert_eq!(run(root.path(), &["--unknown"]).status.code(), Some(2));
    assert_eq!(run(root.path(), &["one", "two"]).status.code(), Some(2));
    assert!(run(root.path(), &["--help"]).status.success());
    assert!(run(root.path(), &["--version"]).status.success());
    fs::create_dir(root.path().join("-dir")).unwrap();
    assert!(run(root.path(), &["--", "-dir"]).status.success());
    assert!(!run(root.path(), &["missing"]).status.success());
}
#[test]
fn reserved_output_and_log_names_are_root_scoped() {
    let root = tempfile::tempdir().unwrap();
    fs::create_dir(root.path().join("nested")).unwrap();
    for name in [
        ".twigindex.db",
        ".twigindex.db-wal",
        ".twigindex.db-shm",
        ".twigindex.db-journal",
        "twig-index-error.log",
        ".twig-index-abandoned.db",
    ] {
        fs::write(root.path().join(name), b"old").unwrap();
        fs::write(root.path().join("nested").join(name), b"x").unwrap();
    }
    let out = run(root.path(), &["--full"]);
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    let db = Connection::open(root.path().join(".twigindex.db")).unwrap();
    assert_eq!(
        rows(
            &db,
            "SELECT total_files FROM index_directories WHERE path='/'"
        ),
        6
    );
}
#[test]
fn gitignore_style_directory_rules_are_inherited_anchored_and_ordered() {
    let root = tempfile::tempdir().unwrap();
    for dir in [
        "log",
        "tmp/log",
        "tmp/cache/a/b",
        "tmp/keep",
        "public",
        "public-data",
        "a1",
        "a2",
        "!literal",
        "#literal",
    ] {
        fs::create_dir_all(root.path().join(dir)).unwrap();
        fs::write(root.path().join(dir).join("leaf"), b"x").unwrap();
    }
    fs::write(
        root.path().join(".twigignore"),
        "/log/\ntmp/cache/**\npublic*\n!public-data/\na[1-2]/\n\\!literal\n\\#literal\n",
    )
    .unwrap();
    fs::write(root.path().join("tmp/.twigignore"), "keep/\n").unwrap();
    fs::write(root.path().join("public-file"), b"xx").unwrap();
    let out = run(root.path(), &[]);
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    let db = Connection::open(root.path().join(".twigindex.db")).unwrap();
    assert_eq!(rows(&db,"SELECT COUNT(*) FROM index_directories WHERE path IN ('/log','/public','/a1','/a2','/!literal','/#literal','/tmp/keep')"),0);
    assert_eq!(
        rows(
            &db,
            "SELECT COUNT(*) FROM index_directories WHERE path IN ('/tmp/log','/public-data')"
        ),
        2
    );
    assert_eq!(
        rows(
            &db,
            "SELECT COUNT(*) FROM index_entries WHERE name='.twigignore'"
        ),
        0
    );
    assert_eq!(
        rows(
            &db,
            "SELECT COUNT(*) FROM index_entries WHERE name='public-file'"
        ),
        1
    );
}
#[cfg(unix)]
#[test]
fn internal_symlinks_are_ignored_external_links_are_recorded_and_output_link_is_replaced() {
    use std::os::unix::fs::symlink;
    let root = tempfile::tempdir().unwrap();
    let outside = tempfile::tempdir().unwrap();
    fs::create_dir(root.path().join("real")).unwrap();
    fs::write(root.path().join("real/file"), b"abc").unwrap();
    fs::write(outside.path().join("file"), b"outside").unwrap();
    symlink(root.path().join("real"), root.path().join("alias")).unwrap();
    symlink(root.path(), root.path().join("back")).unwrap();
    symlink(outside.path(), root.path().join("external")).unwrap();
    symlink(root.path().join("missing"), root.path().join("broken")).unwrap();
    symlink(
        outside.path().join("file"),
        root.path().join(".twigindex.db"),
    )
    .unwrap();
    let out = run(root.path(), &[]);
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(fs::read(outside.path().join("file")).unwrap(), b"outside");
    let db = Connection::open(root.path().join(".twigindex.db")).unwrap();
    assert_eq!(
        rows(&db, "SELECT COUNT(*) FROM index_entries WHERE kind=2"),
        2
    );
    assert_eq!(
        rows(
            &db,
            "SELECT total_bytes FROM index_directories WHERE path='/'"
        ),
        3
    );
    assert!(!fs::symlink_metadata(root.path().join(".twigindex.db"))
        .unwrap()
        .is_symlink());
}
#[test]
fn invalid_rules_preserve_output_and_write_failure_logs() {
    let root = tempfile::tempdir().unwrap();
    assert!(run(root.path(), &[]).status.success());
    let before = fs::read(root.path().join(".twigindex.db")).unwrap();
    fs::write(root.path().join(".twigignore"), [255]).unwrap();
    let failed = run(root.path(), &[]);
    assert_eq!(failed.status.code(), Some(1));
    assert!(String::from_utf8_lossy(&failed.stderr).contains("scan failed"));
    assert!(fs::read_to_string(root.path().join("twig-index-error.log"))
        .unwrap()
        .contains("Current directory:"));
    assert_eq!(fs::read(root.path().join(".twigindex.db")).unwrap(), before);
}
#[cfg(unix)]
#[test]
fn rule_symlinks_and_non_utf8_names_fail_safely() {
    use std::os::unix::{ffi::OsStringExt, fs::symlink};
    let root = tempfile::tempdir().unwrap();
    let outside = tempfile::tempdir().unwrap();
    fs::write(outside.path().join("rules"), b"*").unwrap();
    symlink(
        outside.path().join("rules"),
        root.path().join(".twigignore"),
    )
    .unwrap();
    assert!(!run(root.path(), &[]).status.success());
    fs::remove_file(root.path().join(".twigignore")).unwrap();
    fs::write(
        root.path().join(std::ffi::OsString::from_vec(vec![255])),
        b"x",
    )
    .unwrap();
    assert!(!run(root.path(), &[]).status.success());
    assert!(!root.path().join(".twigindex.db").exists());
}

#[test]
fn inspection_commands_read_an_existing_index_without_modifying_it() {
    use std::{io::Write, process::Stdio};

    let root = tempfile::tempdir().unwrap();
    fs::create_dir(root.path().join("Movies")).unwrap();
    fs::create_dir(root.path().join("Movies-extra")).unwrap();
    fs::write(root.path().join("Movies/Film.MKV"), [0; 2048]).unwrap();
    fs::write(root.path().join("Movies-extra/Other.mkv"), [0; 64]).unwrap();
    for index in 0..21 {
        fs::write(root.path().join(format!("entry-{index:02}")), []).unwrap();
    }
    assert!(run(root.path(), &[]).status.success());

    let db = root.path().join(".twigindex.db");
    let copy = root.path().join("offline.db");
    fs::rename(db, &copy).unwrap();
    Connection::open(&copy)
        .unwrap()
        .execute(
            "UPDATE index_entries SET mtime_ms = ? WHERE name = 'Film.MKV'",
            [1765812290000_i64],
        )
        .unwrap();
    let original = fs::read(&copy).unwrap();
    fs::remove_dir_all(root.path().join("Movies")).unwrap();

    let query = run(
        root.path(),
        &[
            "query",
            "mkv",
            "--db",
            "offline.db",
            "--path",
            "/Movies",
            "--min-size",
            "2048",
            "--max-size",
            "2048",
        ],
    );
    assert!(query.status.success(), "{:?}", query.stderr);
    let matches = String::from_utf8(query.stdout).unwrap();
    assert_eq!(matches, "2.00 KiB\t2025-12-15 15:24:50\t/Movies/Film.MKV\n");

    let du = run(root.path(), &["du", "--db", "offline.db"]);
    assert!(du.status.success(), "{:?}", du.stderr);
    assert_eq!(
        String::from_utf8(du.stdout).unwrap(),
        "2112\t23\t2\t/\n2048\t1\t0\t/Movies\n64\t1\t0\t/Movies-extra\n"
    );

    let mut browse = Command::new(env!("CARGO_BIN_EXE_twig-index"))
        .current_dir(root.path())
        .args(["browse", "--db", "offline.db"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    browse
        .stdin
        .take()
        .unwrap()
        .write_all(b"n\np\n/film\n1\n1\nu\nq\n")
        .unwrap();
    let output = browse.wait_with_output().unwrap();
    assert!(output.status.success());
    let pages = String::from_utf8(output.stdout).unwrap();
    assert!(pages.contains("Page 2"));
    assert!(pages.contains("Search: film"));
    assert!(pages.contains("Directory: /Movies\n"));
    assert!(pages.contains("Film.MKV | 2048 bytes"));
    assert_eq!(fs::read(copy).unwrap(), original);

    assert!(!run(root.path(), &["query"]).status.success());
    assert!(!root.path().join(".twigindex.db").exists());
    assert_eq!(
        run(root.path(), &["query", "--limit", "0"]).status.code(),
        Some(2)
    );
}

#[test]
fn busy_database_is_not_replaced() {
    let root = tempfile::tempdir().unwrap();
    assert!(run(root.path(), &[]).status.success());
    let path = root.path().join(".twigindex.db");
    let db = Connection::open(&path).unwrap();
    db.execute_batch("BEGIN EXCLUSIVE").unwrap();
    for args in [vec![], vec!["--full"]] {
        let out = run(root.path(), &args);
        assert!(!out.status.success());
        assert!(String::from_utf8_lossy(&out.stderr).contains("locked"));
    }
    db.execute_batch("PRAGMA user_version=42; COMMIT").unwrap();
    assert_eq!(
        rows(&Connection::open(path).unwrap(), "PRAGMA user_version"),
        42
    );
}

#[cfg(unix)]
#[test]
fn concurrent_generators_cannot_publish_even_with_full() {
    let root = tempfile::tempdir().unwrap();
    let lock = fs::File::open(root.path()).unwrap();
    lock.try_lock().unwrap();
    for args in [vec![], vec!["--full"]] {
        assert!(!run(root.path(), &args).status.success());
        assert!(!root.path().join(".twigindex.db").exists());
    }
}
