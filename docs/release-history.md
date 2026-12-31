# Twig release history

[README](../README.md) · [中文](release-history.zh-CN.md)

- **Phase 1** — `FileSystem`/`XFile` abstraction and `CopyEngine`; local
  filesystem; dual-pane UI; multi-select, copy, move, mkdir, rename, delete;
  R8 + resource shrinking + AAB splits.
- **Phase 1.5 / 1.6** — Text, hex and image viewers through `FsRegistry`; opening
  files in other apps; copy progress and cancellation; SAF fallback.
- **Phase 2 / 2.5** — Archive mounting: ZIP read then read/write with GBK
  detection; 7z and RAR read-only; extraction reuses `CopyEngine`.
- **Phase 3 / 3.5 / 3.6** — FTP, then SMB via libsmb2, then SFTP via SSHJ and
  hand-written WebDAV; persistent multi-server connections.
- **Phase 3.7** — restic repositories, read-only and decrypted, formats v1 and v2.
- **0.8 / 0.9** — The tree model settled: in-place expansion, expand-to-connect,
  single pane in portrait and dual pane in landscape, dark theme.
- **0.12** — Favourites across all sources, connecting on demand.
- **0.45** — Grid view decoupled from the thumbnail toggle (orthogonal switches).
- **0.62** — Slideshow: play while still scanning, true index under shuffle,
  auto-hiding controls.
- **0.65** — Position restore fixes and recent-locations history; "jump to
  containing folder" scrolls to the exact row.
- **0.70** — **Compression**: pack to the opposite pane, zip or 7z, optional
  move mode, cross-source by construction.
- **0.73** — Landscape layout rework: toolbar hidden, action column doubled up,
  path bar shows `type:/server/path`.
- **0.74** — Group sorting extended to the tree list; fixes for a remembered
  expansion state and a full-list flicker on selection.
- **0.77** — Terminal appearance: font import (the criterion is a 0.5em advance),
  colour schemes, and a pinch-zoom fix. Twig became usable as a file picker.
- **0.78** — SFTP command shortcuts, runnable in a terminal or silently, pinnable
  to the home screen.
- **0.79** — **Local shell terminal** on Termux's native PTY — no bridge threads,
  no reconnect logic, no resize probing needed.
- **0.80** — Made the local shell usable: `CmdShims` works around PATH
  directories being unreadable to the app uid, `SshHome` gives OpenSSH a config
  with absolute paths, and `.mkshrc` binds prefix history search to the arrow keys.
- **0.96** — **Wi-Fi sharing**: a hand-written HTTP/1.1 server that also speaks
  WebDAV, exposing the whole `FsRegistry` — a browser can download a file that
  lives on SMB or inside an archive.
- **0.97 / 0.98 / 0.99** — Sharing rework: "all sources" mode filtered by whether
  a root is actually browsable, name-based path resolution, correct link encoding
  for non-ASCII paths; a rebuilt web UI with inline preview, sorting and batch
  operations; entry point moved to the action column.
- **1.00** — **Archive passwords**: read encrypted zip, 7z and rar, and create
  AES-256 archives. The zip side is hand-written, because neither
  commons-compress nor `java.util.zip` can even read encrypted zips.
- **1.01+** — Appending to an existing zip became a true append (1875 ms → 1 ms on
  a 100 MB archive); expanding an archive now selects its root as the paste
  target; **S3-compatible object storage** with hand-written SigV4; privileged
  access via root and Shizuku, including a privileged terminal built on
  `bindUserService` with a PTY allocated on the privileged side.

- **1.1** — **Jellyfin and Emby** as a first-class source: the tree mirrors the
  server's own libraries, playback position syncs back, posters/tags/lyrics/
  subtitles come from the API instead of from the media file, search uses the
  server's index, and episodes auto-play. No new dependencies. Episode auto-play
  also works on ordinary sources by reading the numbering out of filenames, and
  write actions now disappear on read-only sources instead of failing when tapped.
- **1.2** — **Directory-compare sync**: incremental or mirror, with the direction pinned
  to "left" and "right" rather than the active side, and files that are newer on the
  target confirmed separately. **RAR5** support (junrar 8.1.0 — which also fixed a wrong
  password being reported as correct), and the `libre` / `full` flavour split that moves
  junrar into its own module so the F-Droid build is 100% FLOSS. The navigation bar now
  takes the colour of whatever page sits above it, instead of being a black strip.
- **1.3** — **Security**: saved credentials encrypted behind a two-layer Keystore key,
  the master password promoted to an app-wide lock guarding all six entry points,
  fingerprint unlock, and `.twigbak` config backup written through Twig's own picker
  (so it can land on SMB or WebDAV). **SD cards and USB drives** as root entries. Row
  height and text size split into independent preferences and the one-off settings pulled
  out of the menu into the settings page; adaptive and themed launcher icon; a Terminal
  entry on the app icon's long-press menu.
