package com.twig.app.ui.pane

import kotlin.math.abs

/** Keeps the dominant drag direction until the next gesture. */
internal class ScrollAxisLock(private val touchSlop: Int) {
    enum class Axis { HORIZONTAL, VERTICAL }

    var axis: Axis? = null
        private set
    private var distanceX = 0f
    private var distanceY = 0f

    fun reset() {
        axis = null
        distanceX = 0f
        distanceY = 0f
    }

    fun update(dx: Float, dy: Float): Axis? {
        if (axis == null) {
            distanceX += abs(dx)
            distanceY += abs(dy)
            if (maxOf(distanceX, distanceY) > touchSlop) {
                axis = if (distanceY >= distanceX) Axis.VERTICAL else Axis.HORIZONTAL
            }
        }
        return axis
    }
}
