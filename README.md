<p align="center">
  <img src="docs/img/logo-square-256.png" width="96" alt="">
</p>

<h1 align="center">Twig</h1>

<p align="center"><strong>English</strong> · <a href="README.zh-CN.md">中文</a></p>

Twig is a lightweight dual-pane file manager for Android. Local folders, cloud drives,
network shares and archives expand in the same tree. Open an archive on your NAS
in one pane and a folder on your phone in the other, then copy just the files you need.

**Twig will always be open source. No ads, no tracking, and no collection of any of your data.**

If you enjoy Twig or find it useful, consider giving it a ⭐ or sharing it.

**Source version 1.20.1** · [Release history](docs/release-history.md) · Android 7.0+ · [GPL-3.0-only](LICENSE)

**[Download on GitHub](https://github.com/dev2ex/twig/releases/latest)** · **[F-Droid](https://f-droid.org/packages/com.twig.app/)** · [Choose an APK](#download) · [Storage sources](#storage-sources) · [Features](#features) · [Buttons and gestures](docs/buttons-and-gestures.md) · [Building](#building) · [Support](#support)

## Why Twig

- **One tree for all your files.** Expand network shares, cloud drives, archives, restic snapshots and Jellyfin or Emby libraries just like local folders.
- **Two panes for working across sources.** Browse your NAS alongside your phone. Copy, move, compress or extract files from one pane to the other, or compare folders and sync changes incrementally.
- **Play media directly from remote storage.** Watch with subtitles, skip intros and credits, resume where you left off or play the next episode automatically. Follow along with synchronised lyrics in the dedicated music player.
- **Edit and inspect files in place.** Edit large files as text or hex, browse SQLite databases, review Git changes or open a local or SSH terminal in the current directory.
- **Small and open source.** The arm64-v8a APK for Twig 1.20.0 was just [8.64 MiB](#size). No ads or tracking.

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02-dual-pane.png" width="88%" alt="Dual pane in landscape">
</p>

| One tree, every source | restic, decrypted on device | A Jellyfin library as a filesystem | Disk-usage treemap |
|---|---|---|---|
| ![](fastlane/metadata/android/en-US/images/phoneScreenshots/01-one-tree.png) | ![](fastlane/metadata/android/en-US/images/phoneScreenshots/03-restic-repository.png) | ![](fastlane/metadata/android/en-US/images/phoneScreenshots/04-media-server.png) | ![](fastlane/metadata/android/en-US/images/phoneScreenshots/06-space-map.png) |

<details>
<summary><strong>More</strong> — directory compare, Wi-Fi sharing, terminal</summary>

| Directory compare | Wi-Fi sharing | Built-in terminal |
|---|---|---|
| ![](fastlane/metadata/android/en-US/images/phoneScreenshots/05-directory-compare.png) | ![](fastlane/metadata/android/en-US/images/phoneScreenshots/07-wifi-sharing.png) | ![](fastlane/metadata/android/en-US/images/phoneScreenshots/08-terminal.png) |

</details>

<details>
<summary><strong>More screenshots</strong> — browsing, media servers, viewers, SQLite, sharing, terminal</summary>

**Browsing**

| Favourites across every source | Long-press menu on a folder | Copying between two sources | Packing into the other pane |
|---|---|---|---|
| ![](docs/img/screenshots/browse-favourites.webp) | ![](docs/img/screenshots/browse-folder-menu.webp) | ![](docs/img/screenshots/browse-copy.webp) | ![](docs/img/screenshots/browse-compress.webp) |

**Sources, appearance and shortcuts**

| A document tree named after the app that granted it | Elevated access: root or Shizuku | Light theme, landscape | Shortcuts on the home screen |
|---|---|---|---|
| ![](docs/img/screenshots/browse-document-tree.webp) | ![](docs/img/screenshots/settings-elevated-access.webp) | ![](docs/img/screenshots/browse-light-theme.webp) | ![](docs/img/screenshots/shortcuts-home-screen.webp) |

**Media servers and music**

| An Emby library's "Latest" | Music player with waveform | Playlist |
|---|---|---|
| ![](docs/img/screenshots/media-emby-latest.webp) | ![](docs/img/screenshots/media-music-player.webp) | ![](docs/img/screenshots/media-music-playlist.webp) |

**Viewers and compare**

| Text viewer, hand-written highlighting | Hex viewer | Text compare with merge arrows | A saved comparison, synced from its row |
|---|---|---|---|
| ![](docs/img/screenshots/viewer-text.webp) | ![](docs/img/screenshots/viewer-hex.webp) | ![](docs/img/screenshots/compare-text.webp) | ![](docs/img/screenshots/compare-saved.webp) |

**SQLite**

| Browse tables in the file tree | Search across all tables | Edit a row |
|---|---|---|
| ![Browse tables in the file tree](docs/img/screenshots/sqlite-browse.png) | ![Search across all tables](docs/img/screenshots/sqlite-search.png) | ![Edit a row](docs/img/screenshots/sqlite-edit.png) |

**Sharing, terminal and git**

| Another Twig found over UDP | A share mounted back as WebDAV | Git status beside a terminal | A command pinned to the home screen |
|---|---|---|---|
| ![](docs/img/screenshots/share-devices-found.webp) | ![](docs/img/screenshots/share-as-webdav.webp) | ![](docs/img/screenshots/terminal-git.webp) | ![](docs/img/screenshots/terminal-command-shortcut.webp) |

</details>

---

## Download

The version above tracks the source tree; downloads follow the published releases.
Signed APKs are attached to every [GitHub release](https://github.com/dev2ex/twig/releases/latest):

| File | Take it if |
|---|---|
| `Twig-<version>-full.apk` | **You are not sure.** arm64-v8a + x86_64, with read-only RAR via junrar |
| `Twig-<version>-libre.apk` | You want free software throughout, with read-only RAR via unrar5j |
| `Twig-<version>-full-arm64-v8a.apk` / `-x86_64.apk` | You want a smaller download for one architecture |
| `Twig-<version>-full-armeabi-v7a.apk` | 32-bit ARM devices |

All of them are signed with the same key, so any one installs over any other. The
certificate's SHA-256 is `196f633e942bf4f32f875b98c8ff181138256ba329a63364e3a39f154c1a5e62`.

**Automatic updates** without a store: add `https://github.com/dev2ex/twig` to
[Obtainium](https://github.com/ImranR98/Obtainium). A release carries several APKs, so
set *Filter APKs by Regular Expression* to pick one, or Obtainium will ask every time and
cannot update in the background — `-full\.apk$` for the default build, `-libre\.apk$` for
the free one.

**[Get Twig on F-Droid](https://f-droid.org/packages/com.twig.app/)**: the `libre`
build uses unrar5j for read-only RAR. It shares the GitHub
APKs’ signing key and is verified through reproducible builds. F-Droid automatically tracks stable
release tags; updates appear after its build and repository publication steps.

---

## Features

[Storage](#storage-sources) · [Browsing](#browsing) · [Compare](#compare) · [Viewers and player](#viewers-and-player) · [Media servers](#media-servers) · [Terminal](#terminal) · [Git](#git) · [Websites](#websites-and-page-customization) · [Wi-Fi sharing](#wi-fi-sharing) · [Security](#security)

### Storage sources

#### Local storage and Android permissions

- **Local files** use standard Android file permissions. Downloads to direct local files can resume when you retry the failed task.
- **Private space** belongs to Twig, is excluded from system backups and is deleted on uninstall.
- **SAF document trees** use grants from the Android file picker without requiring all-files access. Providers with seekable files allow direct jumps. Writable, seekable descriptors can support same-length edits. Insertions and deletions require rewriting the file. Twig cannot resume writes to SAF destinations. The provider controls cloud upload retries.
- **Restricted folders** such as `Android/data/` can use persistent SAF grants for the whole directory or individual apps where Android allows it. Root or Shizuku can also grant access to protected paths. Readable paths such as `/system` and `/vendor` open directly even when listing `/` is blocked. Read-only mounts stay read-only.
- **Installed apps** appear as a read-only tree. Copying a split app packages the base APK and its `split_config.*` files together as an XAPK.

#### Network storage and cloud drives

- **Network storage:** expand a protocol to add a server. Leave the SMB share path blank to list all visible shares.
- **Cloud drives:** choose **Add cloud drive** and select a provider. Google Drive requires a desktop OAuth client ID and secret with the Drive API enabled. Use the installation URL for Nextcloud or ownCloud, or plain WebDAV for custom DAV paths.
- **Media servers:** Jellyfin and Emby are read-only.

✓ means supported, — means Twig has no dedicated implementation. Named commands require server support. Check **Auto-recovery** for brief outages during upload and **Resume** for manual retries after a task fails.

| Source | Random read | Random write | Auto-recovery during upload | Resume | Server-side copy | Server-side move | Implementation |
|---|---|---|---|---|---|---|---|
| FTP | REST | — | — | ✓ | — | RNFR/RNTO | Commons Net |
| SFTP | ✓ | ✓ | — | ✓ | copy-data / cp | rename | SSHJ |
| SMB 2/3 | ✓ | ✓ | — | ✓ | COPYCHUNK | rename | libsmb2 · JNI |
| SMB 1 | ✓ | — | — | ✓ | — | — | jcifs-ng |
| NFS v3/v4 | ✓ | ✓ | — | ✓ | — | — | libnfs |
| WebDAV | Range | — | — | — | COPY | MOVE | HTTP |
| Nextcloud · ownCloud | Range | — | Retry chunk² | — | COPY | MOVE | HTTP |
| S3 | Range | — | — | — | CopyObject / multipart | Copy + delete | SigV4 · REST |
| Google Drive | Range | — | Resume at confirmed offset | Nonempty files³ | files.copy | Update parent | REST |
| Dropbox | Range | — | Resume at confirmed offset | > 8 MiB³ | copy_v2 | move_v2 | REST |
| OneDrive | Range | — | Resume at confirmed offset | > 10 MiB³ | Async copy | Update parent | REST |
| MEGA | ✓ | — | Retry chunk | — | Node copy | ✓ | HTTPS |
| MediaFire | Range¹ | — | Send missing chunks | If retained by server | Instant upload by hash | ✓ | REST |
| Jellyfin · Emby | Range | — | — | — | — | — | REST |

- **Random reads** let Hex, the large text editor and remote archive readers jump to the bytes they need. FTP requires REST and HTTP sources need Range support. ¹ MediaFire checks the download link for Range support first. Playback and downloads favor continuous reads to avoid repeated waits on large files and high-bitrate video.
- **Random writes** let editors save just the changed regions. Other writable sources may require a full re-upload on save.
- **Auto-recovery during upload** applies to chunked transfers. On transient errors Twig can continue from a confirmed offset or resend failed chunks within the active session. Retries are limited. ² Nextcloud and ownCloud require a dedicated connection and a compatible upload endpoint. Plain WebDAV uses a single PUT.
- **Resume** depends on the destination. Downloads from WebDAV to direct local files can resume, while uploads to plain WebDAV restart. Resuming a partial file requires a known, unchanged source size and modification time. Cancelling, dismissing the failure dialog or losing the app process discards the checkpoint.
- ³ **Cloud retries** reread the source into local cache and verify its contents. If the destination and bytes match and the session is valid, only the remaining bytes need uploading. Remote sources still need downloading again. An expired session or a Dropbox finish request may require restarting the file.
- **Server-side copy and move** keep the bytes off the phone. Both ends must use the same connection and, for SMB, the same share. Copies operate per file. SFTP's `cp` path requires SSH command execution and hard links. S3 moves copy then delete. MEGA and MediaFire keep the original name on cross-folder moves. Renaming in place is separate. Twig can stream files through the phone when a shortcut is unavailable.

#### Archives and backups

| Format | Operations | How Twig reads and creates files |
|---|---|---|
| **ZIP** | **Read + write**, legacy GBK names detected | Mounted as a filesystem; opens like a folder |
| **7z** | Read + **create** (LZMA2) | commons-compress + xz |
| **tar** | Read + **create** | Entries are contiguous, so they are read by slicing — a nested archive inside opens without being unpacked first |
| **gz / xz / bz2 / zst (zstd)** | Read-only | One stream, not an archive: mounted as a single entry, so `foo.tar.gz` opens to `foo.tar` and expands again — `.tgz`/`.txz`/`.tbz2`/`.tzst` included |
| **RAR** | Read-only (RAR4 + RAR5) | junrar in `full`, unrar5j in `libre` (single-volume) |
| **Encrypted archives** | Read zip/7z/rar, **create** AES-256 zip/7z | WinZip AES and legacy ZipCrypto written by hand |
| **restic** | Read-only, decrypted | Written from scratch; repo format v1 and v2 |

- **Recent restic locations** restore directories inside snapshots, unlocking the repository when needed. The latest-snapshot alias follows the newest snapshot.

- **Remote RAR:** both builds read archive data on demand on sources with efficient random access, without downloading the whole archive.

You can create and extract archives across sources. Long-press an archive and choose **Extract to…** to open the extraction dialog.
Pick a directory in the opposite pane or save beside the archive. The dialog streams
`.tar.gz`, `.tar.xz`, `.tar.bz2` and `.tar.zst` (including shorthand extensions)
directly to the destination without caching an intermediate tar file. Batch extraction
and copying entries out of ZIP and 7z archives reuse readers to reduce repeated
parsing and decompression.

The compression dialog remembers the last ZIP, 7z or tar.gz format and Fast / Standard / Store level across launches, even if cancelled. Store with tar.gz creates a plain `.tar`. Choose a destination in the opposite pane or save beside the sources. Password-protected 7z encrypts file names by default, with an option to leave them visible. ZIP file names remain visible.

### Browsing

#### Tree and panes

- **Current directory.** Tap a folder to expand it in place. The last folder you tap becomes the default destination for new folders, copies and moves.
- **Pane layout** in Settings → Display chooses Follow screen orientation (the default),
  Single pane or Dual pane. Dual panes sit side by side, including on portrait tablets;
  single-pane mode supports animated swipe switching in either orientation. Long-press
  the pane-switch button to pin the current directory on the other side and switch to it.
- **Pane roots.** Choose which roots appear in each pane in Display settings. Private space is visible by default.
- **Keep branches open:** tap a folder icon to pin its branch while opening others; tap it again to collapse and unpin. Display settings can also allow multiple expanded branches without pinning.
- **Path buttons:** tap the address bar to reveal ancestor buttons; tap a parent to show its direct children. Automatic tree indentation reclaims space as ancestors scroll away. Display settings can hide the toolbar or the single-pane address bar, or place the address bar below the file list.
- **Go to path**: type a path on any root — a server, internal storage, a removable
  volume, a document tree, a favourite — and the tree expands its way down to that
  directory or file, connecting the server on the way if it is not open yet.
  Long-press or double-tap the path bar to edit the current directory’s path.
- **Long-press Up** to bring the highlighted current directory back into view.
  If its row is already visible, the same gesture collapses the tree.
- **Favourites and recent locations** remember the connection name and path so they work across restarts.
- **Restores your last position** across restarts, level by level, releasing
  control the moment you touch the list. With position memory off, favourites
  expand by default.
- **More storage roots:** internal and removable storage can be hidden or reordered; additional shared-profile storage roots appear beside primary storage when available.
- **SD cards and USB drives** appear as separate roots with their names and capacities. Use SAF or elevated access when direct reads are unavailable.
- **Android/data grants.** Filter by app name or package name to request access to an individual app folder. App folders display their icons. Directory probing is optional because some systems hide existing paths.
- Display settings can show only the current user’s internal storage, skipping discovery
  of other shared profiles.

#### Selection and transfers

- Multi-select, cross-pane copy and move with progress and cancellation, mkdir,
  rename, recursive delete, clipboard-style paste, and sharing multiple selected
  files through the system chooser. Checks span directories; folding clears checks inside that branch. Tap the path-bar count to review or clear the selection.
  Copy/move and compression offer **Keep directory structure**, starting at the highest
  selected or containing folders and previewing relative output paths without storage ancestors.
  Compression names the archive after a single enclosing folder; keeping directory
  structure omits that folder layer inside it. File-menu compression names the batch after the pressed entry.
  Check or uncheck a starting item, then long-press another item's checkbox in the same
  directory to repeat that action across the whole range in display order, including
  both endpoints, in lists or grids. Items outside the range retain their selection.
  Use **Pattern** to select or deselect files and folders by keyword or wildcard.
- The transfer progress dialog keeps the screen on and dims it when idle. Touch the screen to restore brightness. Dismiss the dialog to restore normal screen timeout while the transfer continues.
- Choose copy/move destinations directly in the opposite pane. Optionally tap rows to
  toggle selection once items are checked; external multi-file pickers select by tapping.
  Enable the hidden **Duplicate** action to confirm editable copy names; hold it to make
  numbered copies immediately. Hold **Rename** to apply the same numbering to the originals.
- **Open as…** lets you choose an opening mode for a file. Set default apps in file
  properties or save an opening mode in a file shortcut.
- **Retry failed transfers** from the failure dialog, or skip the failing item and
  continue. Completed files are retained. See the **Resume** column under
  [Network storage and cloud drives](#network-storage-and-cloud-drives) for remote destinations.
- **Share remote files** with background preparation, progress and cancellation.
  Completed files are cached for reuse. Directly readable local files and remote files
  with a known size up to 512 KiB can be shared directly.
- **Trash** for ordinary writable local shared storage, on the original volume.
  Restore or permanently purge individual entries or batches; an empty trash root hides
  automatically. Network, SAF-only and privileged deletions use permanent deletion instead.
  Delete and purge jobs have background progress and stop between backend calls when cancelled.
  Long-press Delete to recycle without confirmation only when every selected item can
  use the trash; permanent deletions still require confirmation.
- **Share into Twig** to copy incoming files or save shared text as a UTF-8 file with an
  editable name. The destination picker has two panes, sorting, search and history, and
  follows the browser's fullscreen and toolbar-placement settings.
- **Batch rename** selected files and folders with live original/new-name previews.
  Replace text or use regular expressions, choose case sensitivity, and target names,
  extensions or both. Add numbering before or after names with a configurable start
  and zero padding, insert or overwrite text at a zero-based character offset from the beginning (left)
  or end (right), or change case (including English title case,
  with common short prepositions, articles and conjunctions lowercase except at the start
  or end of a title/subtitle). Templates accept `{name}`
  (without extension), `{ext}` (including the dot), `{number}`, and `{date}` (modification
  date as `yyyyMMdd`). Insertion offsets beyond a name’s length stop at the opposite edge;
  offset 0 inserts a prefix or suffix. Overwrite starts at the same position and replaces
  characters to its right, extending the name if needed. Duplicate and existing destination names are checked
  before renaming.

#### Search, indexes and disk usage

- **File indexes and instant search:** long-press a supported directory and choose **Generate index**. Browse saved indexes under **Index**, even when the source is offline; use complete indexes for properties and storage usage. Long-press Search to search indexed names as you type alongside the system media library, filter libraries and entry types, or see recently added media when the query is empty. Search is also available from Twig’s launcher shortcuts.
- **Server-side indexes:** [twig-index](tools/twig-index/README.md) is a standalone Rust CLI that scans a server directory and writes `.twigindex.db` without an Android SDK or database service. Build it and run `twig-index /srv/media`, then long-press that directory in Twig and choose **Import index**. The [twig-index guide](tools/twig-index/README.md) covers ARM64 builds, scheduled updates and its terminal browser, search and space-usage tools.
- **Treemap disk usage** (SpaceSniffer style) embedded in the pane, pinch to zoom,
  with a reset-zoom button and the same long-press actions as the tree. Returning to the tree
  retains recursive sizes, proportional backgrounds and descending size order. Child folding
  retains the scan; folding its target or an ancestor clears it. Analyzed rows temporarily use list view.
- **SQLite:** browse tables and views in the tree, search and filter rows, inspect BLOBs and export CSV. Edit local table rows and confirm SQL changes before applying them. See [SQLite browsing](docs/sqlite-browser.md) for source and size limits.

#### Display and properties

- **Browser controls:** choose an OLED black theme, reorder root items and action buttons,
  and show or hide individual actions. Favorites and websites support inline drag ordering.
  Optionally put the toolbar at the bottom. Back can close, confirm exit or navigate up
  the tree before closing/exiting; Back-triggered exits always require confirmation.
  Completion vibration and foreground completion notifications are separate, default-off
  settings; background results and transfer failures retain a notification.
- **Long-press shortcuts** on browser controls: copy/move/compress immediately, create
  a text file, apply numbered renames, open directory sorting or refresh
  selected thumbnails. Terminal and music controls also offer direct actions.
- **File and folder menus** can be customized in Settings: choose which actions appear and their order. On supported sources, properties also allow editing Unix permissions, UID and GID.
- **Directory details** include optional direct folder/file counts, with a local-only
  scope by default. Empty local directories hide their expand indicators. Symbolic links
  show badges and target paths; Unix properties and optional permission rows are available
  where the source supplies them, including permission rows on SFTP.
- **Folder icons** distinguish common local directories such as Downloads, Pictures
  and Music; favourites retain their directory or installed-app icons.
- **Grid view** adapts the column count to the pane width. Thumbnails can be toggled separately.
- **Folder sorting and views:** set global defaults or separate overrides for a folder's
  sorting and list/media-grid/all-files-grid view. Each override can optionally apply to
  subfolders; a folder's own setting wins, followed by its nearest recursive ancestor,
  then the global default. Files and folders can each use natural or alphabetical
  name order in either direction, and each group can come first. Natural order puts `file2` before `file10`.
- **Thumbnails** for images and videos on local and network sources, with an optional
  remembered playback-progress bar inside video thumbnails.
- **Optional folder/file counts** beneath local and SMB directories, off by default;
  configurable date formats, including the system region's format.
- **Property cards** inline under a row: EXIF, media tracks, app info, hashes —
  tap the left edge to show or hide them, and swipe between tabs. Basic fields
  appear before slower media details finish loading. Multi-selection has an inline
  card for aggregate size and counts.
- **App inspection** in Properties → App: signing certificates, Activities,
  declared shortcuts, services, receivers and providers. Launch accessible
  Activities and shortcuts directly; long-press a launchable Activity to pin it
  to the home screen.

#### Apps, file pickers and shortcuts

- **Split-APK bundles install directly**: `.xapk`, `.apks` and `.apkm` are read out of
  the archive and written to a `PackageInstaller` session, so a bundle from a mirror
  installs without a helper app.
- **Twig works as a file picker**, both for other apps (`GET_CONTENT`) and for its
  own imports — which is how you can pick a file from inside an SMB share or an
  archive, something the system picker cannot do.
- **Home-screen shortcuts** for both directories (reveal in the tree) and individual
  files. A file shortcut also picks *how* it opens — automatic dispatch, as text, as
  hex, or with one specific app chosen at pin time (a shortcut can't re-show a
  resolver on every tap) — and its icon reuses an already-cached thumbnail when one
  exists. Runs in its own task, so tapping one never routes through the main screen.

Launchers such as Nova also list **Twig shortcut** and **Twig command shortcut** in
their shortcut/action picker. Select a directory, file or website and confirm, or
select a command location and configure its command with the same dialog used in
Twig. SFTP locations use SSH. Local directories (including `/`) use the app uid
unless **Use privileged session** is checked. This defaults off and follows the
privilege provider selected in Settings: Root (su) or Shizuku. Saved shortcuts keep
the chosen provider and Shizuku uid; an unavailable or changed identity fails
rather than falling back to another shell. The launcher can bind the result to an icon gesture (swipe up/down)
without adding another home-screen icon. Temporary archive/restic/git mounts cannot
be selected because they cannot be reopened after a process restart.

### Compare

- **Directory compare** in the Beyond Compare style: two trees aligned row by row with
  a status column between them — side by side in landscape, one side at a time in
  portrait with the status column always visible. Either side can be *any* source, and
  small files are compared by content rather than by size and timestamp. Full-content
  comparison can also be requested for larger files. Read failures are reported as
  errors and excluded from sync.
- **One-way sync** in a direction you pick explicitly (left or right, never "the active
  side"), **incremental** by default — push what is missing or different and leave the
  target's extra files alone — or **mirror**, which deletes them. Items that are newer
  on the target are listed separately and are *not* overwritten unless you tick them.
- **Saved comparisons** sit on the tree next to favourites, so a pair you check often is
  one tap away and can be synced straight from its row.
- **Text compare** with two columns, synchronised horizontal scrolling and per-hunk merge
  arrows; **image compare** side by side with linked zoom and pan.
- **Binary compare in hex.** Whether a file is binary is only knowable after reading it, so a
  pair that turns out to be binary — or too large for the text view — is handed on to the hex
  comparison instead of dead-ending. Offsets are aligned as they are, with no resynchronisation,
  which is the honest answer for firmware and patched binaries; the shorter side is padded with
  blank rows so the difference at the tail stays reachable.

### Viewers and player

[Large-file text and hex editors](#large-file-text-and-hex-editors) · [Video and audio player](#video-and-audio-player) · [Dedicated music player](#dedicated-music-player) · [Media servers](#media-servers)

Every viewer reads through `FsRegistry`, so local, in-archive and remote files
all work the same way.

- **EPUB:** read progressively, jump to chapters and see cover thumbnails in the file list.
- **Animated images:** GIF and animated WebP play in the image viewer on Android 9+.
- **PDF reader** on the platform renderer: continuous or single-page scrolling,
  double-tap to crop the page margins away, text selection, and full-text search
  where the system provides it (Android 15+). Encrypted PDFs can be opened on
  Android 15+, with the option to remember passwords.
- Static SVG viewing with sharp zoom. Image viewer with downsampling, horizontal or vertical swipes to switch images,
  plus a slideshow that starts on the first image found while still scanning. Selection
  stays in sync with the file pane, shows its count in the viewer, and returning locates
  the current image in the tree.

#### Large-file text and hex editors

- Text viewer with hand-written syntax highlighting, multiple themes, pinch-to-zoom and
  a Markdown preview mode. Text and Markdown support right-to-left text. Place
  text line numbers on either side or hide them. Markdown preview supports additional HTML tags
  and configurable soft line breaks.
- **Text encoding** follows the BOM, then strict UTF-8, then your ordered fallback list (GB18030 by default). Reopen a file with a specific encoding to remember that choice, or select Auto to restore detection. Twig saves in the original encoding and asks before switching to UTF-8 if it cannot represent your edits.
- **Large-file editing** includes regex replacement, undo and redo, line jumps, encoding selection and keyboard shortcuts. Text and Hex editors can save changed regions on sources with random writes.
- **Hex editor** supports virtual scrolling, a draggable scrollbar, offset jumps, byte-range edits and search and replace in text or hex.
- Writable local and SAF documents and text files open in external editors with save-back
  access. Apps without an edit handler use viewing; Twig’s own network and archive sources
  continue to provide read-only handles.

[Editor guide](docs/large-file-editor.md)

#### Video and audio player

- **Format support.** Twig uses Media3 and FFmpeg software decoding for AVI,
  M2TS, HDMV audio tracks and PGS subtitles, with two-stage
  automatic fallback when a system decoder crashes. Seeking in M2TS can be slow.
- **Episode auto-play**: the queue comes from the server on Jellyfin/Emby, and
  from filename numbering (`SxxExx`, `E01`, bare digits) everywhere else. Previous
  and next buttons appear only when a queue could actually be worked out
- **Opening and ending skips** apply to videos recognised as one series with at least
  two episodes; episode numbers need not be consecutive. Tap the opening button at
  the end of the opening, or the ending button at the start of the credits, to remember
  boundaries shared by the series. Tap a marked button again to clear it.
  Playback starting inside the opening skips to its end; reaching the ending boundary
  advances to the next episode, or finishes playback on the last episode.
- **Continue watching** has its own tab in History for unfinished local videos and
  videos on saved file-server connections. Resume, start over or locate their folder;
  removing an entry hides it without deleting its saved position. Opening or seeking
  must be followed by ten continuous seconds of playback before progress is updated.
  Completed episodes keep the next episode available even with auto-play off.
- **Playback preferences** remember manually selected audio/subtitle tracks and
  picture scaling for the next episode and when reopening a file
- **Start videos with audio off** in Settings → Player disables audio tracks when opening
  a video or episode. Audio-only playback is unaffected. Enable sound through the audio-track
  button; silent playback leaves other music playing.
- **Playback controls** include swipe seeking, brightness/volume gestures and
  temporary speed-up while holding the screen; embedded and external subtitles
  can be selected alongside audio tracks. Long-press the audio or subtitle button to
  mute or toggle subtitles. Network playback retries interruptions, and unsupported
  Dolby Vision Profile 7 falls back to HDR10. Text subtitle size and color are configurable,
  and video controls hide after ten seconds of inactivity. Loop the current video for
  the session or replay it after it ends.

#### Dedicated music player

- **Music across sources.** Play local, network and SAF tracks, and organise them
  in playlists. Files inside mounted archives and backups can play in temporary
  queues while their source remains mounted.
- **Cover art and lyrics.** The interface takes its colours from the cover; tap to
  switch between cover and lyrics, or see both side by side in landscape. Swipe
  horizontally on the cover to change tracks, or vertically to adjust media volume
  with an in-player percentage display.
- **Synchronised bilingual lyrics** from sidecar LRC files, embedded tags or the
  media server. Tap a timed lyric to seek to that line; the waveform also acts as
  a seek bar.
- **Playlist management** with favourites, name/metadata search, sorting, manual
  drag-to-reorder, shuffle and repeat. Append tracks from M3U/M3U8 files or recursively
  from a directory, with duplicate tracks skipped. Export saved playlists as `.m3u8` files.
- **Background playback** with notification, lock-screen and headset/Bluetooth
  controls. The notification includes Like and Exit, and a native playback timer where
  the system displays it. The last queue can be restored when reopening the player.
  Exit through the player menu, notification, or by long-pressing Shuffle.

### Media servers

One implementation covers both — Emby is where Jellyfin was forked from, so the
endpoints share a lineage — and it adds **no dependencies**: OkHttp was already
here, and `org.json` ships with Android.

- The tree mirrors **the libraries that actually exist on the server**, under the
  names you gave them — not a fixed list of types. A movie library expands to
  every movie, a TV library to every series (seasons only when there is more than
  one), a music library to Albums / Album artists / Artists / Folders.
- **Playback position syncs both ways.** Continue Watching is the server's list,
  not a second private copy, and it keeps the server's ordering rather than the
  sort you picked for file browsing.
- **Posters, tags, lyrics and external subtitles all come from the API.** Reading
  the media file to get any of this used to cost seconds per track over a network.
  Continue Watching shows landscape stills; libraries show portrait posters at
  their true aspect ratio.
- **Search uses the server's index**, so a film scraped to a localised title is
  still found under its original name.
- Read-only by design: there is no upload API, and `DELETE /Items/{id}` would
  delete the real file on the server.

### Terminal

- **Local, SSH and privileged shells.** Open a local system shell or an SSH session
  in the selected directory, with multiple sessions and a switcher at the top.
  Root and Shizuku shells have a separate, clearly labelled entry. Local shells
  use a real PTY, supporting interactive terminal programs.
- Tap HTTP or HTTPS links in local or SSH output. SSH and Shizuku also support tapping OSC 8 link titles to open web pages.
- **From files to commands and back.** “Open terminal here” starts at the directory
  you are browsing. “Locate current directory” brings the shell's working directory
  back into the file tree, including remote SSH paths when the shell reports its
  current directory.
- **Extra keys for touch screens.** Two rows put `CTRL`, `ALT`, `SHIFT`, `ESC`, `TAB`,
  arrows, Home/End, Page Up/Down and common shell symbols within reach. Tap `SHIFT`,
  then an arrow or `TAB`, to send the combination; hold an arrow to repeat it.
- **Shift combinations for interactive tools.** Examples include `Shift+←` to open
  a question for answering in [Codex], and `Shift+Tab` to cycle permission modes in [Claude Code].
- **A dedicated pipe key (`|`).** Connect one command's output to the next—for
  example, `ls -l | grep .apk`—without switching to the phone keyboard's symbol
  pages. Pipelines make it practical to filter logs, search output and combine
  command-line tools.
- **Soft-keyboard control.** A toolbar button explicitly shows or hides the Android
  keyboard. Tapping a prompt opens it; programs that hide the cursor avoid opening
  it automatically. Keyboard and orientation changes resize the terminal, including
  the remote SSH PTY.
- **Customise the terminal.** Import a font and a Termux-compatible
  `colors.properties` scheme, or use the defaults. Pinch to change text size;
  terminal colours also apply to the extra-key bar, independently of the app theme.
- **Keep screen on** can keep the session visible; the display dims after the system's
  idle timeout and returns to its previous brightness on interaction.
- **Command shortcuts**: leave the command blank to open a terminal at the chosen
  location, or attach a command to an SFTP directory, server or local directory,
  run it in a terminal or silently in the background, and pin it to the home screen.
  Local commands use the app uid unless the default-off **Use privileged session** is selected.

### Git

- `:git-lite` implements `GitRepo`, `ObjectStore`, `IndexFile` and a patience
  `Diff` from scratch
- Status and history views, side-by-side diff sharing the text viewer's highlighter;
  Git rows show added and deleted line counts
- Local repositories read directly; SFTP repositories over remote `git` exec
- **Worktrees and submodules** handled properly, including the case where the
  absolute path recorded in `gitdir:` does not exist on this machine
- A virtual **Worktrees** node listing the repository's other worktrees, each
  opening into its own full status/branches/history view

### Websites and page customization

- **Web search and websites:** configure a search homepage and query template, choose a system search handler, and optionally share a bookmark's page settings across its exact hostname. Website links offer copy, share and opening in the default browser.

Keep a self-hosted dashboard, web music player or favourite site in Twig's **Websites**
root, and tinker with the page to make it feel a little more like your own app.
Each bookmark opens in its own
task through Android's system WebView; pin it to the home screen for direct access.
Opening an already-running website returns to its existing page rather than loading
the URL again.

Twig can also open HTTP(S) links from other apps in temporary website tasks. They use
website defaults and enter the bookmark list only through **Add website**. Long-press
the **Websites** root to edit defaults: display choices initialise new bookmarks;
shared JavaScript, CSS, hidden-element and blocking rules apply to existing pages too.
A site's own User-Agent overrides the shared value; its scripts, styles and rules are
combined with the shared settings.

Expand **Websites → Add website…**, enter a name and URL, then choose how it opens.
Long-press its tree entry to edit it or add a home-screen shortcut. Site settings cover:

- **Display and gestures:** fullscreen, separate toolbar/status/navigation bar controls,
  screen orientation, desktop mode, pull to refresh at the top of the page, scroll
  direction locking and optional text-selection suppression. Double-tap toggles the
  toolbar by default; turn it off for sites that use their own double-tap gestures.
- **Page customization:** expand **Advanced** to add JavaScript, CSS and CSS selectors
  for elements to hide. Restyle a dashboard, remove a banner or add your own page tools.
  JavaScript runs after page load; scripts, styles and hidden elements apply to the
  saved site's same-origin main page.
- **Requests and login:** custom User-Agent, manual request headers and HTTP Basic
  authentication. Saved Basic credentials and header values use Twig's encrypted
  secret storage. Headers apply to same-origin GET page navigation, not every API or
  resource request.
- **Resource blocking:** one domain or URL pattern per line, with `*` wildcards, to
  block matching image, script or API requests exposed by WebView. Plain domains include
  subdomains. These are manual resource rules, not a full ad-block filter-list engine;
  they do not block main-page navigation.
- **Tinker on the page:** the toolbar's **Web debugging** panel provides a console,
  JavaScript execution, CSS preview and an element picker. Copy a selector or HTML,
  hide an element, and save your changes back to the bookmark. For desktop DevTools,
  enable **Computer debugging (session)** and use `chrome://inspect/#devices` with
  USB debugging; some Android development builds force WebView debugging on.
- **Downloads:** HTTP(S) downloads go to `Downloads/twig` by default. Confirm the file
  name or choose another writable destination through Twig's own picker, including
  connected storage, with transfer progress and cancellation.
- **File uploads:** choose one or multiple files through Twig's own picker, including
  files on connected storage, according to the page's upload request.
- **Camera, microphone and location:** each bookmark has separate ask/allow/deny
  controls for its saved HTTPS origin. Capture and location also require Android
  permissions; temporary pages always ask. New bookmarks do not inherit permission
  grants, and changing a bookmark's origin resets them.
- **Prevent screenshots:** an independent per-site option, off by default, also
  controls recent-task previews after unlocking.
- **Run in background:** an opt-in setting, off by default, keeps a live website session
  under a foreground service with a notification, for media or other page tasks.
  Close the page or use the notification to end it. It improves background survival;
  it cannot guarantee uninterrupted execution under Android power management or a
  site's own pause logic.

Cookies and login state persist in Twig's shared WebView profile, separate from your
other browsers; bookmarks are not isolated account containers. Website compatibility
depends on the installed system WebView.

When Twig's master password is enabled, opening a website or returning to its task
requires unlocking Twig if it is locked. Cookies and the live page are retained,
and opted-in background sessions continue. While locked, website windows block screenshots
and recent-task previews; after unlocking, the site's **Prevent screenshots** setting applies.

### Wi-Fi sharing

Enter the address shown by Twig in a computer browser to browse folders and download files with HTTP Range support. Finder, Windows Explorer and another copy of Twig can mount the same address over **WebDAV**. Nearby Twig devices can discover the share over UDP and save it as a connection.

- **Access** defaults to read-only. Enable writes for drag-and-drop file and folder uploads with conflict handling.
- **Invitations** use a sign-in-free link or QR code for the current session. HTTP Basic authentication is also available.
- **Android file picker** access includes active shares, with optional write access.
- **Background sharing** uses a foreground service and a Wi-Fi lock. The HTTP/1.1 server runs directly on `ServerSocket`.

### Security

- Passwords, API keys, tokens and key passphrases are **encrypted at rest**. A random
  256-bit data key encrypts the fields and is itself wrapped either by a hardware-backed
  Keystore key (the default, invisible) or by scrypt over a master password. Turning the
  master password on or off only rewraps that one key — not a byte of field ciphertext is
  rewritten. No new dependency: scrypt comes from the Bouncy Castle already in the APK.
- The master password is an **app lock checked at every entry point** — the main UI,
  "open with Twig", "copy to…", the file picker, the terminal shortcut and the remote
  command shortcuts, launcher-configured actions, and website tasks. **Lock** drops the
  key from memory while music, terminals and sharing keep running. Directly pinned file
  shortcuts are an exception: local and SAF files need no decrypted secret
  to open, so those skip the prompt entirely — only a shortcut to a server file gates,
  since reconnecting there does need the saved (encrypted) credentials.
- **Fingerprint unlock** through the platform `BiometricPrompt` (not androidx.biometric —
  zero APK cost) exists alongside the master password, which stays the root key.
- **Config backup** (`.twigbak`): connections, settings and website bookmarks (including
  scripts, styles and rules) as JSON, optionally encrypted
  with a separate export password, and written through Twig's own directory picker — so a
  backup can go straight to SMB, WebDAV or S3. Import merges rather than replaces, and
  tokens, host keys and the data key are never exported. Website bookmark lists are
  restored as a whole; their Basic credentials and headers are re-encrypted for the
  destination device. Folder-specific sorting/view settings and website defaults are
  included. WebView cookies, login sessions and private-space files are not included.

---

## Size

<details>
<summary>APK sizes by variant and component</summary>

Measured on the signed 1.20.0 release APKs (R8 + resource shrinking; MiB = 1,048,576 bytes):

| | Size |
|---|---|
| Full APK (`arm64-v8a` + `x86_64`) | 10.70 MiB |
| Libre APK (`arm64-v8a` + `x86_64`) | 10.71 MiB |
| **Full APK, `arm64-v8a` only** | **8.64 MiB** |
| Full APK, `x86_64` only | 8.78 MiB |
| Full APK, `armeabi-v7a` only | 8.43 MiB |

Where it goes (compressed entries inside the full `arm64-v8a` APK):

| Component | Size |
|---|---|
| `classes*.dex` (all our code plus every JVM dependency) | 4.09 MiB |
| `libffmpegJNI.so` | 1.39 MiB |
| Bouncy Castle data files | 30 KiB |
| Resources (`resources.arsc` + `res`) | 2.36 MiB |
| `libsamba_jni.so` (libsmb2) | 194 KiB |
| `libtwig_nfs.so` (libnfs) | 171 KiB |
| `libtwigzstd` / `libtermux` / `libtwigpty` | 115 KiB |

</details>

---

## Building

versionCode 343 · minSdk 24 · targetSdk 36 · compileSdk 36

Use JDK 21 and the Android SDK/NDK versions pinned in `app/build.gradle.kts`.

```bash
./gradlew :app:assembleFullDebug       # installable debug APK (with RAR)
./gradlew :app:assembleFullRelease     # R8-optimised release (with RAR)
./gradlew :app:assembleLibreRelease    # F-Droid variant (100% FLOSS)
./gradlew :app:bundleLibreRelease     # libre AAB for store upload
./gradlew :app:assembleFullRelease -PabiSplit=true  # three single-ABI APKs
./gradlew :app:assembleFullRelease -Planguages=zh   # Chinese translations + default English
```

NFS is enabled by default. Use `-PwithNfs=false` to omit it. For local testing,
use the debug APK. Release APKs are unsigned by default without `keystore.properties`.

Run `tools/test-all.sh` for all module tests and the app’s full-release suite.
Logs are in `build/test-logs/`.

[Build options, signing and releases](docs/engineering/build-and-release.md) · [Modules](docs/engineering/architecture.md#modules) · [Adding a source](docs/engineering/architecture.md#adding-a-new-source)

---

## License

Twig is **GPL-3.0-only** — see [LICENSE](LICENSE).

That is inherited rather than chosen: the Termux terminal emulator and the
Jellyfin FFmpeg decoder are both GPLv3, and linking them makes the application
GPLv3.

- [LICENSE-EXCEPTIONS.md](LICENSE-EXCEPTIONS.md) — additional permission for
  linking with the UnRAR-licensed `junrar`, the notice that license requires, LGPL
  relinking, and the trademark reservation
- [THIRD_PARTY.md](THIRD_PARTY.md) — every third-party component, its version and
  its license

**Trademarks.** The "Twig" name and the application icon are not covered by the
GPL grant. Fork and modify the code freely; please rename and re-icon anything
you redistribute, so users are not misled about where it came from.

**RAR notice.** As required by the UnRAR license: the RAR-handling code in this
program may not be used to develop a RAR (WinRAR) compatible archiver. Twig only
extracts RAR archives; it does not implement RAR compression.

---

## Contributing

For bug reports and feature requests, use the [issue template](.github/ISSUE_TEMPLATE/).
Keep separate requests in separate issues, and close your issue after verifying that a released fix resolves it.

Code contributions are welcome. Please read [CLA.md](CLA.md) first — it is short, it
does not take your copyright, and it explains why the project needs the right to
relicense its own code.

To sign, add one line to your pull request description:

```
I have read the CLA (CLA.md) and I agree to its terms.
```

Shared working rules and the task index are in [AGENTS.md](AGENTS.md). Current
implementation references live in [docs/engineering/](docs/engineering/), and bugs
that were expensive to find are documented one file per area under
[docs/lessons/](docs/lessons/). Read the matching file before
changing subsystems like the terminal, thumbnails or the TS demuxer.

---

## Support

If you would like to support Twig further, you can buy me a coffee—or a few more AI tokens ☕. Thank you for helping me keep developing and maintaining Twig.

Cryptocurrency donations are welcome at the addresses below:

| Network | Currency | Address |
|---|---|---|
| Dogecoin mainnet | DOGE | `DKuB8U1mCgxepHPRDasC79bWJjEbT4GsxG` |
| Bitcoin mainnet — Native SegWit (P2WPKH) | BTC | `bc1qepsfhwedg0e204j4m942j76dpe6j3u4mkwlu4w` |
| Solana mainnet | SOL, USDC, USDT | `4K74BKZZ9hmxZ1ezdA2XYLdjEkabXdkBJfpCR7UHFAJP` |
| EVM-compatible networks | ETH, USDC, USDT, DOGE | `0x23Ccd95046dda8eE07a485e3A6449cbc42ee8De5` |

Supported EVM networks: Ethereum, Base, Arbitrum and BNB Chain.
