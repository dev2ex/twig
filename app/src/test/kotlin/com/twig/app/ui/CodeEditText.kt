package com.twig.app.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText

/** Historical control for host rendering comparisons; excluded from the APK. */
class CodeEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle,
) : AppCompatEditText(context, attrs, defStyleAttr) {

    /** Width reserved for the cursor (px). The cursor paint is typically about 2px wide; 3dp leaves enough headroom. */
    val cursorPad: Int = (resources.displayMetrics.density * 3f).toInt().coerceAtLeast(2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.EXACTLY) {
            setMeasuredDimension(measuredWidth + cursorPad, measuredHeight)
        }
    }
}
