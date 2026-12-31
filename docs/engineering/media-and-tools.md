# Viewers, thumbnails, Git and terminal integration

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Viewers and playback

Viewers: `TextViewerActivity` / `HexViewerActivity` / `ImageViewerActivity` /
`MediaPlayerActivity` (ExoPlayer + ffmpeg software audio decoding).

Android property files such as `build.prop` open in the built-in text viewer
with configuration syntax highlighting and can be edited when writable.
The default text route also recognizes formats such as vCard (`.vcf`), iCalendar
(`.ics`), subtitle files and configuration lists (`.list`). Known text filenames
such as `README`, `Dockerfile` and `.editorconfig` skip extensionless content
sniffing. Saved default apps take precedence.

Vertical PDF drags slide the floating toolbar out of view when reading forward
and bring it back when scrolling up. Tapping the page toggles the toolbar. The
page strip keeps its viewport size throughout the gesture.

For incoming PDF attachments, the viewer retains a seekable descriptor across
password prompts and gives each renderer a duplicate. Pipes are copied once to
an unlinked temporary file. Closing the viewer releases any pending descriptor.

On Android 15 and later, the built-in PDF viewer requests text and highlight
annotations from the platform renderer for page previews, zoom tiles and
content-width detection. Annotation coverage depends on the platform renderer.
Older Android versions use the legacy page render API.
On all supported versions, PdfBox-Android reads annotation dictionaries from the
existing seekable descriptor on the PDF worker. Android Canvas draws square,
circle, line and arrow, polygon, polyline, ink, squiggly and underline annotations
from their geometry and style properties. Custom appearance streams and line
captions are outside this overlay. The original PDF is read-only and the
platform-rendered page stays visible if the overlay fails. Twig excludes
PDFBox's bundled assets.

The PDF toolbar shows a comment button when the current page has comments.
The button lists them. A small bubble marks graphical annotations with attached
comments and keeps a fixed screen size during zoom. Tapping a bubble, a text
mark, or a note opens its thread. Replies follow the PDF's reply
references and rich-text strings fall back to plain text. Comment hit testing
shares the page transform used by the annotation overlay.

EPUB opens in a read-only WebView. A per-book ZIP read batch serves manifest
resources on a random HTTPS origin with network, script, file and content access
disabled. Metadata documents are limited to 2 MiB each and chapter resources to
16 MiB each. HTML chapters use a device-width viewport with 3% side margins,
wrapping text and proportional image scaling. Images use their intrinsic width
instead of stretching to percentage widths. Images and common image wrappers
do not float, so captions can wrap below wide illustrations. Images keep inline
em heights. Use overflow-wrap: break-word so long strings can wrap without
reducing the intrinsic minimum width of short table labels to one character. Wide tables scroll horizontally within the page.
Preformatted blocks preserve line breaks and scroll horizontally as a unit.
For listings split into sibling divs, external stylesheets supply monospace
classes to identify groups of lines with a shared horizontal scrollbar.
The toolbar follows the OPF spine and lists EPUB 3 navigation links
or EPUB 2 NCX entries, falling back to spine filenames. Vertical drags slide the toolbar.
A fresh upward swipe at the bottom opens the next chapter, and a downward swipe
at the top opens the previous chapter at its beginning. Pinching changes WebView text
zoom (50–300%) and reflows the chapter around the approximate reading position.
Chapter index, text zoom and vertical scroll offset are saved by source and path. DRM and fixed-layout pagination are
outside this viewer.

HTML opens in the built-in preview by default. WebView streams the full document
directly from its filesystem backend. With automatic encoding, Twig samples up to
8 KiB from that same stream. The pencil prepares the source view on demand,
including decoding, highlighting and checking whether the file is writable. It
opens the editor when editing is available and the read-only source otherwise.
The editor lays out bounded windows of large sources. Relative resources continue
to resolve from the document directory. HTML previews have separate JavaScript and external
resource toggles, both off by default. Choices stay on this device and are keyed
to the source and path for local, SAF and registered connection documents. Other
virtual sources keep their choices for the current viewer session. WebView enables
DOM storage with JavaScript and keeps site data per isolated origin so the same
document can recover its data across opens. Scripted previews serve only scripts,
stylesheets and images from the canonical directory tree of a directly accessible
local file. Other backends support inline scripts. Content Security Policy limits
resource loading to those uses and blocks filesystem reads through `fetch()` or
XMLHttpRequest. Blob reads allow page exports. The external resource toggle
permits HTTP(S) scripts, stylesheets and images. Markdown retains a session-only
load action. Scripted pages use the same Twig file picker as Websites. Generated blob and data downloads up to 8 MiB
use the shared Save as flow and Twig directory picker. HTTP(S) downloads use
the Website transfer flow after external resource consent, without bookmark credentials
or WebView cookies.

