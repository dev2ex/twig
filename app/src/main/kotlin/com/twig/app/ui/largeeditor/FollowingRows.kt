package com.twig.app.ui.largeeditor

import com.twig.core.edit.TextLineRange
import com.twig.core.edit.TextWindow

/** Independent bounded samples after the first editable row, plus its true prefix when clipped. */
internal data class FollowingRow(val range: TextLineRange, val window: TextWindow)
internal data class FollowingRows(
    val owner: TextLineRange,
    val firstNumber: Long?,
    val rows: List<FollowingRow>,
    val reachesEnd: Boolean,
    val column: Long,
    val prefix: TextWindow? = null,
)
