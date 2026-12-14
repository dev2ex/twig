package com.twig.app

/** The enum names are stored in preferences independently of the displayed labels. */
enum class EntryMenuItem(
    val label: Int,
    val icon: Int,
    val inFileMenu: Boolean = true,
    val inFolderMenu: Boolean = true,
) {
    SELECT(R.string.action_select, R.drawable.ic_sel_check),
    SELECT_ALL(R.string.action_select_all, R.drawable.ic_sel_check, inFileMenu = false),
    INFO(R.string.file_info, R.drawable.ic_info),
    REFRESH(R.string.action_refresh, R.drawable.ic_refresh),
    NEW_FOLDER(R.string.action_new_folder, R.drawable.ic_new_folder, inFileMenu = false),
    NEW_TEXT(R.string.action_new_text, R.drawable.ic_new_text, inFileMenu = false),
    TREEMAP(R.string.strip_map, R.drawable.ic_treemap, inFileMenu = false),
    SEARCH(R.string.action_search, R.drawable.ic_search),
    SELECTION(R.string.info_selected, R.drawable.ic_sel_check),
    GENERATE_INDEX(R.string.index_generate, R.drawable.ic_index_generate, inFileMenu = false),
    IMPORT_INDEX(R.string.index_import, R.drawable.ic_index_import, inFileMenu = false),
    REVEAL(R.string.treemap_reveal, R.drawable.ic_pane_to_right, inFileMenu = false),
    SLIDESHOW(R.string.slideshow, R.drawable.ic_play, inFileMenu = false),
    TERMINAL(R.string.terminal_here, R.drawable.ic_terminal, inFileMenu = false),
    ROOT_TERMINAL(R.string.terminal_here_root, R.drawable.ic_terminal, inFileMenu = false),
    SHIZUKU_TERMINAL(R.string.terminal_here_shizuku, R.drawable.ic_terminal, inFileMenu = false),
    COMMAND(R.string.cmd_shortcut, R.drawable.ic_play, inFileMenu = false),
    OPEN_WITH(R.string.open_with_external, R.drawable.ic_open_with, inFolderMenu = false),
    OPEN_AS(R.string.open_as, R.drawable.ic_tune, inFolderMenu = false),
    SHORTCUT(R.string.action_pin_shortcut, R.drawable.ic_shortcut),
    SHARE_FOLDER(R.string.share_dir_menu, R.drawable.ic_share_wifi, inFileMenu = false),
    SHARE_FILE(R.string.action_share, R.drawable.ic_share, inFolderMenu = false),
    FAVORITE(R.string.action_add_favorite, R.drawable.ic_star, inFileMenu = false),
    REFRESH_THUMB(R.string.action_refresh_thumb, R.drawable.ic_file_image),
    CLIPBOARD(R.string.action_clip_add, R.drawable.ic_clipboard),
    COPY(R.string.strip_copy, R.drawable.ic_copy),
    EXTRACT(R.string.extract_to, R.drawable.ic_file_archive, inFolderMenu = false),
    MOVE(R.string.strip_move, R.drawable.ic_move),
    COMPRESS(R.string.strip_compress, R.drawable.ic_compress),
    RENAME(R.string.strip_rename, R.drawable.ic_rename),
    DELETE(R.string.action_delete, R.drawable.ic_delete);

    companion object {
        private val byName = entries.associateBy { it.name }

        fun ordered(names: List<String>): List<EntryMenuItem> =
            (names.mapNotNull(byName::get) + entries).distinct()
    }
}
