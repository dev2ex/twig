package com.twig.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.twig.fs.archive.ArchiveWriter
import org.json.JSONArray

/** Lightweight preferences (SharedPreferences). */
object Prefs {
    private const val FILE = "twig_prefs"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_DENSITY = "row_density"
    private const val KEY_TEXT_SIZE = "row_text_size"
    private const val KEY_SELECTION_PATTERNS = "selection_patterns"
    private const val MAX_SELECTION_PATTERNS = 20

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    internal const val DEFAULT_APP_PREFIX = "default_app."

    internal fun defaultAppPreferences(ctx: Context) = sp(ctx)

    fun compressFormat(ctx: Context): ArchiveWriter.Format {
        val saved = sp(ctx).getString("compress_format", null)
        return ArchiveWriter.Format.entries.firstOrNull { it.name == saved } ?: ArchiveWriter.Format.ZIP
    }

    fun setCompressFormat(ctx: Context, format: ArchiveWriter.Format) {
        sp(ctx).edit().putString("compress_format", format.name).apply()
    }

    fun compressLevel(ctx: Context): ArchiveWriter.Level =
        ArchiveWriter.Level.entries.firstOrNull { it.name == sp(ctx).getString("compress_level", null) }
            ?: ArchiveWriter.Level.STANDARD

    fun setCompressLevel(ctx: Context, level: ArchiveWriter.Level) {
        sp(ctx).edit().putString("compress_level", level.name).apply()
    }

    fun toolbarAtBottom(ctx: Context): Boolean = sp(ctx).getBoolean("toolbar_at_bottom", false)

    fun setToolbarAtBottom(ctx: Context, bottom: Boolean) {
        sp(ctx).edit().putBoolean("toolbar_at_bottom", bottom).apply()
    }

    /** Move the main title bar actions into the single-column strip in portrait. */
    fun hideTitleBarPortrait(ctx: Context): Boolean = sp(ctx).getBoolean("hide_title_bar_portrait", false)

    fun setHideTitleBarPortrait(ctx: Context, hide: Boolean) {
        sp(ctx).edit().putBoolean("hide_title_bar_portrait", hide).apply()
    }

    fun hidePathBarSinglePane(ctx: Context): Boolean = sp(ctx).getBoolean("hide_path_bar_single_pane", false)

    fun setHidePathBarSinglePane(ctx: Context, hide: Boolean) {
        sp(ctx).edit().putBoolean("hide_path_bar_single_pane", hide).apply()
    }

    fun pathBarAtBottom(ctx: Context): Boolean = sp(ctx).getBoolean("path_bar_at_bottom", false)

    fun setPathBarAtBottom(ctx: Context, bottom: Boolean) {
        sp(ctx).edit().putBoolean("path_bar_at_bottom", bottom).apply()
    }

    enum class BackAction { CLOSE, EXIT, UP, UP_EXIT }

    fun backAction(ctx: Context): BackAction {
        val prefs = sp(ctx)
        val saved = prefs.getString("back_action", null)
        return BackAction.entries.firstOrNull { it.name == saved }
            ?: if (prefs.getBoolean("exit_on_back", false)) BackAction.EXIT else BackAction.CLOSE
    }

    fun setBackAction(ctx: Context, action: BackAction) {
        sp(ctx).edit().putString("back_action", action.name).remove("exit_on_back").apply()
    }

    fun vibrateOnCompletion(ctx: Context): Boolean = sp(ctx).getBoolean("vibrate_on_completion", false)

    fun setVibrateOnCompletion(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("vibrate_on_completion", on).apply()
    }

    fun foregroundCompletionNotifications(ctx: Context): Boolean = sp(ctx).getBoolean("foreground_completion_notifications", false)

    fun setForegroundCompletionNotifications(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("foreground_completion_notifications", on).apply()
    }

    /** Skip shared-profile discovery and shortcuts while retaining whole-root protection. */
    fun currentUserInternalStorageOnly(ctx: Context): Boolean =
        sp(ctx).getBoolean("current_user_internal_storage_only", false)

    fun setCurrentUserInternalStorageOnly(ctx: Context, only: Boolean) {
        sp(ctx).edit().putBoolean("current_user_internal_storage_only", only).apply()
    }

    fun rootItemVisible(ctx: Context, pane: Int, id: String): Boolean =
        sp(ctx).getBoolean("root_item_${pane}_$id", RootItems.all.first { it.id == id }.visibleByDefault)

    fun setRootItemVisible(ctx: Context, pane: Int, id: String, visible: Boolean) {
        sp(ctx).edit().putBoolean("root_item_${pane}_$id", visible).apply()
    }

    fun rootItemOrder(ctx: Context): List<RootItems.Item> =
        RootItems.ordered(sp(ctx).getString("root_item_order", null)?.split(',').orEmpty())

    fun setRootItemOrder(ctx: Context, ids: List<String>) {
        sp(ctx).edit().putString("root_item_order", RootItems.ordered(ids).joinToString(",") { it.id }).apply()
    }

