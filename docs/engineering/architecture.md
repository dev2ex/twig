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

`ReadBatchSource` optionally supplies a task-owned `ReadBatch` filesystem for repeated
reads. `CopyEngine` uses it for copying across different schemes, closes it on success,
cancellation or failure, and retains ordinary readers for moves and same-scheme writes.
Remote ZIP browsing shares the parsed central directory across password probes,
listings and individual STORED/DEFLATED reads. The four most recently used indexes
are keyed by host scheme, path, size, modification time and filename encodings.
Each stream owns its channel and decoder. Local ZIPs and extraction batches open
fresh readers. Other compression methods use Commons Compress directly.

Archive batches retain one listing/index per archive; ZIP shares its parsed names and
seekable reader, and 7z shares its decoder. Distinct 7z siblings use physical archive
order to reduce decoder rewinds; interleaved directory trees or backward reads can
still restart a solid block. Readers belong to a transfer, never to a global cache
or another viewer. Recursive size planning also closes its own batch snapshot.
`ResumableWrite.findWriteEntries` validates owned partials and destination conflicts;
the default lists and propagates failures, while local storage inspects the named child
without repeatedly enumerating a growing directory.

`SequentialSource` supplies one current entry at a time without a filesystem registry
mount. `CopyEngine.transferSequential` owns its lifetime, processes physical archive
order, and shares copy conflicts, staging writes and checkpoints. Entry identities must
remain stable on retry and distinguish duplicate paths; only the current entry may
be opened. Streaming compressed-tar extraction uses this path instead of a cached tar.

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

