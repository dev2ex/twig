# Viewers, thumbnails, Git and terminal integration

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Viewers and playback

Viewers: `TextViewerActivity` / `HexViewerActivity` / `ImageViewerActivity` /
`MediaPlayerActivity` (ExoPlayer + ffmpeg software audio decoding).
The image viewer plays GIF and animated WebP on Android 9+ using the platform decoder;
Android 7/8 and image comparison retain static frames. Only the displayed animation
owns a decoder, outside the bitmap cache and prefetch. Pause it when leaving the
foreground or switching images; never overlay static hi-res regions on live frames.
Rotation wraps the live drawable and forwards invalidations. Detach the previous
drawable before wrapping it, so ImageView does not clear the new callback chain.
Music inside mounted restic repositories and archives uses an in-memory queue
(`Playlist.TEMP`), with same-directory siblings and ordinary playback controls.
These tracks cannot be favorited, saved into playlists or exported; player exit
clears the queue. Resolve them through the live filesystem, without reopening a
repository or archive from a persisted descriptor.
Continue Watching (`PlaybackStore`) retains a `pendingNext` destination after confirmed
local/file-backend episode completion, including automatic ending skips. This is a zero-position
destination, never watched progress: quick exits, buffering and failures leave it intact;
qualified progress replaces it. Reuse the loaded episode queue, independently of auto-play,
and never create it for manual episode changes or server-owned playback. Existing next-episode
progress wins. Only durable local/saved-connection locations can become destinations.
`Prefs.startVideosWithoutAudio` defaults off and disables audio tracks before preparing each
newly opened video/episode. It is a player setting included in `twig_prefs` backups, independent
of remembered tracks. Startup policy never records a manual choice; existing audio controls can
enable sound for the current video. Disabled audio does not request audio focus; manually
enabling a track restores normal focus handling. Audio-only playback is unaffected.
**Playback choice memory** (`MediaPrefStore` + `TrackMatch`): the audio track, the subtitle
and the picture scaling a user picks by hand are applied again on the next episode and the
next time the file is opened (scaling rides along because it has the same scope — every
episode of a show shares an aspect ratio — and needs no matching, the mode is the record). Two rules
carry it: the record is the track's **identity** (language / label / codec), never its index —
episodes order their tracks differently, so an index is a wrong answer waiting to happen —
and a match below `TrackMatch.MIN_SCORE` selects **nothing**, because playing an episode in a
language nobody asked for is worse than one tap in the dialog. An external subtitle is stored
as the tail of its name relative to the video's stem (`.chs.srt`), the only part that is the
same for every episode. Scope is per file, falling back per series (`Episodes` prefix, or the
queue's first episode for a media server, whose names are titles); only deliberate choices are
written, never what the player auto-selected, or one wrong default would be frozen forever.
One switch covers all three (`Prefs.rememberMediaPrefs`) — they are one wish, not three.
Editor and Hex color schemes default to Follow app (Twig): Monokai in app dark mode
and GitHub Light in app light mode. Fixed schemes retain their saved indices;
`CodeColorTheme` resolves the shared preference and supplies the picker.
The hex table itself is `HexPane` (one RecyclerView + one `HexSource` + the row rendering),
shared by the viewer and `HexCompareActivity`; highlights come from a single `hits` hook, so
search hits and byte differences take the same rendering path.

## Git

Git: `GitActivity` (status/history), `DiffActivity` (two-column patience diff);
SFTP repositories run git remotely over exec via `SshGitData`.

## Terminal to pane navigation

**Terminal → pane** (`TerminalActivity.locateCurrentDir`): "Locate current directory" takes one of
two routes, and which one depends on whether the directory is in the pane's tree at all.
**In it** — a local path, or a remote one inside the subdirectory the SFTP connection mounts —
it is an ordinary `MainActivity.revealIntent`, so the user lands in the tree they know and the pane
keeps the result. **Outside it** there is no row to reveal, so `MainActivity.locateIntent` pins the
directory on top of the tree like an externally opened archive (`PaneViewModel.mountLocated`) and
the back key takes it down, restores what was there and returns to the session — which is why that
route does not finish the terminal. Reaching such a path needs a filesystem that can:
`Connections.sftpRootTwin` registers a second one for the same server rooted at `/`, kept for the
life of the process (a copy in flight resolves its filesystem by scheme on every file).
Where the directory itself comes from is its own problem, see
[docs/lessons/terminal-local.md](../lessons/terminal-local.md).

## Thumbnails and app icons

Thumbnails: `Thumbs` (the engine). Two cache layers: an in-memory LruCache and a
100 MB disk LRU under `cacheDir/thumbs`; the key is md5(name:size:mtime) and is
**path-independent** (moving a file or remounting still hits, changing it invalidates).
There used to be an optional "share a `.thumbnails` folder next to the file" layer;
it was removed entirely on 2026-08-06. Network images are gated by a preference —
when off, only the embedded EXIF thumbnail in the JPEG header is read; PDFs need a
seekable real file so they are generated for local files only. Files inside archives
count as "network" (the host may live on SMB). Failures get a 60 s cooldown (not a
permanent blocklist); the generation queue is FIFO with 2 threads; collapsing a
directory calls `cancelPending` to drop its queued work.
**App icons do not go through thumbnails** (2026-08-06): icons for APK files and for
"Apps" tree entries (scheme `apps`) come straight from `FileIcons` asking the
PackageManager (keys `apk <path>` and `pkg:<package>`), asynchronously and with its own
cache, unaffected by the thumbnail preference. Routing them through the thumbnail
pipeline would only render the same image twice and burn a second copy of disk cache
and a queue slot.
Package directories in Android/data, Android/media, Android/obb and private app storage
use the same installed-app icon cache (`AppPackageFolders` identifies direct children,
including local aliases and external-storage SAF documents). Missing apps retain the folder icon.

## Network video thumbnails

**Network video thumbnails** (★ see [docs/lessons/thumbnails.md](../lessons/thumbnails.md) for the full saga): instead of
downloading the whole file, Twig parses the container itself to locate the keyframe at
1/10 of the duration and downloads only ~2 MB. MP4 parses the moov sample tables
(`findKeyframeOffset`); MKV parses EBML (SeekHead → Cues → target Cluster).
All four network backends (SMB/WebDAV/SFTP/FTP) implement an efficient `openRandom`
(`FileSystem.randomAccessEfficient() == true`), which player seeking benefits from too.

## Syntax highlighting

`CodeHighlighter`: hand-written lexical highlighting, shared by TextViewer and the
two-column git `DiffActivity` — diff tokenizes each side's whole text once and then
slices per line with `subSequence` (only that way are multi-line comment/string states
correct). DiffActivity uses the user's chosen theme when its lightness does not clash
with the current system light/dark mode; when it does (e.g. Monokai while the system is
light) it temporarily substitutes the matching default (light → GitHub Light,
dark → Monokai) so the diff area does not collide with the toolbar/status bar, which
still follow the system. This affects only that display, `Prefs.codeTheme` is untouched.
`listLeft`/`listRight` backgrounds switch to `theme.bg` and the default row text color
to `theme.fg`; added/removed row backgrounds are translucent overlays, so they read as
reddish/greenish over any background and no per-theme palette is needed —
before 2026-07-28 there was a `diffTheme()` that **unconditionally** fell back to
GitHub Light based on background lightness, because the background was not following
the theme and dark themes were unreadable. The root cause was the background, not
whether the theme should be used.

## Unified text editing

`TextViewerActivity` is the stable entry to the shared
`LargeEditorActivity` / `LargeTextView` host. Sources up to 1 MiB use full Unicode documents;
larger files retain original encoded-byte windows. Both reuse persistent `ByteDocument`
snapshots and bounded layouts. Document positions can differ from original file offsets.
Selection spans windows; only Unicode-mode documents offer Select all. Encoding, saving,
limits and device checks are maintained in [the editor guide](../large-file-editor.md).
Unknown, unsupported large-file encodings and malformed input retain bounded read-only
recovery and strict UTF-8-copy conversion. Accepted edits and malformed original bytes
remain available through Save as.
GB boundary checkpoints
and finite-state block summaries follow immutable sources. A first ambiguous distant seek
may require prefix IO. Legacy literal matching uses decoded streaming KMP to exclude ASCII
trail-byte false matches; UTF literal matching stays on its existing byte path.
`BatchReplace` streams literal matching across pieces; regex uses
complete logical lines or an explicit range capped at 256 KiB. Android regex runs in the
non-exported `:large_regex` service process, with a killable matching deadline, never on the
UI/session thread. Replacement previews publish only against their captured document revision
and form one undo step. `TextSearch` reuses its scanner with early exit; previous literal search
reads backwards and regex search retains complete line context. Single replacement requires the
matched revision and publishes the edit together with the next hit in one window update.
The search panel owns single/all replacement and a checkable find-in-selection icon beside
the query. Checked uses the captured selection; unchecked searches the entire file. This
scope is shared by navigation, highlights and replacements; the toolbar has no separate batch dialog.
An adjacent Aa toggle controls case sensitivity for all three modes, defaults on and survives
rotation. Literal ignore-case uses streaming Unicode code-point KMP with original byte offsets;
it has no regex line/range cap. Regex ignore-case prepends Unicode-aware flags without adding
capture groups; explicit inline flags still apply. Back or the toolbar search action closes
the panel, which has no separate close button.
Opening search with selected text captures that range, which survives match navigation and
rotation. Edits adjust its byte bounds. Cross-line regex keeps the selected scope and is
disabled when its editing-document range exceeds 256 KiB. Smaller selections remain
available on large files. The mode menu shows the limit reason; toggling to an oversized
file range or executing after growth reports the limit inline without changing the mode.
Search retains the loaded window and scroll offsets for visible hits; offscreen hits scroll
only as far as needed to become visible. Search paints cached window-local amber backgrounds (stronger for the current
hit), without selecting text or showing handles. Matching runs off the UI thread with bounded
context; drawing visits visible hits, including independently retained rows. The editor overlays Hex View's `FastScrollBar` on the physical right, conflates
pending seeks and preserves an off-screen caret. Unloaded text uses byte proportions; a fully
loaded document uses its pixel scroll range. `LineIndex` counts LF/CRLF by immutable 64 KiB
source blocks and caches rope-subtree sums. Local files index in cooperative background turns;
remote files only observe downloaded pages unless a complete scan is explicitly confirmed.
Unknown line prefixes render `…`; wrapped/leading partial continuations do not repeat numbers.
Gutter-width growth preserves the visible anchor and exact EOF. Dense edits materialize their changed interval once, preserving outer
source ranges. Sealed batch spools close idle descriptors; reclaim files only after undo/redo,
saved and exported snapshots no longer reference them. See the
[batch replacement report](../benchmarks/large-editor-2026-11-12/phase-4.md).