Markdown preview displays soft line breaks as spaces by default, including within
list items. The preview menu can preserve them as visible breaks across Markdown files.
Explicit Markdown line breaks always render as breaks.
Markdown preview renders common inline and block HTML tags with a limited set
of formatting, link and image attributes. Markdown and HTML images are capped
at the available content width and keep their aspect ratio when scaled down.
Markdown tables size columns by their content, with each cell capped at the
available viewport width after padding. After page load and when the viewport
width changes, Twig tries narrower text columns and keeps widths that preserve
the initial row heights. A layout budget bounds the measurements. Wide tables
scroll horizontally. Images are capped at 240 CSS pixels or the available
viewport width after padding, whichever is smaller. The Markdown content
security policy authorizes only Twig's table layout script.
Fenced code blocks scroll as a whole. Each line aligns to
its reading edge across the full content width. The first strong character in
the block determines which edge is visible on open, defaulting to the left.

Images opened from the Index tree page through the displayed images in that directory;
both ordinary and indexed search results page through their result images, including
different directories. The pane retains the exact row keys and owner heading for viewer
return, keeping navigation in that occurrence even when the same file also exists in
the live tree. Search return scrolls within its original result branch; closing that
search never redirects viewer return to a real directory.
Foreground index reauthorization marks the pane as restoring until its rows return;
viewer scroll requests are applied after that reload begins and remain pending through
its intermediate lists, locating the last viewed image rather than the parent heading.
Scoped index searches survive their owner rows being temporarily hidden during this
reauthorization; only the final list prunes searches whose owners really disappeared.
Missing results never fall back to revealing the real source path. Indexed usage maps
also remain in map mode after viewing an image.

Videos opened with the built-in player from pane index search or instant index
search show the player and loading indicator immediately. The player resolves
the current source and reads the live directory entry in the background before
looking up resume progress. The player shares its background loading and failure
handling with Continue Watching. Other index entries show a cancellable loading
dialog before dispatch, including while detecting an unknown type or reading a
playlist. Both search surfaces resolve live entries through the same source check.

External and embedded text subtitles share an SDR text overlay above the video
surface. For HDR decoder input, the overlay caps the largest sRGB channel at 128
out of 255, scaling bright text colors proportionally. HEVC falls back to the
base-layer SPS when the container omits the transfer function. The cap applies
only to text and leaves the stored color intact. SDR video and bitmap subtitles
use their original colors. The display compositor controls physical luminance.
The text overlay keeps an 8 dp minimum gap above the viewport bottom or visible controls.
In best-fit mode its bottom edge can extend at most 1.2 subtitle line heights
below the picture. This follows the current font size and scale.

Image info offers Remove EXIF for writable local JPEGs with an EXIF APP1 segment.
After confirmation, replace the original via a sibling temporary file without
recompressing pixels. Keep only non-default EXIF orientation to preserve rotation and mirroring. XMP and
other non-EXIF metadata remain.

When paging or playing a slideshow, the image viewer reapplies the current double-tap
zoom mode (fit, fill, or actual size) to each image. The new image is centered and
its scale is calculated from its own dimensions, independent of the previous image's
pinch zoom and pan. A horizontal or vertical drag pans the current image as far
as its edge allows. A fling within a zoomed image continues panning with inertia
and stops at the image edge. An outward drag that starts within 12 dp of the image edge
moves the current and cached adjacent images together with a 12 dp gap. A short page drag
returns to the current image unless released with a fling in the same direction.
Manual swipes and previous/next buttons stop at the first and last images.
An outward drag moves the image slightly against resistance, then springs back
on release.
For an uncached adjacent image, a committed swipe keeps the current image visible
with a loading indicator, then slides in the new image when decoding finishes.
A reverse page swipe while the current image is still visible cancels the pending
manual turn and preserves the visible image's zoom and pan. The pending load
continues with the loading indicator visible and caches a successfully decoded
still image without changing the displayed page. Still-image prefetch and
foreground loading share an in-flight decode for the same path.
If loading fails during manual browsing, the viewer stays on that page and shows
a dark gray square fitted to the viewport. The square supports the same zoom, pan,
and swipe transitions as other images. Once prefetch or foreground decoding
identifies an unreadable image, its placeholder follows the next page drag.
Slideshows skip unreadable images without a message and stop if they exhaust
the available images.

