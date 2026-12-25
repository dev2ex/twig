# Phase 3: selective remote saves

Date: 2026-11-12. Branch: `feat/large-file-editor`, following `f92604fa`.

## Implemented capabilities

| Backend | Positioned overwrite | Append | Truncate | Sync |
| --- | --- | --- | --- | --- |
| SFTP | Yes | Yes | Yes | Advertised `fsync@openssh.com` v1; otherwise acknowledged writes only |
| SMB2/SMB3 | Yes | Yes | Yes | `smb2_fsync` |
| NFSv3/NFSv4.0 | Yes | Yes | Yes | `nfs_fsync` |
| FTP/WebDAV/SMB1 | No new selective editor capability | Full replacement retained | Full replacement retained | Existing replacement behavior |

`RandomWrite` is an optional capability, not a test of the scheme string. Opening an
editor handle never creates/truncates a file or sets the append flag. Before mutation,
only affected original 64 KiB pages are retained, including untouched boundary-page bytes
and any deleted original suffix. The cache itself preserves undo, without a duplicate old-
data spool. Writes still use the common staged save engine, complete positive short writes,
truncate last, and wait for sync and CLOSE before marking a snapshot saved.

The remote cost comparison is `2*S + H > N + C`: stage and send `S` changed bytes and cache
`H` missing affected bytes, versus uploading `N` complete-result bytes and caching `C`
missing original bytes for undo. Counts use interval metadata only and avoid Long overflow.
This includes a full-replacement cost absent from native-local rename: remaining originals
must be downloaded before their remote path changes. It is an IO-volume heuristic, not a
latency model; network round trips, disk speed and server behavior still matter.

## Transfer-byte comparison

`RemoteSelectiveSaveTest.selective versus complete replacement...` runs both saver paths
against a counter-instrumented backend and asserts exact complete output bytes. Original
size: **1,048,593 bytes**. Cache initially empty; UI opening/probing and protocol control
traffic are excluded. These are measured test counters, not wall-clock benchmarks.

| Edit | Selective original download | Selective upload | Replacement original download | Replacement upload |
| --- | ---: | ---: | ---: | ---: |
| Replace 10 bytes at offset 700,000 | 65,536 | 10 | 1,048,593 | 1,048,593 |
| Append 2 bytes | 0 | 2 | 1,048,593 | 1,048,595 |
| Delete final 1,000 bytes | 65,553 | 0 | 1,048,593 | 1,047,593 |
| Insert 3 bytes before final 1,000 bytes | 65,553 | 1,003 | 1,048,593 | 1,048,596 |

The 65,553-byte suffix retention is a full preceding 64 KiB page plus the original's final
17-byte page. Repeated saves reuse already retained pages. The production SFTP adapter was
also checked at the server: a 4-byte patch produced exactly one WRITE at offset 700,000
with length 4, with no full-result upload.

## Verification

- Core: 97 executed, zero failures/errors; one optional benchmark skipped. New tests include
  100 seeded selective saves followed by undo/save back to the initial bytes, partial writes,
  zero progress, open/read/write/truncate/sync/CLOSE failures, explicit recovery by replacement,
  cache reuse, save-strategy transitions, and the comparison table above.
- Selected app suites: 84 executed, zero failures/errors; one optional benchmark skipped.
  API 24/34 session tests verify capability routing, exact 3-byte patch and 4-byte append
  counters, truncate with no payload writes, no replacement uploads and undo across saves.
  Earlier rolling, IME, Activity recreation, highlighting and save regressions remain included.
- FTP/SFTP/WebDAV suites: 32 executed, zero failures/errors. Embedded MINA exercises actual
  SFTP non-truncating OPEN, WRITE, SETSTAT and advertised fsync packets. Another server session
  omits fsync and correctly returns acknowledged-only status. A server listener writes the
  patch then closes the connection before the WRITE acknowledgement; the client reports
  `PartialSave`, sends no automatic replay, later replaces explicitly and restores undo.
  FTP/WebDAV full-replacement regressions remain unchanged.
- Native SMB: 2 executions, zero failures/errors, through production Kotlin/JNI/vendored
  libsmb2 against isolated Samba servers (default SMB3 and an SMB2-limited server).
- Native NFS: 4 executions, zero failures/errors, through production Kotlin/JNI/vendored
  libnfs against isolated Ganesha VFS exports. NFSv3 and NFSv4.0 cover the existing complete
  round trip plus new patch/append/truncate/tail insert/undo/save flows.