    fun documentTreeOrder(ctx: Context): List<String> {
        val raw = sp(ctx).getString("document_tree_order", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length(), array::getString)
        }.getOrDefault(emptyList())
    }

    fun setDocumentTreeOrder(ctx: Context, paths: List<String>) {
        sp(ctx).edit().putString("document_tree_order", JSONArray(paths).toString()).apply()
    }

    fun stripItemOrder(ctx: Context): List<StripItems.Item> =
        StripItems.ordered(sp(ctx).getString("strip_item_order", null)?.split(',').orEmpty())

    fun stripItemVisible(ctx: Context, id: String): Boolean {
        val item = StripItems.all.first { it.id == id }
        return !item.canHide || sp(ctx).getBoolean("strip_item_$id", item.visibleByDefault)
    }

    fun toolbarItems(ctx: Context): Set<String> =
        sp(ctx).getStringSet("strip_toolbar_items", null)?.minus("up")
            ?: StripItems.toolbarDefaults

    fun setStripItems(ctx: Context, ids: List<String>, visible: Set<String>, toolbar: Set<String> = toolbarItems(ctx)) {
        val items = StripItems.ordered(ids)
        val edit = sp(ctx).edit().putString("strip_item_order", items.joinToString(",") { it.id })
            .putStringSet("strip_toolbar_items", toolbar - "up")
        items.forEach { edit.putBoolean("strip_item_${it.id}", !it.canHide || it.id in visible) }
        edit.apply()
    }

    private const val ENTRY_MENU_ITEM_ORDER = "entry_menu_item_order"
    private const val HIDDEN_FILE_MENU_ITEMS = "hidden_file_menu_items"
    private const val HIDDEN_FOLDER_MENU_ITEMS = "hidden_folder_menu_items"

    fun hiddenEntryMenuItems(ctx: Context, folder: Boolean): Set<String> =
        sp(ctx).getStringSet(if (folder) HIDDEN_FOLDER_MENU_ITEMS else HIDDEN_FILE_MENU_ITEMS, null)
            ?: EntryMenuItem.hiddenByDefault(folder)

    fun entryMenuItemOrder(ctx: Context): List<String> =
        sp(ctx).getString(ENTRY_MENU_ITEM_ORDER, null)?.split(',').orEmpty()

    fun setEntryMenuItems(ctx: Context, order: List<String>, files: Set<String>, folders: Set<String>) {
        val edit = sp(ctx).edit()
        if (order.isEmpty()) edit.remove(ENTRY_MENU_ITEM_ORDER)
        else edit.putString(ENTRY_MENU_ITEM_ORDER, order.joinToString(","))
        edit.putStringSet(HIDDEN_FILE_MENU_ITEMS, files)
            .putStringSet(HIDDEN_FOLDER_MENU_ITEMS, folders)
            .apply()
    }

    fun selectionPatterns(ctx: Context): List<String> {
        val raw = sp(ctx).getString(KEY_SELECTION_PATTERNS, null) ?: return emptyList()
        val patterns = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until minOf(patterns.length(), MAX_SELECTION_PATTERNS))
            .map { patterns.optString(it) }.filter { it.isNotBlank() }
    }

    fun rememberSelectionPattern(ctx: Context, pattern: String) {
        val recent = (listOf(pattern) + selectionPatterns(ctx).filter { it != pattern }).take(MAX_SELECTION_PATTERNS)
        sp(ctx).edit().putString(KEY_SELECTION_PATTERNS, JSONArray(recent).toString()).apply()
    }

    data class PatternSelectionTypes(val files: Boolean, val folders: Boolean) {
        val any: Boolean get() = files || folders

        fun includes(isDir: Boolean): Boolean = if (isDir) folders else files
    }

    fun patternSelectionTypes(ctx: Context): PatternSelectionTypes = sp(ctx).let {
        PatternSelectionTypes(it.getBoolean("pattern_select_files", true), it.getBoolean("pattern_select_folders", false))
    }

    fun setPatternSelectionTypes(ctx: Context, types: PatternSelectionTypes) {
        sp(ctx).edit().putBoolean("pattern_select_files", types.files)
            .putBoolean("pattern_select_folders", types.folders).apply()
    }

    /** 0=system region, 1=yy-MM-dd, 2=dd.MM.yy, 3=MM/dd/yy. */
    fun dateFormat(ctx: Context): Int = sp(ctx).getInt("date_format", 0).coerceIn(0, 3)

    fun setDateFormat(ctx: Context, mode: Int) {
        sp(ctx).edit().putInt("date_format", mode.coerceIn(0, 3)).apply()
    }

    /** Row height density: 0=compact 1=normal (default) 2=roomy. Only affects row
     * height / icon size; font size is controlled by [textSize]. */
    fun density(ctx: Context): Int = sp(ctx).getInt(KEY_DENSITY, 1)

    /**
     * ★ Before changing row height, **pin [textSize] to its current value**: when it
     * was never set it tracks row height (so the split doesn't shift the look), and
     * without this pin adjusting row height would bump the font one notch too — but
     * the whole point of the split is that they're independent. The value pinned is
     * the row height level from *before* the change, so the user sees no visible jump.
     */
    fun setDensity(ctx: Context, level: Int) {
        val e = sp(ctx).edit()
        if (!sp(ctx).contains(KEY_TEXT_SIZE)) e.putInt(KEY_TEXT_SIZE, density(ctx))
        e.putInt(KEY_DENSITY, level.coerceIn(0, 2)).apply()
    }

    /**
     * List font size: 0=small 1=medium (the default, inherited from [density]) 2=large.
     *
     * ★ When it was never set it **tracks [density]** — they used to be the same
     * setting (changing row height changed both), and giving font size a hardcoded
     * default on the split would make upgrading users jump one notch on the spot
     * (someone who picked "roomy" would end up with smaller text). But this only
     * applies to the **default lookup**: once the user touches either one (sets font
     * size explicitly, or gets pinned by [setDensity] while changing row height),
     * they are fully independent — **changing row height never changes font size**.
     */
    fun textSize(ctx: Context): Int = sp(ctx).getInt(KEY_TEXT_SIZE, density(ctx))

    fun setTextSize(ctx: Context, level: Int) {
        sp(ctx).edit().putInt(KEY_TEXT_SIZE, level.coerceIn(0, 2)).apply()
    }

    /**
     * Last options for directory compare (JSON, encoding in `CompareSession.optionsToJson`);
     * empty = use defaults. Stored as a single JSON blob rather than split across
     * keys: these options are only read/written as a unit by the compare page —
     * splitting would just produce a bunch of keys to keep in sync, and adding an
     * option would mean changing three places.
     */
    fun compareOptions(ctx: Context): String = sp(ctx).getString("compare_options", "") ?: ""

    fun setCompareOptions(ctx: Context, json: String) {
        sp(ctx).edit().putString("compare_options", json).apply()
    }

    private const val KEY_REMEMBER = "remember_location"
    private const val KEY_FULLSCREEN = "fullscreen"
    private const val KEY_IMG_AUTOFIT = "img_autofit"
    private const val KEY_TERM_KEEP_AWAKE = "terminal_keep_awake"
    private const val KEY_FILL_CUTOUT = "video_fill_cutout"

    /** Keep screen on for the terminal page, default off (avoid pointless battery drain). */
    fun terminalKeepAwake(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_TERM_KEEP_AWAKE, false)

    fun setTerminalKeepAwake(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_TERM_KEEP_AWAKE, on).apply()
    }

    /**
     * Whether the block that makes the local shell report its directory as the terminal title has already been
     * added to `.mkshrc`. It is appended **once**, to an rc file that predates the feature; the flag is what makes
     * "once" mean once — the file belongs to the user, so deleting the block has to keep it deleted.
     */
    fun termTitleRcDone(ctx: Context): Boolean = sp(ctx).getBoolean("term_title_rc", false)

    fun setTermTitleRcDone(ctx: Context) {
        sp(ctx).edit().putBoolean("term_title_rc", true).apply()
    }

    /** Terminal font size (px), remembered after pinch-zoom; 0 = never set, fall back to a screen-density-derived default. */
    fun terminalTextSize(ctx: Context): Int = sp(ctx).getInt("terminal_text_size", 0)

    fun setTerminalTextSize(ctx: Context, px: Int) {
        sp(ctx).edit().putInt("terminal_text_size", px).apply()
    }

    /** Custom terminal font path (inside app-private dir); empty = system monospace. See TerminalFont. */
    fun terminalFont(ctx: Context): String = sp(ctx).getString("terminal_font", "") ?: ""

    fun setTerminalFont(ctx: Context, path: String) {
        sp(ctx).edit().putString("terminal_font", path).apply()
    }

    /** Terminal color scheme path (inside app-private dir); empty = termux default. See TermColors. */
    fun terminalColors(ctx: Context): String = sp(ctx).getString("terminal_colors", "") ?: ""

    fun setTerminalColors(ctx: Context, path: String) {
        sp(ctx).edit().putString("terminal_colors", path).apply()
    }

    /** Text viewer's auto-wrap, default on. */
    fun markdownSoftBreaks(ctx: Context): Boolean = sp(ctx).getBoolean("markdown_soft_breaks", false)

    fun setMarkdownSoftBreaks(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("markdown_soft_breaks", on).apply()
    }

    fun viewerWrap(ctx: Context): Boolean = sp(ctx).getBoolean("viewer_wrap", true)

    fun setViewerWrap(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("viewer_wrap", on).apply()
    }

    enum class ViewerLineNumbers { LEFT, RIGHT, OFF }

    fun viewerLineNumbers(ctx: Context): ViewerLineNumbers {
        val prefs = sp(ctx)
        return when (prefs.getString("viewer_line_numbers_position", null)) {
            "LEFT" -> ViewerLineNumbers.LEFT
            "RIGHT" -> ViewerLineNumbers.RIGHT
            "OFF" -> ViewerLineNumbers.OFF
            else -> if (prefs.getBoolean("viewer_line_numbers", true)) ViewerLineNumbers.LEFT else ViewerLineNumbers.OFF
        }
    }

    fun setViewerLineNumbers(ctx: Context, position: ViewerLineNumbers) {
        sp(ctx).edit().putString("viewer_line_numbers_position", position.name).apply()
    }

    /** Text viewer font size (sp), remembered after pinch-zoom; default 13 (matches the layout initial value). */
    fun viewerTextSize(ctx: Context): Float = sp(ctx).getFloat("viewer_text_size", 13f)

    fun setViewerTextSize(ctx: Context, size: Float) {
        sp(ctx).edit().putFloat("viewer_text_size", size).apply()
    }

    /** PDF reader: one page per screen instead of continuous scrolling. Default off — continuous is the reading default. */
    fun pdfPageMode(ctx: Context): Boolean = sp(ctx).getBoolean("pdf_page_mode", false)

    fun setPdfPageMode(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("pdf_page_mode", on).apply()
    }

    /** Hex viewer font size (sp), default 12 — one notch smaller than text, fits more byte columns per screen. */
    fun hexTextSize(ctx: Context): Float = sp(ctx).getFloat("hex_text_size", 12f)

    fun setHexTextSize(ctx: Context, size: Float) {
        sp(ctx).edit().putFloat("hex_text_size", size).apply()
    }

    /** Most-recent N tracks kept in the network music disk cache (playback/waveform/seek
     * share one download, no duplicates), default 5. */
    fun audioCacheCount(ctx: Context): Int = sp(ctx).getInt("audio_cache_count", 5)

    fun setAudioCacheCount(ctx: Context, n: Int) {
        sp(ctx).edit().putInt("audio_cache_count", n.coerceIn(1, 20)).apply()
    }

    /** Code color theme: -1 follows Twig; nonnegative values retain fixed theme indices. */
    fun codeTheme(ctx: Context): Int = sp(ctx).getInt("code_theme", -1)

    fun setCodeTheme(ctx: Context, i: Int) {
        sp(ctx).edit().putInt("code_theme", i).apply()
    }

    /** Show diff as top/bottom panels instead of side-by-side (default off = side-by-side, single panel on portrait). */
    fun diffStacked(ctx: Context): Boolean = sp(ctx).getBoolean("diff_stacked", false)

    fun setDiffStacked(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("diff_stacked", on).apply()
    }

    // Terminal window-change (resize) capability, remembered per server scheme (probe result)
    const val RESIZE_UNKNOWN = 0
    const val RESIZE_OK = 1
    const val RESIZE_BROKEN = 2

    /** This server's tolerance for window-change: not yet probed / supported / one send disconnects (don't send again). */
    fun termResizeCap(ctx: Context, scheme: String): Int =
        sp(ctx).getInt("term_resize_cap_$scheme", RESIZE_UNKNOWN)

    fun setTermResizeCap(ctx: Context, scheme: String, cap: Int) {
        sp(ctx).edit().putInt("term_resize_cap_$scheme", cap).apply()
    }


    /** Temporary speed-up multiplier when holding the screen, stored as percent (200 = 2×), default 2×. */
    fun longPressSpeed(ctx: Context): Float = sp(ctx).getInt("longpress_speed", 200) / 100f

    fun setLongPressSpeed(ctx: Context, percent: Int) {
        sp(ctx).edit().putInt("longpress_speed", percent).apply()
    }

    const val SUBTITLE_SIZE_MIN = 12
    const val SUBTITLE_SIZE_MAX = 36

    /** Text subtitles only, in sp; independent of per-title track choice memory. */
    fun subtitleSize(ctx: Context): Int =
        sp(ctx).getInt("subtitle_size", 24).coerceIn(SUBTITLE_SIZE_MIN, SUBTITLE_SIZE_MAX)

    fun setSubtitleSize(ctx: Context, size: Int) {
        sp(ctx).edit().putInt("subtitle_size", size.coerceIn(SUBTITLE_SIZE_MIN, SUBTITLE_SIZE_MAX)).apply()
    }

    fun subtitleTextColor(ctx: Context): Int = sp(ctx).getInt("subtitle_text_color", android.graphics.Color.WHITE)

    fun setSubtitleTextColor(ctx: Context, color: Int) {
        sp(ctx).edit().putInt("subtitle_text_color", color).apply()
    }

    /** Disable audio tracks when opening a video; manual track choices still work. */
    fun startVideosWithoutAudio(ctx: Context): Boolean = sp(ctx).getBoolean("start_videos_without_audio", false)

    fun setStartVideosWithoutAudio(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("start_videos_without_audio", on).apply()
    }

    fun autoLoopVideoSeconds(ctx: Context): Int = sp(ctx).getInt("auto_loop_video_seconds", 0)

    fun setAutoLoopVideoSeconds(ctx: Context, seconds: Int) {
        sp(ctx).edit().putInt("auto_loop_video_seconds", seconds).apply()
    }

    /** Remember video playback position and resume next time, default on (records see [PlaybackStore]). */
    fun resumePlayback(ctx: Context): Boolean = sp(ctx).getBoolean("resume_playback", true)

    fun setResumePlayback(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("resume_playback", on).apply()
    }

    /**
     * Remember how the user set up a title in the player — audio track, subtitle and picture
     * scaling — and apply it to the next episode and the next time the file is opened, default
     * on (records see [MediaPrefStore]).
     *
     * Deliberately **its own switch**, not a sub-option of [resumePlayback]: "where I was" and
     * "how I watch this" are independent wishes, and bolting one onto the other is exactly the
     * coupling the settings page keeps getting cleaned of. The three settings it does cover are
     * one wish, not three — nobody wants their audio track remembered but their subtitle
     * forgotten — so they share a switch instead of multiplying it.
     */
    fun rememberMediaPrefs(ctx: Context): Boolean = sp(ctx).getBoolean("remember_media_prefs", true)

    fun setRememberMediaPrefs(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("remember_media_prefs", on).apply()
    }

    fun imageAutoFit(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_IMG_AUTOFIT, true)

    fun setImageAutoFit(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_IMG_AUTOFIT, on).apply()
    }


    /** Fullscreen (hide system status bar), default off. */
    fun fullscreen(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_FULLSCREEN, false)

    fun setFullscreen(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_FULLSCREEN, on).apply()
    }

    /**
     * Let video draw under a punch-hole/notch cutout instead of leaving it letterboxed black,
     * default on. Some devices place the cutout where it visibly clips the picture, so this is
     * its own switch rather than baked into [fullscreen].
     */
    fun fillCutout(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_FILL_CUTOUT, true)

    fun setFillCutout(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_FILL_CUTOUT, on).apply()
    }


    /** Whether to remember the last opened location (default on). */
    fun rememberLocation(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_REMEMBER, true)

    fun setRememberLocation(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_REMEMBER, on).apply()
    }

    /** Last active pane (0=left, 1=right); takes effect together with "remember location". */
    fun activePane(ctx: Context): Int = sp(ctx).getInt("active_pane", 0)

    fun setActivePane(ctx: Context, i: Int) {
        sp(ctx).edit().putInt("active_pane", i).apply()
    }

    /** Persists a pane's last location (expanded local directories + current directory). */
    fun saveLocation(ctx: Context, pane: Int, expandedPaths: List<String>, currentPath: String?) {
        sp(ctx).edit()
            .putString("loc_exp_$pane", expandedPaths.joinToString("\n"))
            .putString("loc_cur_$pane", currentPath ?: "")
            .apply()
    }

    fun locationExpanded(ctx: Context, pane: Int): List<String> =
        sp(ctx).getString("loc_exp_$pane", null)?.split("\n")?.filter { it.isNotEmpty() } ?: emptyList()

    fun locationCurrent(ctx: Context, pane: Int): String? =
        sp(ctx).getString("loc_cur_$pane", null)?.takeIf { it.isNotEmpty() }

    // restic backup passwords (keyed by repo path, user optional). Values are
    // encrypted on disk with Secrets; see ConnectionStore.
    const val FILE_RESTIC_PW = "twig_restic_pw"
    private fun resticSp(ctx: Context) = ctx.getSharedPreferences(FILE_RESTIC_PW, Context.MODE_PRIVATE)

    fun resticPassword(ctx: Context, repoPath: String): String? =
        resticSp(ctx).getString(repoPath, null)?.let { com.twig.app.secure.Secrets.dec(ctx, it) }

    fun setResticPassword(ctx: Context, repoPath: String, pw: String?) {
        resticSp(ctx).edit().apply {
            if (pw == null) remove(repoPath) else sealOrSkip(ctx, pw)?.let { putString(repoPath, it) }
        }.apply()
    }

    /** All restic passwords (plaintext), for backup export. */
    fun resticPasswords(ctx: Context): Map<String, String> =
        resticSp(ctx).all.keys.mapNotNull { k -> resticPassword(ctx, k)?.let { k to it } }.toMap()

    /** Ciphertext for [pw], or null when no key is available — then nothing is stored (never plaintext). */
    private fun sealOrSkip(ctx: Context, pw: String): String? =
        try {
            com.twig.app.secure.Secrets.enc(ctx, pw)
        } catch (e: com.twig.app.secure.Secrets.KeyUnavailable) {
            null
        }

    // Encrypted archive passwords (keyed by archive path, user optional; same trade-off as the restic ones).
    const val FILE_ARCHIVE_PW = "twig_archive_pw"
    private fun archiveSp(ctx: Context) = ctx.getSharedPreferences(FILE_ARCHIVE_PW, Context.MODE_PRIVATE)

    fun archivePassword(ctx: Context, archivePath: String): String? =
        archiveSp(ctx).getString(archivePath, null)?.let { com.twig.app.secure.Secrets.dec(ctx, it) }

    fun setArchivePassword(ctx: Context, archivePath: String, pw: String?) {
        archiveSp(ctx).edit().apply {
            if (pw == null) remove(archivePath) else sealOrSkip(ctx, pw)?.let { putString(archivePath, it) }
        }.apply()
    }

    /** All archive passwords (plaintext), for backup export. */
    fun archivePasswords(ctx: Context): Map<String, String> =
        archiveSp(ctx).all.keys.mapNotNull { k -> archivePassword(ctx, k)?.let { k to it } }.toMap()

    // PDF passwords are independent of archive passwords, keyed by scheme:path.
    const val FILE_PDF_PW = "twig_pdf_pw"
    private fun pdfSp(ctx: Context) = ctx.getSharedPreferences(FILE_PDF_PW, Context.MODE_PRIVATE)

    fun pdfPassword(ctx: Context, path: String): String? =
        pdfSp(ctx).getString(path, null)?.let { com.twig.app.secure.Secrets.dec(ctx, it) }

    fun setPdfPassword(ctx: Context, path: String, pw: String?) {
        pdfSp(ctx).edit().apply {
            if (pw == null) remove(path) else sealOrSkip(ctx, pw)?.let { putString(path, it) }
        }.apply()
    }

    /** Plaintext passwords for configuration backup; re-encrypted on import. */
    fun pdfPasswords(ctx: Context): Map<String, String> =
        pdfSp(ctx).all.keys.mapNotNull { k -> pdfPassword(ctx, k)?.let { k to it } }.toMap()

    // ---- Thumbnails ----

    /** Thumbnail master switch, default off; when off, the list looks exactly like the pre-thumbnail era. */
    /**
     * Auto-play the next episode when one finishes. Default **on** — marathon
     * watching is the default expectation for series; users who don't want it turn
     * it off once, but defaulting off makes the feature invisible to most people.
     */
    fun playFolderMusic(ctx: Context): Boolean = sp(ctx).getBoolean("play_folder_music", true)

    fun setPlayFolderMusic(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("play_folder_music", on).apply()
    }

    fun autoNextEpisode(ctx: Context): Boolean = sp(ctx).getBoolean("auto_next_ep", true)

    fun setAutoNextEpisode(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("auto_next_ep", on).apply()
    }

    fun groupListThumbs(ctx: Context): Boolean = sp(ctx).getBoolean("group_list_thumbs", true)
    fun setGroupListThumbs(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("group_list_thumbs", on).apply()
    }

    fun thumbs(ctx: Context): Boolean = sp(ctx).getBoolean("thumbs_on", false)

    fun setThumbs(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("thumbs_on", on).apply()
    }

    /** View mode: 0=list with large thumbnails, 1=media grid, 2=all-files grid, 3=compact list. */
    fun thumbsGrid(ctx: Context): Int = sp(ctx).getInt("thumbs_grid", 0)

    fun setThumbsGrid(ctx: Context, mode: Int) {
        sp(ctx).edit().putInt("thumbs_grid", mode.coerceIn(0, 3)).apply()
    }

    /**
     * Grid cell size: 0=small 1=normal 2=large, default normal.
     *
     * The tier is the **target edge of one cell**, not a column count: the pane divides its own width by it
     * (see [ui.AutoFitGrid]), so the same tier gives a phone 4 columns and a tablet 8 — which is the point,
     * a cell keeps roughly the same physical size everywhere instead of a tablet showing four huge pictures.
     */
    fun gridCell(ctx: Context): Int = sp(ctx).getInt("grid_cell", 1)

    fun setGridCell(ctx: Context, tier: Int) {
        sp(ctx).edit().putInt("grid_cell", tier.coerceIn(0, 2)).apply()
    }

    /** Target cell edge in dp for the current tier; "large" (96dp) is what every build up to 1.10.0 used. */
    fun gridCellDp(ctx: Context): Int = intArrayOf(64, 80, 96)[gridCell(ctx).coerceIn(0, 2)]

    /** Show filenames in grid mode, default on. */
    fun thumbsGridNames(ctx: Context): Boolean = sp(ctx).getBoolean("thumbs_grid_names", true)

    fun setThumbsGridNames(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("thumbs_grid_names", on).apply()
    }

    /** Generate thumbnails for network files (download full file, decode), default off;
     * when off, still reads EXIF-embedded thumbnails. */
    fun thumbsNetwork(ctx: Context): Boolean = sp(ctx).getBoolean("thumbs_network", false)

    fun setThumbsNetwork(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("thumbs_network", on).apply()
    }

    /** Prefer embedded (EXIF) thumbnails, default off (embedded ones are small and look blurry when upscaled). */
    fun thumbsEmbedded(ctx: Context): Boolean = sp(ctx).getBoolean("thumbs_embedded", false)

    fun setThumbsEmbedded(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("thumbs_embedded", on).apply()
    }

    /** Show remembered video progress inside thumbnails; independent of thumbnail generation. */
    fun thumbsPlaybackProgress(ctx: Context): Boolean = sp(ctx).getBoolean("thumbs_playback_progress", true)

    fun setThumbsPlaybackProgress(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("thumbs_playback_progress", on).apply()
    }

    /**
     * Read the first bytes of files with no extension to pick their icon, viewer and thumbnail
     * ([FileSniff]), default off. Off means none of it: no head is read at bind time or on a
     * tap, and whatever was sniffed so far is forgotten, so rows go back to the generic icon.
     */
    fun sniffTypes(ctx: Context): Boolean = sp(ctx).getBoolean("sniff_types", false)

    fun setSniffTypes(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("sniff_types", on).apply()
        if (!on) FileSniff.clear()
    }

    /** Count direct folders/files for visible directories; opt-in. */
    fun folderCounts(ctx: Context): Boolean = sp(ctx).getBoolean("folder_counts", false)

    fun setFolderCounts(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("folder_counts", on).apply()
        // Local empty-folder indicators share this cache even when counts are hidden.
    }

    fun folderCountsLocalOnly(ctx: Context): Boolean = sp(ctx).getBoolean("folder_counts_local_only", true)

    fun setFolderCountsLocalOnly(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("folder_counts_local_only", on).apply()
    }

    fun folderCountsFor(ctx: Context, scheme: String): Boolean =
        folderCounts(ctx) && (scheme == "file" || !folderCountsLocalOnly(ctx))

    const val PANE_LAYOUT_FOLLOW_ORIENTATION = 0
    const val PANE_LAYOUT_SINGLE = 1
    const val PANE_LAYOUT_DUAL = 2

    fun paneLayout(ctx: Context): Int = sp(ctx).getInt("pane_layout", PANE_LAYOUT_FOLLOW_ORIENTATION)
        .takeIf { it in PANE_LAYOUT_FOLLOW_ORIENTATION..PANE_LAYOUT_DUAL } ?: PANE_LAYOUT_FOLLOW_ORIENTATION

    fun setPaneLayout(ctx: Context, mode: Int) {
        sp(ctx).edit().putInt("pane_layout", mode.coerceIn(PANE_LAYOUT_FOLLOW_ORIENTATION, PANE_LAYOUT_DUAL)).apply()
    }

    /** Pane visibility is independent of the toolbar and strip density chosen for the orientation. */
    fun dualPane(ctx: Context): Boolean = when (paneLayout(ctx)) {
        PANE_LAYOUT_SINGLE -> false
        PANE_LAYOUT_DUAL -> true
        else -> ctx.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    }

    /** Allow row taps to toggle selection while at least one item is checked; opt-in. */
    fun tapRowToSelect(ctx: Context): Boolean = sp(ctx).getBoolean("tap_row_to_select", false)

    fun setTapRowToSelect(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("tap_row_to_select", on).apply()
    }

    /** Show permission bits in file rows when supplied by the backend; opt-in. */
    fun unixPermissions(ctx: Context): Boolean = sp(ctx).getBoolean("unix_permissions", false)

    fun setUnixPermissions(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("unix_permissions", on).apply()
    }

    /** Compact numeric permission labels by default; independent of whether the row is shown. */
    fun unixPermissionsOctal(ctx: Context): Boolean = sp(ctx).getBoolean("unix_permissions_octal", true)

    fun setUnixPermissionsOctal(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("unix_permissions_octal", on).apply()
    }

    /** Keep independent tree branches open instead of using accordion expansion. */
    fun allowMultipleExpandedNodes(ctx: Context): Boolean = sp(ctx).getBoolean("allow_multiple_expanded_nodes", false)

    fun setAllowMultipleExpandedNodes(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("allow_multiple_expanded_nodes", on).apply()
    }

    /** Reclaim tree indentation when ancestors scroll out of view. */
    fun autoTreeIndent(ctx: Context): Boolean = sp(ctx).getBoolean("auto_tree_indent", true)

    fun setAutoTreeIndent(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("auto_tree_indent", on).apply()
    }

    /** Show hidden files (dotfiles and dot-directories), default off. */
    fun showHidden(ctx: Context): Boolean = sp(ctx).getBoolean("show_hidden", false)

    fun setShowHidden(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("show_hidden", on).apply()
    }

    /** Draw a subtle divider between list rows, default off. */
    fun rowDivider(ctx: Context): Boolean = sp(ctx).getBoolean("row_divider", false)

    fun setRowDivider(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("row_divider", on).apply()
    }

    /**
     * Text decoding priority: when the bytes are not Unicode, try each in this order
     * (see [TextCodec]). Default is GB18030 only — a strict superset of GBK, so it
     * still matches the old scattered "UTF-8 fails, fall back to GBK" behavior.
     *
     * ★ Empty list (user cleared all candidates) and "never set" are two different
     * things: the first stores an empty string, the second has no key at all; only
     * the second gets the default. Writing `getString(key, "GB18030")` would make it
     * pop back up after a clear-then-reboot.
     *
     * ★ `GBK` is **rewritten to GB18030 on read** rather than dropped: it was in the
     * candidate list until 0.98.0, so it sits in existing installs' preferences, and
     * the picker only keeps names that are still candidates — silently filtering it
     * out would leave those users with an empty list and no Chinese decoding at all.
     */
    fun textCharsets(ctx: Context): List<String> {
        val raw = sp(ctx).getString("text_charsets", null) ?: return listOf("GB18030")
        return raw.split(',').filter { it.isNotEmpty() }
            .map { if (it == "GBK") "GB18030" else it }
            .distinct()
    }

    fun setTextCharsets(ctx: Context, names: List<String>) {
        sp(ctx).edit().putString("text_charsets", names.joinToString(",")).apply()
    }

    /**
     * Privileged access mode: [Privileged.OFF] / [Privileged.ROOT] / [Privileged.SHIZUKU],
     * default off. Remembering the choice is so the next launch auto-connects —
     * **not** a guarantee that authorization is still valid: Magisk can be "one-shot",
     * and Shizuku re-handshakes after service restart, so restoration always retries
     * the connect and silently falls back to OFF on failure.
     */
    fun privilegedMode(ctx: Context): Int = sp(ctx).getInt("privileged_mode", Privileged.OFF)

    fun setPrivilegedMode(ctx: Context, mode: Int) {
        sp(ctx).edit().putInt("privileged_mode", mode).apply()
    }

    fun trashEnabled(ctx: Context): Boolean = sp(ctx).getBoolean("trash_enabled", true)
    fun setTrashEnabled(ctx: Context, enabled: Boolean) { sp(ctx).edit().putBoolean("trash_enabled", enabled).apply() }

    /** Signature of preferences that affect main UI layout; when it changes after
     * returning from settings, MainActivity recreates. */
    fun uiSignature(ctx: Context): String = listOf(
        palette(ctx), density(ctx), textSize(ctx), thumbs(ctx), groupListThumbs(ctx), thumbsGrid(ctx), thumbsGridNames(ctx), gridCell(ctx), thumbsPlaybackProgress(ctx),
        showHidden(ctx), currentUserInternalStorageOnly(ctx), rowDivider(ctx), autoTreeIndent(ctx), allowMultipleExpandedNodes(ctx), paneLayout(ctx), tapRowToSelect(ctx), sniffTypes(ctx), dateFormat(ctx), folderCounts(ctx), folderCountsLocalOnly(ctx), unixPermissions(ctx), unixPermissionsOctal(ctx), trashEnabled(ctx), toolbarAtBottom(ctx), hideTitleBarPortrait(ctx), hidePathBarSinglePane(ctx), pathBarAtBottom(ctx),
    ).joinToString(",")

    /** Last active queue id (NOW or a named playlist), used by cold-start resume to locate the right list. */
    fun lastQueueId(ctx: Context): String? = sp(ctx).getString("last_queue_id", null)?.takeIf { it.isNotEmpty() }

    fun setLastQueueId(ctx: Context, id: String) {
        sp(ctx).edit().putString("last_queue_id", id).apply()
    }

    // ---- Slideshow ----

    /** Slideshow autoplay interval (ms), default 3000. */
    fun slideshowIntervalMs(ctx: Context): Long = sp(ctx).getLong("slideshow_interval_ms", 3000L)

    fun setSlideshowIntervalMs(ctx: Context, ms: Long) {
        sp(ctx).edit().putLong("slideshow_interval_ms", ms).apply()
    }

    /** Default to shuffle when entering slideshow from a directory menu, default off (toggleable mid-playback). */
    fun slideshowShuffle(ctx: Context): Boolean = sp(ctx).getBoolean("slideshow_shuffle", false)

    fun setSlideshowShuffle(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("slideshow_shuffle", on).apply()
    }

    /** After playing through in order, loop back to the start, default on; off = stop on the last slide. */
    fun slideshowLoop(ctx: Context): Boolean = sp(ctx).getBoolean("slideshow_loop", true)

    fun setSlideshowLoop(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("slideshow_loop", on).apply()
    }

    /** Keep screen on during autoplay, default on. */
    fun slideshowKeepAwake(ctx: Context): Boolean = sp(ctx).getBoolean("slideshow_keep_awake", true)

    fun setSlideshowKeepAwake(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("slideshow_keep_awake", on).apply()
    }

    /** Cap on images found by recursive scan (prevents unbounded scans of huge trees), default 3000. */
    fun slideshowMaxImages(ctx: Context): Int = sp(ctx).getInt("slideshow_max_images", 3000)

    fun setSlideshowMaxImages(ctx: Context, n: Int) {
        sp(ctx).edit().putInt("slideshow_max_images", n).apply()
    }

    /**
     * Stable device identifier for this device, generated on first use and immutable after.
     *
     * Jellyfin / Emby use it to tell "which device is playing" — if it changes
     * every connection, the server accumulates a long list of one-shot device
     * records, and "now playing" sessions can't reconnect to the previous one.
     * Not using `ANDROID_ID`: that's a permission-gated privacy identifier, and
     * here we just need a random string we can recognize ourselves.
     */
    fun deviceId(ctx: Context): String {
        sp(ctx).getString("device_id", null)?.let { if (it.isNotEmpty()) return it }
        val id = java.util.UUID.randomUUID().toString()
        sp(ctx).edit().putString("device_id", id).apply()
        return id
    }

    fun paletteChoice(ctx: Context): AppTheme.Palette {
        val saved = sp(ctx).getString("theme_palette", null)
        return AppTheme.Palette.entries.firstOrNull { it.name == saved } ?: AppTheme.Palette.GREEN
    }

    private var sessionPalette = randomPalette()

    private fun randomPalette() = AppTheme.Palette.entries.filterNot { it == AppTheme.Palette.RANDOM }.random()

    fun palette(ctx: Context): AppTheme.Palette =
        paletteChoice(ctx).let { if (it == AppTheme.Palette.RANDOM) sessionPalette else it }

    fun shufflePalette() {
        sessionPalette = randomPalette()
    }

    fun setPalette(ctx: Context, choice: AppTheme.Palette) {
        if (paletteChoice(ctx) == choice) return
        if (choice == AppTheme.Palette.RANDOM) shufflePalette()
        sp(ctx).edit().putString("theme_palette", choice.name).apply()
        AppTheme.changePalette(ctx)
    }

    /** Theme choice: AppCompatDelegate.MODE_NIGHT_* or AppTheme.MODE_OLED / MODE_SYSTEM_OLED. */
    fun themeMode(ctx: Context): Int =
        sp(ctx).getInt(KEY_THEME, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setThemeMode(ctx: Context, mode: Int) {
        val previous = themeMode(ctx)
        if (previous == mode) return
        sp(ctx).edit().putInt(KEY_THEME, mode).apply()
        AppTheme.change(ctx, previous, mode)
    }
}
