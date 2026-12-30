package com.twig.app.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.twig.app.R

private fun View.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

internal class SymbolButton(context: Context, val primary: String, val alternate: String) : Button(context) {
    private val hintPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = android.graphics.Paint.Align.RIGHT
    }
    private var corner = ""

    init {
        isAllCaps = false
        maxLines = 1
        minWidth = 0
        minHeight = 0
        textSize = 17f
    }

    fun update(shift: Boolean) {
        text = if (shift) alternate else primary
        corner = if (shift) primary else alternate
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        hintPaint.color = currentTextColor
        hintPaint.alpha = 115
        hintPaint.textSize = minOf(textSize * 0.65f, height * 0.32f, width * 0.28f)
        canvas.drawText(corner, width - dp(8).toFloat(), dp(5) - hintPaint.ascent(), hintPaint)
    }
}

internal object QuickKeys {
    fun toggle(body: FrameLayout, toggleRing: GradientDrawable, click: () -> Unit): ImageButton {
        fun dp(value: Int) = body.dp(value)
        val actionsToggle = ImageButton(body.context).apply {
            visibility = View.GONE
            background = android.graphics.drawable.InsetDrawable(
                toggleRing.apply {
                    shape = GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                },
                dp(8)
            )
            setPadding(0, 0, 0, 0)
            setImageResource(R.drawable.ic_chevron_down)
            alpha = 0.55f
            contentDescription = context.getString(R.string.editor_actions)
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
            setOnClickListener { click() }
        }
        body.addView(actionsToggle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = dp(24)
            bottomMargin = dp(24)
        })
        return actionsToggle
    }

    fun show(actions: View, toggle: ImageButton, open: Boolean, available: Boolean = true) {
        toggle.visibility = if (available) View.VISIBLE else View.GONE
        actions.visibility = if (available && open) View.VISIBLE else View.GONE
        toggle.rotation = if (open) 0f else 180f
        toggle.isSelected = open
    }

    fun bind(actions: ViewPager2, page: View, symbols: View) {
        val pages = listOf(page, symbols)
        actions.offscreenPageLimit = 1
        actions.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = pages.size
            override fun getItemViewType(position: Int) = position
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val view = pages[viewType]
                view.layoutParams = RecyclerView.LayoutParams(-1, -1)
                return object : RecyclerView.ViewHolder(view) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        }
    }

    fun symbols(
        parent: LinearLayout,
        terminal: Boolean,
        shifted: () -> Boolean,
        ready: () -> Boolean,
        configure: (SymbolButton) -> Unit,
        insert: (String, Boolean) -> Unit
    ) {
        for (keys in listOf("(){}[]<>", "'/|-;=!*")) {
            val row = LinearLayout(parent.context)
            parent.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
            for (slot in keys) {
                val ch = if (!terminal) slot else when (slot) {
                    '/' -> '`'
                    '|' -> '$'
                    '-' -> '~'
                    else -> slot
                }
                val alternate = when (slot) {
                    ')' -> '@'
                    '}' -> '#'
                    ']' -> '^'
                    '|' -> '&'
                    '<' -> ','
                    '>' -> '.'
                    '\'' -> '"'
                    '-' -> '_'
                    '/' -> '\\'
                    ';' -> ':'
                    '=' -> '+'
                    '!' -> '?'
                    '*' -> '%'
                    else -> slot
                }
                val close = when (ch) {
                    '(' -> ')'
                    '{' -> '}'
                    '[' -> ']'
                    '\'' -> if (terminal) null else ch
                    else -> null
                }
                val value = if (close == null) ch.toString() else "$ch$close"
                val caption = if (ch == '\'') ch.toString() else value
                val button = SymbolButton(parent.context, caption, alternate.toString())
                button.setPadding(0, 0, 0, 0)
                button.minimumWidth = 0
                button.minimumHeight = 0
                button.isFocusable = false
                configure(button)
                button.update(shifted())
                fun typeSymbol(useAlternate: Boolean) {
                    if (!ready()) return
                    if (useAlternate) insert(button.alternate, false)
                    else insert(value, close != null)
                }
                button.setOnClickListener { typeSymbol(shifted()) }
                button.setOnLongClickListener {
                    typeSymbol(!shifted())
                    true
                }
                row.addView(button, LinearLayout.LayoutParams(0, -1, 1f))
            }
        }
    }
}
