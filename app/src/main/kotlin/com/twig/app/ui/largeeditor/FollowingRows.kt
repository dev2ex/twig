package com.twig.app.ui.largeeditor

import com.twig.core.edit.TextLineRange
import com.twig.core.edit.TextWindow

/** Independent bounded samples of logical rows after the first row of the editable window. */
internal data class FollowingRow(val range: TextLineRange, val window: TextWindow)
internal data class FollowingRows(
    val owner: TextLineRange,
    val firstNumber: Long?,
    val rows: List<FollowingRow>,
    val reachesEnd: Boolean,
    val column: Long,
)