`StorageSpaceSource` (`core-fs/StorageSpaceSource.kt`) optionally exposes the capacity
or quota applying to a directory, with available/used byte counts and a checked total.
Its blocking query is for worker threads; `knownStorageSpace` is a listing-populated,
IO-free snapshot for rendering. Unsupported or invalid quota data stays null, not
zero. Protocol behavior is documented in [WiFi sharing](wifi-sharing.md#storage-capacity-over-webdav).

`SourcePresentationSource` (`core-fs/SourcePresentation.kt`) optionally supplies IO-free,
display-only source type/name information. It never changes `XFile.name` or paths;
Twig WebDAV uses it for the immediate source rows of a marked all-sources endpoint.

## Editor writes

`RandomWrite` (`core-fs/RandomWrite.kt`) is an optional editor capability for non-truncating
positioned mutation, truncate and sync. SFTP, SMB2/3 and NFSv3/v4.0 opt in. Handles never
reconnect/replay mutations; the editor stages changes and retains affected original cache
pages before writing. A remote replacement also downloads missing original pages for undo,
so its cost includes that transfer. SFTP stable sync requires its advertised fsync extension.

`RandomOverwrite` allows a filesystem to offer a positioned writer for a particular file
without promising resize. SAF opens a non-truncating descriptor only for a selected
equal-length save. A null handle means the provider cannot do this before any mutation.
Only that outcome allows switching to replacement. A failed write, sync or close follows
the existing partial-save path.

## Unix metadata

`UnixMetadataSource` (`core-fs/UnixMetadata.kt`) is a read-only capability for Unix properties.
The permission editor uses the separate `UnixMetadataWrite` capability on native
local and SFTP regular files and directories. Local eligibility requires app
ownership or configured elevation. The filesystem may still reject a mode change.
UID and GID edits use the same writer for SFTP and native local paths with active
root access. The filesystem or server decides which ownership changes it accepts.
SFTP sends both IDs in one SETSTAT request, so metadata writes serialize the
read and update of the pair on each connection.
Local storage uses an injected Android `lstat` reader, with root/Shizuku fallback only for
failed reads. On API 27 and later, ordinary native entries reuse the millisecond
modification time from lstat. A combined read/write access check handles fully
accessible entries, with separate checks when either permission is missing.
Symlink listing sizes and timestamps still describe the target. SFTP exposes lstat mode, numeric UID/GID, size and access/modification times;
its unavailable inode change time is null. `UnixMetadataSource.linkTarget()` supplies raw
symlink contents; bulk callers pass `includeContext=false` to avoid unused SELinux reads.
`XFile.unixUid`/`unixGid` carry numeric ownership when listings or archive headers already
supply it. Transfer snapshots reuse complete listing attributes rather than stat each
source again; replacements refresh the destination attributes before staging.
`UnixMetadataWrite` is an optional destination capability for Unix attributes and symbolic
link creation. `TransferAttributes` excludes ctime, labels and ACLs; `TransferMetadata`
filters numeric ownership by `UnixMetadataSource.ownershipDomain` before applying it.
Local hooks use Android syscalls with the existing privileged fallback; SFTP uses SETSTAT
for regular entries and never follows a link to set attributes. Metadata failure preserves
completed content and is recorded separately from write failure. Directories are restored
after their descendants; sequential tar defers directory restoration until EOF. Transfer
confirmations default permission/owner preservation off; timestamp-only transfers skip source
Unix metadata queries and retain best-effort modification times without attribute warnings.
`XFile.unixMode` carries the entry's own mode into listings; render its permissions after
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
| `:fs-archive` | `ArchiveFileSystem` base + Zip (read/write, auto-detects GBK) / 7z (read-only) / tar (read-only, entries read by offset slicing) / gz·xz·bz2·zst (`SingleFileSystem`, one entry, stacks into tar.gz; zstd's decoder is injected by `:app` because this module is plain JVM); `ArchiveWriter` packing (zip/7z/tar.gz) across backends; encrypted archives (`ZipAes`/`ZipCrypto`/`ZipWriter`) |
| `:fs-archive-rar` | Read-only RAR4 + RAR5 through junrar, full only |
| `:fs-archive-unrar5j` | Read-only, single-volume RAR4 + RAR5 through unrar5j, libre only. Supports seekable remote sources, solid entries and encryption. Supports RAR4 PPMd and legacy filters. |
| `:fs-cloud` | Google Drive, OneDrive, Dropbox, MEGA and MediaFire over HTTPS, no vendor SDKs |
| `:fs-nfs` | NFSv3/v4 via libnfs |
| `:fs-network` | `FtpFileSystem` / `SftpFileSystem` (SSHJ) / `WebDavFileSystem` (hand-written PROPFIND) / `S3FileSystem` (hand-written SigV4 + REST) / `JellyfinFileSystem` (Jellyfin + Emby, read-only virtual tree) |
| `:fs-smb` | `SmbFileSystem` — libsmb2 via NDK/JNI, read/write |
| `:fs-restic` | Read-only decrypting reader for restic repositories (pure Kotlin) |
| `:fs-zstd` | zstd JNI: `NativeZstd` (whole-block, restic) + `ZstdInputStream` (streaming, `.zst` archives) |
| `:git-lite` | Mini git in pure Kotlin (`GitRepo`/`ObjectStore`/`IndexFile`/patience `Diff`) for browsing worktree status and history; worktrees/submodules via `GitLayout` + `WorktreeGitFs` |
| `:app` | Dual-pane UI, permissions, mutations, viewers, terminal, SAF fallback, WiFi sharing service, website bookmarks and customization |

## Adding a new source

Implement `com.twig.core.FileSystem` in a backend module. Register each instance
with `FsRegistry.register(fs)` and expose its root in the browser. Give each
connection a distinct scheme. Reuse the tree and transfer engine, and implement
optional capabilities for random writes, resumable transfers or server-side
copies when the backend supports them.

## SMB authentication

SMB2/3 uses the bundled libsmb2; SMB1 is an explicit, separate backend, never an
automatic downgrade after a connection failure. New connections leave the username
blank. Blank username and password request anonymous authentication; an explicit
`guest` with a blank password remains a guest login. Saved credentials are preserved.
The native credential bridge passes a NULL password only for anonymous access, not
for named accounts with empty passwords.

Session setup retains guest/anonymous flags, including locally known anonymous NTLM
authentication when a server omits its flag. Those sessions have no signing key and
are excluded from SMB3.1.1's mandatory TREE_CONNECT signing rule. Required signing
or encryption still rejects guest/anonymous sessions; authenticated sessions retain
normal signing/encryption. Connection teardown clears the session flags.

`python3 tools/test_smb_guest.py` builds the vendored library and tests disposable
`dperson/samba` fixtures on Linux. It covers SMB2.1/3.1.1, guest and anonymous
connections, share enumeration, file operations, named authentication, client/server
signing and encryption requirements, and same-share server-side file copy and rename. It requires a cached Docker image and does not
publish ports or mount host directories.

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

## Cloud drives

The JVM module `:fs-cloud` implements provider filesystems and REST calls without vendor SDKs.
Android browser launch and connection persistence live in `:app`.
The Cloud drives group mounts Dropbox, OneDrive, Google Drive My Drive, MEGA, MediaFire,
Nextcloud and ownCloud Server. The shared Nextcloud / ownCloud entry accepts the installation URL
(including any subdirectory), user ID and app password. Twig builds `remote.php/dav/files/{user}` with
one encoded user segment at mount time. File operations use the WebDAV backend
in `:fs-network`. Use the separate WebDAV group for custom DAV URLs.
WebDAV seeks start with a 64 KiB range and grow sequential windows up to 4 MiB.
Servers returning the whole response fall back to a sequential skip.
Dedicated Nextcloud / ownCloud Server mounts try DAV upload collections for files
over 8 MiB (up to 10000 parts). Numbered PUTs retry in the current session, and a
single MOVE assembles the file. An unsupported MKCOL (404, 405 or 501) falls back
to ordinary PUT before consuming input. Generic WebDAV always uses PUT.
MediaFire opens the official login page in the shared WebView profile. Connect exchanges
the current website cookies for a session and checks account identity and root listing.
The encrypted connection token contains the cookie snapshot, user agent and session.
On error 105, concurrent reads share a single session refresh from the saved cookies and retry once.
Backups omit this session. Edit the connection to sign in again after restoring
a backup or when cookies expire. Downloads require direct link access.
File revisions combine the quickkey and content hash for editor conflict checks.
Moves bind reads to a fresh revision and recheck it before deleting by key.
Recursive moves also compare child listings before deleting the source tree.
Folder creation, rename, same-name moves and trash use provider keys. Uploads spool to
app cache for SHA-256 and indexed units, then poll for a file key and check its path and size.
When the account already owns the hash, upload/instant creates the destination entry
with duplicate handling set to skip. Verify its key and size before reporting success.
The upload bitmap uses 16 units per word. A lost unit response triggers a fresh
bitmap check before retrying. Direct links are scoped to an open reader. Seek uses
bounded Range requests, falling back to sequential skipping on a full response.
Only a confirmed partial response enables efficient seeking. Quota comes from user/get_info.
MEGA mounts the personal Cloud Drive. Fixed-length uploads preserve native
128 KiB to 1 MiB MAC chunks, packing complete encrypted chunks into HTTPS
requests of at most 8 MiB. Only a successful producer can publish the node. Unknown-length streams stage
in the app cache. Same-directory renames preserve attributes, same-name moves use
the server and deletion moves nodes to the MEGA Rubbish Bin. Version 2 accounts sign in with email,
password and optional authenticator code. Only the session ID and master key are
persisted in the encrypted apiKey field. Edit the connection and enter the password
again to renew a session. A mount shares its account tree for 15 seconds across
child listings, metadata and downloads. Root refresh and mutation checks fetch a
fresh tree. Mutations invalidate it even on uncertain outcomes. An interrupted
batch retries the same ciphertext at its original offset. Node publication is never replayed.
MEGA seeks reuse one temporary HTTPS link per reader and renew it once on
expiry. A jump fetches a 64 KiB window from the preceding AES block boundary.
Consecutive windows grow up to 1 MiB. Sequential reads starting at zero follow
the native chunk boundaries and check the whole-file MAC at EOF, including
through RandomSource. Disjoint reads cannot verify the whole-file MAC.
Dropbox and OneDrive use case-insensitive sibling maps. New uploads request
provider-side conflict rejection, including session commits. Never delete a
rejected upload by path because it can belong to another writer.
Dropbox reads bounded ranges from files/download. Large uploads append 8 MiB
chunks to a live session before one empty finish call. An incorrect offset can
confirm a lost append response. Never replay an ambiguous final commit.
OneDrive uses the built-in client ID when the field is blank. To override it, register a public mobile and desktop client in Microsoft Entra
with redirect URI `http://127.0.0.1:53682/` (use the manifest for HTTP loopback),
delegated Files.ReadWrite and offline_access. Enter the custom application ID in the OneDrive dialog.
Twig uses the default drive ID as host. Store rotated refresh tokens only if
the saved connection still holds the token used to request the refresh. OneDrive range reads reuse the preauthenticated
download URL per source and refresh expired links once. Large uploads use 10 MiB
chunks and query the live session for the next expected offset after transient failures.
Session URLs remain in memory. An expired session fails the transfer.

Google Drive keeps up to
8192 path-to-ID mappings per mount for one minute. Revision-bound reads pin listed IDs. Path-only reads retry lookup once on HTTP 404.
Google Drive and MEGA verify the selected ID or handle before moving and deleting.
Move retries include the revision in the checkpoint key. Random reads request bounded HTTP ranges.
Seeks reset the window to 64 KiB. Consecutive windows double up to 4 MiB.
Validate both ends of the returned range before reading.
An open random source retains its file ID across seeks. On a cached path, stat
checks live metadata and parent links by ID. Missing mappings and mutations use
fresh listings. Throttled Drive GET requests back off up to three times.
Google Drive authorization saves the display name with email as fallback.
The root reports available and total storage using account-wide usage across
Google services. Unlimited accounts omit the capacity indicator.
Enable Drive API and enter a Desktop OAuth client ID and secret in the Google Drive dialog.
When editing Google Drive, OneDrive or Dropbox, select Sign in again to
restart OAuth with unchanged client settings. Name-only edits reuse credentials.
Browser authorization uses PKCE and a temporary HTTP listener on 127.0.0.1.
The saved connection stores the account email or drive ID as host, client ID as user,
client secret as password and refresh token as apiKey. Both secrets use
ConnectionStore encryption. Google Drive uploads stage in app cache until close.
Nonempty files use resumable sessions with 8 MiB chunks. On throttling, transient
network failures or 5xx responses, back off and probe the session for the confirmed
offset before continuing. A missing session permits one restart. Session URLs stay in memory.
Duplicate sibling names and names with
slashes fail listing because Twig identifies entries by path. Native Google
Docs export and shared drives are unsupported.

For a custom Dropbox app, register `http://127.0.0.1:53682/` exactly and enable account_info.read,
files.metadata.read, files.metadata.write, files.content.read and files.content.write.
Leave the optional app key blank to use the built-in key or enter a custom key. PKCE with offline access supplies the refresh token. The cloud
connection uses domain `dropbox` and includes the app key in its label to distinguish
app folders. Uploads above 8 MiB use sequential upload sessions.

### Sequential and sparse reads

Players and checkpointed copies use `openStreaming` for long reads with occasional seeks.
It defaults to `openRandom`. WebDAV, S3, Jellyfin/Emby and cloud drives reuse a
continuous response until a seek, while editors use bounded `openRandom` windows
when supported by the server. MEGA aligns playback seeks to cipher blocks and
verifies uninterrupted reads from the beginning. A backend with `CopyReadSource`
controls its own sequential copy requests.

### Cloud retry and same-connection transfers

A checkpointed copy to Google Drive, Dropbox (over 8 MiB) or OneDrive
(over 10 MiB) retains a session only in the failed task. Do not log or persist
upload URLs. Re-stage the input and compare its SHA-256 and destination before
reusing a session. Drive and OneDrive probe the server. Dropbox starts from the
last accepted append and corrects the cursor on an offset conflict. Clear the
Dropbox session before finish because its publication result may be ambiguous.
Blocking transfer workers install a scoped cancellation check. Retry delays and
poll intervals check it at most every 100 ms. In-flight network I/O can still
wait for a response or timeout. Skipping or completing a file drops its session. MediaFire rediscovers missing
units by hash when the server retains them.

Same-connection file copies stage under a unique sibling and pass through
CopyEngine validation before publication. Google Drive and Dropbox copy by API,
OneDrive polls a copy job without forwarding the Graph bearer token to the
monitor, MEGA references an existing node, and MediaFire uses instant upload
when a hash is available. Folder copies retain per-entry conflict handling.
Use native moves for free targets within a connection. MEGA and MediaFire
require unchanged names when changing directories.
