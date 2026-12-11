package com.callingapp.ui

import android.content.Context
import android.widget.FrameLayout

/**
 * Keeps its child at a fixed aspect ratio (width / height), centred.
 * fill = false: fit inside the parent (letterbox). fill = true: cover the parent (centre-crop, like WhatsApp video).
 */
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    var aspect = 9f / 16f
        set(v) { if (v > 0 && v != field) { field = v; requestLayout() } }
    var fill = false
        set(v) { if (v != field) { field = v; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var nw = w
        var nh = h
        if (w > 0 && h > 0) {
            val wider = w.toFloat() / h > aspect
            if (wider != fill) nw = (h * aspect).toInt() else nh = (w / aspect).toInt()
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(nw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(nh, MeasureSpec.EXACTLY))
    }
}
