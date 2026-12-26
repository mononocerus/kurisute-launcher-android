package com.kurisute.launcher

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.launch

internal class AdaptiveWindow(private val root: FrameLayout) {
    private val buttons = mutableListOf<ImageButton>()
    private fun dp(n: Int) = (n * root.resources.displayMetrics.density).toInt()

    fun add(icon: Int, action: TextView) {
        val button = ImageButton(root.context).apply {
            setImageResource(icon)
            setBackgroundResource(R.drawable.bg_fab_pill)
            contentDescription = action.text
            elevation = dp(7).toFloat()
            visibility = View.GONE
            setOnClickListener { action.performClick() }
        }
        buttons.add(button)
        root.addView(button, FrameLayout.LayoutParams(dp(48), dp(48)))
    }

    fun observe(activity: MainActivity) {
        var fold: FoldingFeature? = null
        var cutout = androidx.core.graphics.Insets.NONE
        val parent = root.parent as View
        fun fit() {
            val w = parent.width
            val h = parent.height
            if (w <= 0 || h <= 0) return
            val margins = android.graphics.Rect(cutout.left, cutout.top, cutout.right, cutout.bottom)
            fold?.let {
                val b = it.bounds
                if (it.orientation == FoldingFeature.Orientation.VERTICAL && b.left in 1 until w && b.right < w) {
                    if (b.left >= w - b.right) margins.right = w - b.left else margins.left = b.right
                } else if (it.orientation == FoldingFeature.Orientation.HORIZONTAL && b.top in 1 until h && b.bottom < h) {
                    if (b.top >= h - b.bottom) margins.bottom = h - b.top else margins.top = b.bottom
                }
            }
            val lp = root.layoutParams as ViewGroup.MarginLayoutParams
            if (margins != android.graphics.Rect(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin)) {
                lp.setMargins(margins.left, margins.top, margins.right, margins.bottom)
                root.layoutParams = lp
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            fit()
            insets
        }
        parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
                    fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                        it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL
                    }
                    fit()
                }
            }
        }
    }

    fun layout(fabRight: Boolean) {
        val w = root.width
        val h = root.height
        val panel = root.findViewById<View>(R.id.menuPanel)
        val targetWidth = minOf(dp(if (w >= dp(900)) 336 else 276), w)
        if (targetWidth != panel.layoutParams.width) {
            panel.layoutParams = panel.layoutParams.apply { width = targetWidth }
        }
        val side = (w - h * 16 / 9) / 2
        val band = (h - w * 9 / 16) / 2
        val size = dp(48)
        val gap = dp(8)
        val vertical = side >= size && h >= 4 * (size + gap) + dp(64)
        val horizontal = band >= size && w >= dp(480)
        buttons.forEachIndexed { i, button ->
            val x = if (vertical) {
                if (fabRight) (side - size) / 2 else w - (side + size) / 2
            } else (if (i % 2 == 0) w / 6 else w * 5 / 6) - size / 2
            val y = if (vertical) (h - 4 * size - 3 * gap) / 2 + i * (size + gap)
                else if (i < 2) (band - size) / 2 else h - (band + size) / 2
            button.x = x.toFloat()
            button.y = y.toFloat()
            button.visibility = if (vertical || horizontal) View.VISIBLE else View.GONE
        }
    }
}
