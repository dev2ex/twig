# Filesystem architecture and modules

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

Every backend (local / archives / FTP / SFTP / SMB / WebDAV / restic) presents the same
`FileSystem` + `XFile` interface to the UI, and cross-backend copy/move goes through
`CopyEngine` streaming over `openInput()/openOutput()`. **Adding a backend = adding one
FileSystem implementation, with zero changes to the UI or to copying.**
Every `XFile` carries a `scheme`; `FsRegistry.of(scheme)` finds the matching FileSystem.
Multiple servers of the same kind each get a unique scheme.

**Optional capability interfaces** (`core-fs/MediaServer.kt`): `FileSystem` itself is the
floor that "every backend must answer"; capabilities that only make sense for a few
backends get their own interface, implementations opt in with `: PlaybackProgress`, and
callers always do `FsRegistry.of(file) as? XXX` and fall back to the old path when they
get null. There are currently seven, most of them added for media servers:
`PlaybackProgress` (the backend owns playback position), `CoverSource` (the backend has
posters), `MediaInfoSource`, `LyricsSource`, `SearchSource`, `EpisodeSeries`, `SizeProbe` (the listing
has no byte count; a row can ask for its own — `:app`'s `SizeProbes` drives it per bound row,
never per listing).
Before adding a capability, decide whether *every* backend should be able to answer it —
if yes it belongs in `FileSystem`, otherwise it goes here; don't make 20 implementations
each write `= null`.

## Editor writes

`RandomWrite` (`core-fs/RandomWrite.kt`) is an optional editor capability for non-truncating
positioned mutation, truncate and sync. SFTP, SMB2/3 and NFSv3/v4.0 opt in. Handles never
reconnect/replay mutations; the editor stages changes and retains affected original cache
pages before writing. A remote replacement also downloads missing original pages for undo,
so its cost includes that transfer. SFTP stable sync requires its advertised fsync extension.

## Unix metadata

`UnixMetadataSource` (`core-fs/UnixMetadata.kt`) is a read-only capability for Unix properties.
Local storage uses an injected Android `lstat` reader, with root/Shizuku fallback only for
failed reads. `XFile.unixMode` carries the entry's own mode into listings; render its permissions after
folder counts and before size/time, without bind-time filesystem calls.
`Prefs.unixPermissionsOctal` defaults on and switches the list between octal and symbolic
notation. Octal labels have an outline shield matching count-icon size, tint and opacity.
The format choice participates in `uiSignature` and configuration backups. The independent,
default-off `Prefs.unixPermissions` display setting controls this row only, participates
in `uiSignature` and is included in configuration backups. The Unix properties tab stays
available with the setting off. When counts are enabled, reserve both count slots for rows
with permissions, including files and pending directory counts, when space permits.
`MetadataRow` reserves the trailing size/time first, then permissions, then both count slots;
leading groups that do not fit get zero layout bounds without changing their binding visibility.
They return on widening, and oversized size/time text truncates at the start.
The counts container exposes its first child's baseline so all metadata
text aligns across the nested layout. Numeric permissions, UID/GID, access/status-change times and available SELinux context belong in a dedicated
Unix properties tab, after all other tabs including Hash. Its initial loading tab uses listing metadata only;
unsupported backends have no Unix tab. General retains modification time and link targets.
`ctime` is inode status change, never creation time. Symlink attributes describe the link;
its listing size must still describe the followed stream for copy/resume checks.

## Modules

| Module | Purpose |
|---|---|
| `:core-fs` | Pure JVM: `XFile` / `FileSystem` / `FsRegistry` / `CopyEngine` |
| `:fs-local` | `LocalFileSystem` (java.io.File) + `priv/` privileged fallback (`PrivilegedShell`, shared by root and Shizuku) |
| `:fs-archive` | `ArchiveFileSystem` base + Zip (read/write, auto-detects GBK) / 7z (read-only) / tar (read-only, entries read by offset slicing) / gz·xz·bz2·zst (`SingleFileSystem`, one entry, stacks into tar.gz; zstd's decoder is injected by `:app` because this module is plain JVM); `ArchiveWriter` packing (zip/7z) across backends; encrypted archives (`ZipAes`/`ZipCrypto`/`ZipWriter`) |
| `:fs-archive-rar` | `RarFileSystem` (RAR4 + RAR5, read-only). **A separate module purely for licensing** — junrar is non-free and only ships in the full flavor, see [docs/lessons/rar-and-fdroid.md](../lessons/rar-and-fdroid.md) |
| `:fs-network` | `FtpFileSystem` / `SftpFileSystem` (SSHJ) / `WebDavFileSystem` (hand-written PROPFIND) / `S3FileSystem` (hand-written SigV4 + REST) / `JellyfinFileSystem` (Jellyfin + Emby, read-only virtual tree) |
| `:fs-smb` | `SmbFileSystem` — libsmb2 via NDK/JNI, read/write |
| `:fs-restic` | Read-only decrypting reader for restic repositories (pure Kotlin) |
| `:fs-zstd` | zstd JNI: `NativeZstd` (whole-block, restic) + `ZstdInputStream` (streaming, `.zst` archives) |
| `:git-lite` | Mini git in pure Kotlin (`GitRepo`/`ObjectStore`/`IndexFile`/patience `Diff`) for browsing worktree status and history; worktrees/submodules via `GitLayout` + `WorktreeGitFs` |
| `:app` | Dual-pane UI, permissions, mutations, viewers, terminal, SAF fallback, WiFi sharing service, website bookmarks and customization |

## Navigation and metadata APIs

**`resolve()` is for navigation; `stat()` is for metadata; `exists()` answers existence**
(settled 2026-09-18). Six backends return an optimistic stub from `resolve` (SFTP/SMB never
stat, FTP and restic assume a directory, an archive invents one, SAF drops the display name),
which is why building a file to write from it produced a directory and trusting its size
stopped network audio on the first read. `stat(path): XFile?` is the honest one — real type,
size, time, display name, or null. Its default lists the parent and matches **by path**
(a media server's name is a title, a SAF path is a URI), and local / archives / restic /
SFTP / WebDAV / SAF override it with a real stat. ★ For many entries of one directory, list
that directory once instead (`MusicEngine` and `CompareActivity.statSides` batch on purpose).
