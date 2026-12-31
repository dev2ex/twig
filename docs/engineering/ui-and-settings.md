# Themes, settings and action panels

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Private space and root configuration

Private space: `PrivateSpace` uses `applicationInfo.dataDir/private_space` through
the ordinary local filesystem. The main menu's root-item visibility choices are
stored per pane in one dialog with left/right columns. Dragging its handles saves a
shared order for configurable roots, including internal storage and one removable-storage
slot. The latter renders mounted SD/USB volumes directly, without an extra group row;
its per-pane visibility also applies to newly attached volumes. Fixed entries retain their slots. Private space defaults
visible; an explicit hidden choice is retained. Root-item and action-panel dialogs
offer Reset for their draft order and visibility; only OK persists it, and Cancel
retains the saved configuration. Its files are excluded from all
system backup/transfer channels, and
configuration-only `.twigbak` never includes them. Known ancestors of Twig's data
directory get UI-only navigation hints when Android denies enumeration;
filesystem copy/compare listings must still fail.

## Security

Security: `secure/Secrets` (two-layer Keystore/master-password encryption of sensitive
fields) + `secure/Backup` (`.twigbak` config backup) + `ui/SecurityUi` (dialogs).
See [docs/lessons/security.md](../lessons/security.md).

## Themes

Themes: AppCompat screens and transparent relays inherit `TwigActivity`, which selects
the complete theme before `super.onCreate`. `AppTheme` lifecycle callbacks only track
screens for theme changes; do not apply palettes or patch window colors there.
OLED has separate opaque and translucent styles. Keep its window background as a
resource reference: older `PhoneWindow` versions cannot use an inline color there.

The Theme dialog shows palette swatches below the mode choices. Each swatch uses
the current mode’s primary icon color and the selected one has a check mark.
The final multicolor swatch shows a die until selected. Opening a fresh main screen or
relaunching it from the launcher draws a palette independently, so repeats are possible.
Only the random choice is saved. Recreation and ordinary resume keep the current draw.
Palette and mode are independent. Green
preserves the original colors. In light mode, each palette uses its brand color
for the toolbar and both path bars. Dark mode keeps the same gray
toolbar and path bars across palettes. Blue and Purple match Green's icon saturation.
Yellow icons match folders at night. In light mode, icons use a deeper yellow
and text uses dark gold. Monochrome uses charcoal icons by day and light gray at night. OLED uses
the same foreground and selection colors with black bars. In all display modes,
Apps uses the same tint as other source icons. Compare keeps its original color
in Green and follows the source icon tint in other palettes. Favorites keeps its gold star. The palette lives in
`twig_prefs` and is included in configuration backups. Twig applies it before activity
creation and recreates open screens when it changes.

Input underlines use the same thin drawable in every state. Focus changes the
underline tint while keeping its thickness and insets. The Hex and text editor
search groups use the same underline beneath the query, count and search options.
Native text fields using the shared input style opt out of Android autofill by
default.

## Dialog close button

For an `AlertDialog` with a dedicated Close action, pass `ui/ClosableDialogTitle`
to `AlertDialog.Builder.setCustomTitle` to put the close icon at the end of the title bar.
After creating the dialog, call `title.closeDialogOnClick(dialog)` so the icon
calls `dialog.cancel()`, like pressing Back.

## Action panel

Action panel: `StripItems` defines stable action identities. The main menu's
`StripItemsDialog` uses drag handles, a visibility column and a title-bar column.
Menu always stays visible. Terminal, Music, Panes and Menu start in the title bar.
The title bar also has a fixed parent-directory arrow before the app title.
The Menu visibility and parent-directory title-bar checkboxes are disabled and dimmed.
A visible action assigned to the title bar moves out of the side strip while the
title bar is shown. MainActivity's title-bar buttons delegate clicks and long presses
to the existing strip actions and mirror their enabled state. The title bar scrolls
horizontally if the buttons exceed its width. With the title bar hidden, all visible
actions share one scrolling strip in the configured order. By default, the four
title-bar actions come first. Clearing the title-bar choice puts any shortcut into
that strip.
The shared order, visibility and title-bar choices live in `twig_prefs` and are
included in configuration backups. Pickers use the shared order and visibility and
filter to their supported actions. `StripGrid` resets GridLayout specs when moving
existing views and assigns cells from visible order during measurement, since
automatic placement counts GONE children.
Show hidden files defaults to hidden. The open eye indicates that dotfiles are visible.
Toggling updates the global preference and rebuilds both trees from cached listings.
Share defaults to hidden. It uses the active pane's checked entries or current
entry and is enabled only when the targets are all readable files. It opens the
Android share sheet.
New text file defaults to hidden. Tapping creates and opens a text file in the active
pane’s current directory, and holding creates a folder. Both gestures use the same
creation flows as New, with the tap and long-press actions reversed.
Duplicate defaults to hidden; tapping confirms editable copy names, while holding
copies selected entries immediately into their own parents with `_1`, `_2`, … suffixes.
Holding Rename applies the same numbering as an immediate rename of the originals.
Existing numeric suffixes advance instead of stacking (file_1.txt → file_2.txt). File
extensions are retained; dotted directory names stay whole. Duplicate copies use ordinary
background transfers and retain their generated names across retries.
Properties defaults to hidden and toggles the current/checked items; long-press
requests the second page after metadata finishes loading, falling back to Basic
for one-page cards. Quit is appended to the default action order and hidden by
default; tapping uses the menu confirmation policy, while holding quits immediately.

## File and folder menus

