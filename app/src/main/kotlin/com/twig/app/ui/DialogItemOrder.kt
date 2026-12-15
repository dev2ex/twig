package com.twig.app.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

internal fun RecyclerView.layoutDialogItems() {
    val metrics = resources.displayMetrics
    val availableHeight = (resources.configuration.screenHeightDp - 230).coerceAtLeast(96) * metrics.density
    layoutParams.height = minOf(metrics.heightPixels * 0.55f, availableHeight).toInt()
    layoutManager = LinearLayoutManager(context)
}

internal fun <T> RecyclerView.attachItemOrder(
    items: MutableList<T>,
    onMoved: () -> Unit = {},
): ItemTouchHelper {
    val listAdapter = requireNotNull(adapter)
    return ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(rv: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val from = source.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
            items.add(to, items.removeAt(from))
            listAdapter.notifyItemMoved(from, to)
            onMoved()
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
    }).also { it.attachToRecyclerView(this) }
}

@SuppressLint("ClickableViewAccessibility")
internal fun View.bindDragHandle(drag: ItemTouchHelper, holder: RecyclerView.ViewHolder) {
    setOnTouchListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_DOWN) drag.startDrag(holder)
        false
    }
}