- Total: **219 functional executions**, zero failures/errors, two opt-in timing benchmarks
  skipped. The [old timing comparison](README.md) was not rerun for this phase.

Native adapter tests use a 1 MiB + 17 byte binary source and compare complete downloaded
bytes after changes and after undo. Non-truncating open is checked before any edit. The
servers use disposable fixture directories, not existing user connections. Ganesha's MEM
fixture was rejected for byte-integrity testing because its default read behavior returned
synthetic bytes; the recorded NFS results use VFS backed by the host fixture filesystem.
Host SMB compilation uses a no-op Android-log shim, not a replacement SMB implementation.

## Reproduce

```sh
./gradlew :core-fs:test --offline
./gradlew :fs-network:test --offline \
  --tests '*SftpFileSystemTest' --tests '*FtpFileSystemTest' --tests '*RemoteWebDavEditorTest'
./gradlew :app:testFullReleaseUnitTest --offline \
  --tests 'com.twig.app.ui.largeeditor.*' \
  --tests '*TextViewerSaveAsTest' --tests '*TextFileCharsetTest' \
  --tests '*TextCharsetPickerTest' --tests '*CodeHighlighter*'
```

Build `libtwig_nfs.so` for the host from `fs-nfs/src/main/cpp` with the vendored libnfs and
JDK JNI headers. Against a **disposable writable VFS export**, not Ganesha MEM:

```sh
TWIG_NFS_NATIVE_DIR=/path/to/host-nfs-jni \
TWIG_NFS_TEST_HOST=SERVER TWIG_NFS_TEST_EXPORT=/export \
  ./gradlew :fs-nfs:testReleaseUnitTest --tests '*NfsLiveTest' --offline
```

Build `libsamba_jni.so` for the host from `fs-smb/src/main/cpp` with the vendored libsmb2,
JDK JNI headers and a host Android-log shim. On two **disposable writable shares**, configure
one server to negotiate SMB3 and one with `server max protocol = SMB2`:

```sh
TWIG_SMB_NATIVE_DIR=/path/to/host-smb-jni \
TWIG_SMB_EDIT_TEST_HOST=SMB3_SERVER TWIG_SMB_EDIT_TEST_HOST_2=SMB2_SERVER \
TWIG_SMB_EDIT_TEST_SHARE=edit TWIG_SMB_EDIT_TEST_USER=editor \
TWIG_SMB_EDIT_TEST_PASSWORD=fixture-pass \
  ./gradlew :fs-smb:testReleaseUnitTest --tests '*SmbSelectiveLiveTest' --offline
```

Without those environment variables, live tests skip instead of targeting a real server.
Default `editor` / `fixture-pass` credentials apply only to the isolated test fixtures.

## Build verification

Default full/libre APKs and the optional full NFS APK all built with release R8/resource
shrinking and vital lint, using the configured signing key. `tools/verify-apk.py` verified
version 1.18.1 (322), signing, native alignment, arm64-v8a/x86_64 contents and distribution
checks. Sizes reported: full 11.01 MiB, libre 10.95 MiB, full NFS 11.36 MiB.
[Recorded counts and artifact hashes](phase-3-checks.json) identify the checked outputs.
They are also retained under `build/large-editor-native/apks/` in this worktree.

```sh
./gradlew :app:assembleFullRelease :app:assembleLibreRelease --offline \
  --no-parallel --max-workers=1 --no-daemon \
  '-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8'
./gradlew :app:assembleFullRelease -PwithNfs=true --offline \
  --no-parallel --max-workers=1 --no-daemon \
  '-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8'
```

The NFS variant has the `-nfs.apk` suffix. Save copies of default flavor outputs before
switching the same variant to NFS if both are needed. No version bump, device installation,
phone UI automation or publication was performed.

## Limits

Selective saves are not atomic. A failed or unacknowledged mutation may have reached the
server; the editor preserves its snapshot, refuses blind selective retry and offers full
replacement/export. No transparent mutation reconnect/replay is introduced. Full remote
replacement remains a non-atomic backup/rename exchange, with its existing recovery rules.

Metadata conflict detection remains best effort; no protocol-wide lock or version-token
transaction is claimed. Server fsync success is a protocol acknowledgement of stable-storage
handling, not an independent power-loss experiment. Disk space for retained originals and
undo can still grow during long sessions. True phone latency, mobile packet loss, peak heap,
ACL/ownership behavior and additional server implementations remain to be validated.