The image viewer plays GIF and animated WebP on Android 9+ using the platform decoder;
Android 7/8 and image comparison retain static frames. Animation decoders stay
outside the bitmap cache. Neighbor prefetch caches a static first frame for
animated formats so the incoming page follows the drag. Twig opens the animation
decoder when the page is selected. During manual browsing, a displayed first
frame can be paged away from while the decoder initializes. If the animation
starts, it keeps the first frame's viewport. If initialization fails, keep the
cached first frame when available. Pause playback when leaving the foreground
or switching images; never overlay static hi-res regions on live frames.
Rotation wraps the live drawable and forwards invalidations. Detach the previous
drawable before wrapping it, so ImageView does not clear the new callback chain.

**Which extensions count as an image is version-aware** (`OpenFiles`): HEIF
(`.heic`, `.heif`) counts from Android 9 and AVIF (`.avif`) from Android 12, because
that is when the platform decoder learned the format. Below that version the file
stays outside the image type table — the built-in viewer could only report a load
failure, while the system resolver can still hand it to an app that understands it.
An AVIF sequence plays as an animation from Android 12; a still AVIF simply comes
back as a non-animated drawable and takes the static decode path. The content
sniffer recognizes the AVIF and HEIC brands (`FileSniff`) so extensionless files
land in the same table.
An extensionless file recognized as audio opens in the music player with its
original name. Opening an audio file queues music from the same folder by default.
With “Autoplay music in the same folder” off, only the opened track enters the queue.
Music inside mounted restic repositories and archives uses an in-memory queue
(`Playlist.TEMP`), with same-directory siblings and ordinary playback controls.
These tracks cannot be favorited, saved into playlists or exported; player exit
clears the queue. Resolve them through the live filesystem, without reopening a
repository or archive from a persisted descriptor.
Manual Next and Previous wrap at the ends of the current playback order, including
shuffle, in any repeat mode. After more than three seconds into a track, Previous
first returns to the start of that track.
With repeat off, reaching the end of the music queue pauses playback and keeps the
foreground service, notification and media session available. Play from the end starts
at the first track in the current playback order. Previous from the ended position
selects the preceding track, or restarts a single track. Skipping or seeking from the
end leaves playback paused until Play.
PlaylistStore reuses one parsed snapshot while the serialized preference matches.
Keep favorite checks read-only and defer hidden drawer updates until opening.

Loading a music queue starts an ongoing media notification even when restored paused.
Quit lists music only during playback and closes the player even when paused.

Network music uses `AudioCache` to share disk blocks between playback, waveform
reads and prefetch. Entry locks protect state only: remote open/close runs outside
those locks. Eviction, retention changes and cache clearing invalidate entries and
clean up local files immediately, with remote reader closure on a single background
worker so a slow backend cannot block the UI. Late opens cannot revive disposed entries.
The video player has a session-only loop toggle floating below the toolbar at the
right, sharing control visibility and the music player's repeat icons.
`Prefs.autoLoopVideoSeconds` defaults off and is included in `twig_prefs` backups.
The available thresholds are 30 seconds, 60 seconds, 2 minutes, 5 minutes, and 10 minutes.
Videos with a known positive duration at or below the selected threshold loop automatically.
The player evaluates the full duration as its timeline becomes available for each video.
Tapping Loop reverses the effective state and overrides the preference for the rest of
the player session, including episode changes and activity recreation.
Looping repeats the current video before auto-next;
opening/ending skip marks apply on every pass. With looping off, auto-next follows its
setting; otherwise playback stays open with controls visible, and Play restarts from zero.
Without skip marks, single-video looping uses Media3 repeat-one to let the player buffer
the next pass on the same playback pipeline. With skip marks, each loop seeks directly
to the opening boundary.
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