- **1.4** — A document tree granted by another app is named after that app and wears its
  icon instead of showing a raw document id, and a grant can be handed back from the
  sidebar.
- **1.5** — **Go to path** from any root row; favourites and saved comparisons can point
  inside a document tree; terminal accessory bar polish (hold an arrow to repeat, one
  shared text size) and the emulator size surviving a screen off/on cycle.
- **1.6** — **tar, and gz/xz/bz2/zst as single-file compression.** Entries in a tar are read
  in place by slicing, so an archive nested inside one opens without being unpacked first and
  video inside it can seek; the single-stream formats mount as a one-entry archive, so
  `foo.tar.gz` opens to `foo.tar` and expands again — `.tgz`/`.txz`/`.tbz2`/`.tzst` included.
  Where a container does not record the original size, the size is left blank rather than
  reading `0 B`.
- **1.7** — A built-in **PDF reader**: continuous or single-page scrolling, double-tap to
  crop the page margins away, text selection, and full-text search where the system provides
  it (Android 15+). **Hex comparison** for pairs that turn out to be binary or too large for
  the text view. **Split-APK bundles** (`.xapk`, `.apks`, `.apkm`) install through
  `PackageInstaller`. SMB lists every share when the share name is left blank, and FTP, SFTP
  and S3 connections can open at a start path. GB18030 replaces GBK in the encoding
  candidates. Fixes worth naming: AVI audio reframing and B-frame order, 4K network playback
  exhausting the heap, and git worktrees over SSH.
- **1.8** — Files can pin their own **home-screen shortcut**, not just directories: pick how
  it opens — automatic dispatch, as text, as hex, or with one specific app chosen at pin time,
  since a shortcut can't re-show a resolver on every tap — and the icon reuses an
  already-cached thumbnail when one exists. The master-password gate only fires when the
  target actually needs a decrypted secret (server files reconnect through the saved,
  encrypted credentials; local and SAF files never do). Shortcuts run in their own task, so
  opening one no longer routes through — or back-navigates into — the main screen.
- **1.14** — **Website bookmarks** with per-site display controls, scripts, styles,
  authentication, downloads, page tools and optional background sessions. Website tasks
  respect the app lock. **Android/data** access through system-supported SAF grants,
  readable system-directory entries, configurable launcher shortcuts, batch rename with
  replacement and numbering, multi-file sharing and selection properties. The path bar
  supports editing by long press or double tap; pane switching and fullscreen cutouts
  are improved.
- **1.15** — Local trash, expanded batch-rename operations and templates, and clearer
  read failures in file comparison. Shared website defaults, temporary web pages, file
  uploads and per-site screenshot settings. Continue Watching in History, saved progress
  in video thumbnails and a treemap zoom-reset button.
- **1.16** — Private space, per-pane root visibility, folder-specific sorting and views
  with optional inheritance, shared-text saving and a dual-pane destination picker.
  Background deletion, batch trash recovery, optional bottom toolbar and completion
  alerts. Series opening/ending skips, music volume swipes and notification exit/timer,
  per-site capture/location permissions, and idle terminal dimming.
- **1.16.1** — Transfer retries, resumable writes and skip-failed-item actions; remote
  sharing with background preparation and reusable files. Selection counts, folder
  icons and long-press actions for browsing, music and terminals. Fix image zoom
  opening menus, Back exit confirmation and thumbnail refresh.
- **1.17** — OLED theme and single/dual panes in either orientation; reorder roots,
  favorites, websites and actions. Choose copy/move/compression targets in the opposite
  pane, tune compression levels and 7z name encryption, or save beside sources. Unix
  properties, permission notation and link targets; M3U/folder playlist imports, static
  SVG and encrypted PDFs on Android 15+. Configurable Back behavior and subtitles,
  image selection sync and return positioning, numbered copies/quick renames, and
  terminal-only command shortcuts. Improve folder counts, trash, pickers, removable
  storage SAF access and localization; protect compression sources from temporary-output
  collisions.
- **1.18** — Pinned branches, ancestor path buttons and automatic tree indentation.
  In-tree SQLite browsing and queries, GIF and animated WebP playback on Android 9+,
  on-demand remote RAR reads and initial NFS support.
- **1.19** — File indexes for offline browsing, instant search and space analysis;
  SQLite row editing, configurable file actions and Unix metadata editing. Wi-Fi sharing
  gained folder uploads, and the libre RAR reader switched to unrar5j.
- **1.20** — Large-file text editing, Hex range edits and selective saves. Active shares became accessible through the Android file picker. Android 16 support, preview search and SFTP login improvements.
- **1.20.1** — EPUB reading, Wi-Fi share invitations by link or QR code, timestamp editing, hash copying and JPEG EXIF removal with orientation preserved. Improved PDF scrolling, playlists and transfer retries.
