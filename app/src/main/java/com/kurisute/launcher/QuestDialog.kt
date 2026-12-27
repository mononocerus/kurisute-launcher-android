package com.kurisute.launcher

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import com.kurisute.launcher.auto.QuestTracker

/** A modeless panel in the game window. Only touches inside the panel are consumed. */
internal class QuestDialog(private val activity: MainActivity) {
    private val root get() = activity.findViewById<FrameLayout>(R.id.rootContainer)
    private val categories = listOf("daily", "weekly", "event", "unfinished")
    private var active = 0
    private var picked = false
    private var chinese = true
    private var data: QuestTracker.Snapshot? = null
    private var panel: LinearLayout? = null
    private lateinit var title: TextView
    private lateinit var close: TextView
    private lateinit var tabs: List<TextView>
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val rows = Rows()
    val isShowing get() = panel != null

    private fun dp(n: Int) = (activity.resources.displayMetrics.density * n).toInt()
    private fun label(zh: String, ja: String) = if (chinese) zh else ja
    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(activity.getColor(color))
    }
    private fun text(size: Float, color: Int = R.color.text_primary) = TextView(activity).apply {
        textSize = size
        setTextColor(activity.getColor(color))
        gravity = Gravity.CENTER_VERTICAL
    }

    private val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }

    private fun fit() {
        val view = panel ?: return
        val w = minOf(dp(342), (root.width - dp(12)).coerceAtLeast(1))
        val h = minOf(dp(398), (root.height - dp(12)).coerceAtLeast(1))
        if (view.layoutParams.width != w || view.layoutParams.height != h) {
            view.layoutParams = FrameLayout.LayoutParams(w, h)
        }
        view.x = view.x.coerceIn(0f, (root.width - w).coerceAtLeast(0).toFloat())
        view.y = view.y.coerceIn(0f, (root.height - h).coerceAtLeast(0).toFloat())
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(tracker: QuestTracker, isChinese: Boolean) {
        if (isShowing) {
            refresh(tracker, isChinese)
            return
        }
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(R.color.panel_bg, 12).apply {
                setStroke(dp(1), activity.getColor(R.color.btn_stroke))
            }
            elevation = dp(7).toFloat()
            isClickable = true
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        panel = view
        val header = LinearLayout(activity)
        title = text(14f).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(7), 0, 0, 0)
            var dx = 0f
            var dy = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dx = view.x - e.rawX
                        dy = view.y - e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        view.x = dx + e.rawX
                        view.y = dy + e.rawY
                        fit()
                    }
                }
                true
            }
        }
        close = text(22f, R.color.text_secondary).apply {
            gravity = Gravity.CENTER
            text = "×"
            setOnClickListener { dismiss() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(close, dp(44), -1)
        view.addView(header, -1, dp(44))
        val strip = LinearLayout(activity)
        tabs = categories.indices.map { i ->
            val tab = text(11.5f).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    active = i
                    picked = true
                    render()
                    list.setSelection(0)
                }
            }
            strip.addView(tab, LinearLayout.LayoutParams(0, -1, 1f).apply {
                if (i > 0) marginStart = dp(4)
            })
            tab
        }
        view.addView(strip, -1, dp(44))
        empty = text(13f, R.color.text_secondary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
        }
        list = ListView(activity).apply {
            divider = null
            dividerHeight = dp(6)
            adapter = rows
            emptyView = empty
            isFocusable = false
        }
        val body = FrameLayout(activity)
        body.addView(list, -1, -1)
        body.addView(empty, -1, -1)
        view.addView(body, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        root.addView(view)
        view.x = dp(10).toFloat()
        view.y = dp(10).toFloat()
        root.addOnLayoutChangeListener(resize)
        fit()
        refresh(tracker, isChinese)
    }

    fun refresh(tracker: QuestTracker, isChinese: Boolean) {
        if (!isShowing) return
        val snapshot = tracker.snapshot(isChinese)
        if (data == snapshot && chinese == isChinese) return
        chinese = isChinese
        data = snapshot
        if (!picked && snapshot.items.isNotEmpty()) {
            active = categories.indexOfFirst { cat -> snapshot.items.any { it.cat == cat } }.coerceAtLeast(0)
            picked = true
        }
        render()
    }

    private fun render() {
        val state = data ?: return
        val count = state.items.count { it.claimable }
        title.text = label("任务进度  ·  $count 项可领取", "ミッション  ·  受取可能 $count 件")
        close.contentDescription = label("关闭任务", "閉じる")
        val names = if (chinese) listOf("每日", "每周", "活动", "未完成")
            else listOf("デイリー", "ウィークリー", "イベント", "未達成")
        tabs.forEachIndexed { i, tab ->
            val items = state.items.filter { if (i == 3) !it.claimable else it.cat == categories[i] }
            tab.text = names[i] + "\n" + items.size
            tab.isSelected = active == i
            tab.background = surface(if (active == i) R.color.accent_blue else R.color.btn_surface, 7)
            if (active == i) rows.items = items
        }
        empty.text = when {
            !state.tableReady -> label("等待游戏加载任务资料…", "ミッション情報を読み込み中…")
            !state.synced -> label("请进入游戏内任务页同步进度", "ゲームのミッション画面を開いてください")
            active == 3 -> label("没有未完成的任务", "未達成のミッションはありません")
            else -> label("此分类暂无待办任务", "この分類に残りのミッションはありません")
        }
        rows.notifyDataSetChanged()
    }

    fun dismiss() {
        val view = panel ?: return
        root.removeOnLayoutChangeListener(resize)
        root.removeView(view)
        panel = null
        data = null
        active = 0
        picked = false
        rows.items = emptyList()
        list.adapter = null
    }

    private inner class Rows : BaseAdapter() {
        var items = emptyList<QuestTracker.Item>()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id.toLong()
        override fun hasStableIds() = true
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val card = convertView as? Card ?: Card()
            card.bind(items[position])
            return card
        }
    }

    private inner class Card : LinearLayout(activity) {
        private val description = text(12.5f)
        private val badge = text(11.5f)
        private val reward = text(11.5f).apply { setTextColor(Color.rgb(252, 211, 77)) }
        private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)

        init {
            orientation = VERTICAL
            background = surface(R.color.btn_surface, 8)
            setPadding(dp(10), dp(9), dp(10), dp(6))
            val top = LinearLayout(activity)
            top.addView(description, LayoutParams(0, -2, 1f))
            top.addView(badge, LayoutParams(-2, -2).apply { marginStart = dp(8) })
            addView(top, -1, -2)
            addView(reward, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            addView(progress, LayoutParams(-1, dp(10)).apply { topMargin = dp(4) })
        }

        fun bind(item: QuestTracker.Item) {
            description.text = if (active == 3) "[${item.catLabel}] ${item.desc}" else item.desc
            badge.text = if (item.claimable) label("可领取", "受取可能") else "${item.cur} / ${item.target}"
            val green = Color.rgb(118, 230, 178)
            badge.setTextColor(if (item.claimable) green else activity.getColor(R.color.text_primary))
            reward.visibility = if (item.rewards.isEmpty()) GONE else VISIBLE
            reward.text = item.rewards.joinToString("、") { "${it.name} ×${it.count}" }
            progress.progressTintList = ColorStateList.valueOf(if (item.claimable) green else activity.getColor(R.color.accent_blue_light))
            progress.max = item.target.coerceAtLeast(1)
            progress.progress = if (item.claimable) progress.max else item.cur
        }
    }
}