The main menu and Settings open the same File and Folder dialog for
long-press menu settings. Dragging a handle changes the order shared by both columns.
Shared actions have independent visibility checkboxes. Actions that apply to just
one entry type leave the other column blank. Both panes and regular treemap tiles
use these choices. Favorite folder and saved service menus use the Folder column
for directory actions. Management actions such as Rename favorite and Edit
service keep their built-in positions. Availability depends on the entry and
source capabilities.
Specialized actions such as SQL queries, index import, package management and storage grants
keep their original slots when configurable actions move. Visibility is applied
after ordering, so hidden items leave no gaps. Shared actions in Trash and index
browser menus follow the File or Folder column for the entry. For multi-selection,
the long-pressed item determines which column applies, and the menu title shows
the selected count. Restore, permanent deletion, index removal and batch rename
keep their built-in positions.
Menus start in their built-in order, with Select all / none, Select and the
selected-items review hidden by default. Reset restores the draft defaults,
and OK saves the order and both columns to `twig_prefs` for configuration backups.

## Settings and recreation

Settings: `SettingsActivity` (a hand-written standalone settings page: display / grid
view / thumbnails, no preference library). Date displays use the configured format through
`Format`. The default follows the system region independently of the app language.
Search date filters use the system region for editable dates and their labels.
File sizes and row counts use digits 0–9. Arabic date displays and search date
fields use 0–9 while retaining the system region's date order. The in-app Arabic
language option requests Latin digits for numbers formatted by Android resources.
`Prefs.toolbarAtBottom` defaults off;
`ToolbarPlacement` moves the existing browser toolbar below content and matches
navigation-bar tint to its background. Main and share-picker screens follow it;
the main landscape layout keeps the toolbar hidden and the strip centered.
The preference is included in `uiSignature` so returning from settings recreates
the main layout while retaining pane ViewModels.
`Prefs.backAction` applies only to the main screen after pane-local Back handling:
close the screen (default), exit via `confirmExit`, or use the pane's Up action
until the tree top, then close the screen or confirm exit (two separate choices).
Legacy `exit_on_back=true` maps to Exit;
false/absent maps to Close until an explicit choice is saved. Back-triggered exits
always require confirmation; explicit exit shortcuts ask only with active tasks.
Both paths request removal of the current task from Android Recents when exiting.
Music keeps its long-press Shuffle exit shortcut.
Layout-affecting preferences (row height,
grid, thumbnails) go through `Prefs.uiSignature` — `MainActivity.onResume` compares the
signature and calls `recreate()` on change; in `PaneFragment.onViewCreated`, **when the
VM already has rows, only call `resortAll()` and do not bootstrap again** (after
recreate the VM survives, and a second bootstrap is either skipped by an internal guard
or breaks position restoration).

## Index generation and read preferences

Source/directory menus expose Generate index, with progress, cancellation and a link to
the directory rule editor. Generation always scans fresh and has no child-reuse option.
Settings exposes independent Use index toggles for properties and storage usage, both on
by default. Open property cards/usage views refresh when these preferences change. Search
instead offers a checked Use index checkbox when complete coverage exists at/below its scope.
Consumers have no index-rebuild action, and incomplete indexes are never reused.

Settings exposes Global rules and optional `.gitignore` recognition (default off).
Edit the local system root's initial rules in its directory editor. Directory editors show
inherited text read-only, edit the current source/path layer and expose configured descendants. A directory picker
adds escaped anchored patterns within the selected scope; no filesystem files are written.
`.twigignore` is recognized when encountered, replacing `twig-excludes`. All settings live
in `twig_prefs` and participate in configuration backups. They do not change layout or
`uiSignature`. See the [local index reference](local-file-index-design.md#generation-and-directory-exclusion-configuration)
for precedence, snapshot boundaries and traversal behavior.

## System bars and Back

Twig targets API 36. On API 35+ `TwigActivity` paints the visible status bar
with the themed toolbar color and derives icon contrast from that same color.
`NavBarTint` updates the navigation strip even after a theme or layout change.
Older Android versions use window colors. Transparent relays skip both strips.

Ordinary screens reserve system bars, display cutouts and the IME once on the
content frame. Screens with independent fullscreen controls receive the original
insets and apply their own padding. Immersive viewers and cover-art screens
manage the entire window themselves. Use the AndroidX Back dispatcher for
screen-specific actions so system gestures reach the same logic as buttons.

- **Take the actual background of the bottom-most layer, not `@color/bg`**: the file
  pane (`fragment_pane`) and both sides of directory compare use `@color/surface`,
  image compare is pure black, and the terminal uses the accessory key bar's
  `TermColors.keyBarBg()` (terminal colors are their own scheme, unrelated to the app
  theme, so its tinting lives in `applyColors()` and follows the scheme). One shade off
  and you can see the seam.
- **★ A light tint is not allowed below API 26**: `SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR`,
  which darkens the navigation icons, only exists from API 26. On older systems the
  icons are always white — a light tint means white icons on a white background, so
  home/back are still there but invisible. In that case keep the system default (black).

## Independent row height and text size

**Row height and text size are two independent preferences** (split 2026-08-26,
`Prefs.density` / `Prefs.textSize`): previously one setting drove row height, icon size
and font size together, so "shorter rows but readable text" was impossible.
★ `textSize` **returns `density(ctx)` when it has never been set** — so the appearance
is pixel-identical before and after the split and upgrading users see no jump.
★★ But "fall back to the default" must be cut off **the moment the user changes row
height**: `setDensity` first writes the current text size out explicitly (using the
density level from *before* the change, so the user sees nothing change), otherwise
someone who never touched text size still gets their font size dragged along by row
height and **the split accomplishes nothing**. The assertion is in `RowSizeSplitTest`,
which measures the bound row height in px and font size in px, not "what the preference
reads back as" — the latter is green even on the version where the adapter still derives
the font size from density.
