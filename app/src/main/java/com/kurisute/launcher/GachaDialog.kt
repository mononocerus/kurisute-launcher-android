package com.kurisute.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.kurisute.launcher.auto.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun MainActivity.showGachaDialog(catalog: GachaCatalog, chinese: Boolean) {
    val ctx = this
    val banners = catalog.available(System.currentTimeMillis())
    if (banners.isEmpty()) {
        Toast.makeText(ctx, "尚未读取卡池，请进入游戏招募界面后重试", Toast.LENGTH_LONG).show()
        return
    }
    fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()
    fun number(v: Double) = String.format(Locale.ROOT, "%.2f", v)
    fun pct(v: Double) = number(v * 100) + "%"
    fun title(b: Banner): String {
        val name = if (b.permanent) "常驻招募" else if (chinese) b.zh else b.ja.ifBlank { b.zh }
        val kind = when { b.ticket -> "招募券"; b.paid -> "有偿"; else -> "普通" }
        return "$name · $kind"
    }
    fun Featured.label() = if (chinese) this.zh else ja
    fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val root = column().apply {
        setBackgroundColor(Color.rgb(13, 22, 37))
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }
    val wallet = catalog.wallet
    val scroll = ScrollView(ctx)
    val content = column()
    scroll.addView(content)
    fun card(): TextView = TextView(ctx).apply {
        setTextColor(Color.rgb(224, 234, 249))
        textSize = 13f
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(Color.rgb(27, 41, 63))
        }
        content.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }
    val picker = Spinner(ctx)
    picker.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, banners.map(::title))
    root.addView(picker)
    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    fun render(b: Banner) {
        content.removeAllViews()
        scroll.scrollTo(0, 0)
        val unit = if (b.ticket) "券" else if (b.paid) "付费钻" else "钻"
        val tag = when { b.permanent -> "常驻"; b.joinsStandard -> "90 天后进常驻"; else -> "限定" }
        val end = b.end?.let { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it)) }
        val funds = b.budget(wallet)
        val n = b.pulls(funds)
        val top = b.ups.filter { it.rarity == 3 }
        card().text = buildString {
            append(tag)
            if (end != null) append("   ·   截止 $end（本地）")
            appendLine("   ·   单抽 ${b.one} / 十连 ${b.ten} $unit")
            appendLine("★3 ${pct(b.three)}    ★2 ${pct(b.two)}    ★1 ${pct(1 - b.three - b.two)}")
            if (wallet == null) append("钻石未同步，请登录后重新打开")
            else append("总钻 ${wallet.total}    免费 ${wallet.free}    付费 ${wallet.paid}")
            if (b.ticket) append("\n券库存未同步，仅使用模拟券")
            else append("\n按当前余额约可抽 $n 次，按十连估算，未计限次")
        }
        card().text = buildString {
            appendLine("概率与期望   ·   任意 ★3 平均 ${number(1 / b.three)} 抽")
            for (u in b.ups) {
                val job = u.job?.let { GameStateTracker.getJobLabel(it, chinese) }.orEmpty()
                appendLine("★${u.rarity} UP  ${u.label()}  $job  ${pct(u.rate)}")
            }
            if (top.isNotEmpty()) {
                appendLine("假设每 150 抽可换 1 名 UP，需 ${b.ten * 15} $unit，以游戏规则为准")
                for (u in top) {
                    appendLine("${u.label()}   自抽期望 ${number(1 / u.rate)} 抽，含兑换 ${number(b.chance(u.rate, 150) / u.rate)} 抽")
                    appendLine("150 抽自然获得 ${pct(b.chance(u.rate, 150))}" +
                        if (n > 0) "   ·   当前预算 ${pct(b.chance(u.rate, n))}" else "")
                }
                if (top.size == 2) {
                    val a = top[0].rate
                    val c = top[1].rate
                    appendLine("双 UP 集齐期望   自抽 ${number(1/a + 1/c - 1/(a+c))} 抽，含兑换 ${number(b.expectedBoth(a,c))} 抽")
                    appendLine("150 抽集齐   自抽 ${pct(b.both(a,c,150,false))}，含兑换 ${pct(b.both(a,c,150,true))}")
                    if (n > 0) appendLine("当前预算自然集齐 ${pct(b.both(a,c,n.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),false))}")
                }
            }
            append("模拟抽卡仅在本地运行，不会消耗游戏资源。")
        }
        var sim = PullSimulator(b, wallet)
        val stats = card().apply { setTextColor(Color.rgb(128, 224, 205)) }
        val actions = LinearLayout(ctx)
        content.addView(HorizontalScrollView(ctx).apply { addView(actions) })
        val result = card()
        fun refresh(rolls: List<String> = emptyList()) {
            stats.text = "模拟余额 ${sim.balance} $unit   ·   花费 ${sim.spent}   ·   ${sim.pulls} 抽   ·   ★3 × ${sim.threes}" +
                (if (top.isEmpty()) "" else "\n可兑换 ${sim.pulls / 150} 次，进度 ${sim.pulls % 150}/150") +
                b.ups.joinToString("") { "\n${it.label()} × ${sim.hits[it.id] ?: 0}" }
            result.visibility = if (rolls.isEmpty()) View.GONE else View.VISIBLE
            result.text = rolls.joinToString("  ") { id -> b.ups.find { it.id == id }?.let { "UP·${it.label()}" } ?: id }
        }
        fun action(label: String, block: () -> Unit) {
            actions.addView(Button(ctx).apply {
                text = label
                textSize = 12f
                minWidth = dp(56)
                setOnClickListener { block() }
            })
        }
        for (count in listOf(1, 10, 150)) action("${count}抽") {
            val rolls = sim.draw(count)
            if (rolls.isEmpty()) Toast.makeText(ctx, "模拟余额不足，可添加模拟资源", Toast.LENGTH_SHORT).show()
            else refresh(rolls)
        }
        val extra = if (b.ticket) 150L else 45000L
        action("+$extra 模拟$unit") { sim.balance += extra; refresh() }
        action("重置") { sim = PullSimulator(b, wallet); refresh() }
        refresh()
    }
    picker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = render(banners[position])
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
    val dialog = AlertDialog.Builder(ctx).setView(root).setPositiveButton("关闭", null).show()
    dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt().coerceAtMost(dp(780)),
        (resources.displayMetrics.heightPixels * 0.94).toInt())
}