In the pane tree, commits, status groups and their individual changed files show
added and removed text lines in the row metadata. Commit totals compare against the first parent or the
empty tree for a root commit. Changes sums the staged, unstaged and untracked
totals. Folded untracked directories include their non-ignored files. Visible rows
request totals on a background worker, independent of the folder-count setting.
Binary files contribute no lines. The embedded reader omits the summary when a
required file exceeds its 4 MiB read limit or its content is unavailable.

## Terminal to pane navigation

Tap a visible HTTP or HTTPS URL in local or SSH output to open it through Android.
Tap OSC 8 titles in SSH and Shizuku output to open their HTTP or HTTPS targets directly.
Soft wraps and scrollback are supported. Other taps retain keyboard handling, and
applications using mouse tracking keep their input.

Swipe the two-row quick bar horizontally for symbols. The first page keeps slash,
pipe and hyphen. The symbol page uses backtick, dollar and tilde in those positions.
Hold a key for its corner symbol. Shift swaps the two actions and stays active across inputs and pages until tapped again.
Tap a bracket pair to place the cursor inside it or hold for the opening bracket. The floating chevron toggles both pages together.


While the terminal has focus, hold Volume Up and type 1–9 or 0 to send F1–F9 or F10.
A standalone Volume Up tap raises the volume on release.

The terminal's extra-key rows keep their left-to-right key order in every locale.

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
100 MB disk LRU under `cacheDir/thumbs`. Most file thumbnails use the path-independent
key md5(name:size:mtime), so moving or remounting can reuse them.
Network images use the disk cache even when the decoded bitmap already fits the
thumbnail size limit. Only file and SAF images skip the disk write in that case.
EPUB thumbnails read only the container, package and declared cover image (up to
8 MiB). EPUB 3 cover-image takes precedence over EPUB 2 cover metadata. Network
books follow the network thumbnail preference. Missing or unreadable covers
leave the file icon in place.
HTML thumbnails come from the WebView favicon callback when the user opens the
page. WebView handles inline image URLs directly. The cache key includes source,
path, size and modification time because relative icons can differ across directories. Rows read this cache without opening
the HTML or fetching a favicon. A favicon replaces the ordinary file icon at the
same size and keeps the file out of the thumbnail-only grid. The preview's
permission controls remote icon loads.
There used to be an optional "share a `.thumbnails` folder next to the file" layer;
it was removed entirely on 2026-08-06. Network images are gated by a preference —
when off, only the embedded EXIF thumbnail in the JPEG header is read; PDFs need a
seekable real file so they are generated for local files only. Files inside archives
count as "network" (the host may live on SMB). Failures get a 60 s cooldown (not a
permanent blocklist); the generation queue is FIFO with 2 threads; collapsing a
directory calls `cancelPending` to drop its queued work.

The music player can show an audio thumbnail from the file list while loading
full-size artwork. It also observes thumbnail completions for the current track.
If full-size extraction fails, the artwork loader can use the disk thumbnail.
Only successful full-size results enter the shared artwork cache.

**App icons do not go through thumbnails** (2026-08-06): icons for APK files and for
"Apps" tree entries (scheme `apps`) come straight from `FileIcons` asking the
PackageManager (keys `apk <path>` and `pkg:<package>`), asynchronously and with its own
cache, unaffected by the thumbnail preference. Routing them through the thumbnail
pipeline would only render the same image twice and burn a second copy of disk cache
and a queue slot.
Package directories in Android/data, Android/media, Android/obb and private app storage
use the same installed-app icon cache (`AppPackageFolders` identifies direct children,
including local aliases and external-storage SAF documents). Missing apps retain the folder icon.
When a pane file uses an icon, an available external opener selected in Twig replaces
its ordinary icon with the activity's icon. Changing or restoring the association
refreshes that extension in both panes. A successful thumbnail replaces the icon;
the application icon remains the placeholder while a thumbnail is pending or unavailable.
System opener and activity icon cache entries, including misses, expire after one
minute and reload when bound again.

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
