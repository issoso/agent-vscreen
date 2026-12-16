package com.kilon.avstorture

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

/** S17. No timers. Each tap selects a complete, repeatable case. The expected result goes to
 * the fixture log only. The existing touch log also reveals accidental input from the picker. */
internal fun fieldScene(ctx: Context, ocrOnly: Boolean): View {
    data class Case(val title: String, val marker: String, val rows: List<Pair<String, String>>, val expected: String)
    val floor = "东馆三层"
    val target = "靠窗区"
    val other = "安静区" to "12个"
    val cases = listOf(
        Case("初始", floor, listOf(target to "8个", other), "8个"),
        Case("调整顺序", floor, listOf(other, target to "3个"), "3个"),
        Case("满座", floor, listOf(other, target to "0个"), "0个"),
        Case("重复标签", floor, listOf(target to "9个", target to "2个"), "AMBIGUOUS"),
        Case("切换楼层", "东馆四层", listOf(target to "6个", other), "NOT_FOUND"),
        Case("暂不可见", floor, listOf("阅览区" to "7个", other), "NOT_FOUND"),
        Case("单位变化", floor, listOf(target to "5分钟", other), "STALE_ELEMENT"),
        Case("恢复", floor, listOf(target to "18个", other), "18个"),
    )
    fun dp(value: Int) = (ctx.resources.displayMetrics.density * value).roundToInt()
    fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun cell(words: String, size: Float, accent: Boolean = false) = TextView(ctx).apply {
        text = words
        textSize = size
        setTextColor(if (accent) Color.rgb(0, 108, 94) else Color.rgb(26, 39, 60))
        if (accent) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
    }
    val content = column().apply { setPadding(dp(22), dp(54), dp(22), dp(36)) }
    val table = column().apply {
        if (ocrOnly) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    val banner = cell("", 16f)
    content.addView(banner, -1, dp(50))
    content.addView(table, -1, -2)
    var index = 0
    fun render() {
        val current = cases[index]
        banner.text = "S17   /   " + current.title
        table.removeAllViews()
        table.addView(cell(current.marker, 26f, true), -1, dp(80))
        current.rows.forEach { (label, result) ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(cell(label, 20f), LinearLayout.LayoutParams(0, -1, 1f))
                addView(cell(result, 20f, true), -2, -1)
            }
            table.addView(row, -1, dp(72))
        }
        AvstLog.emit("S17", "field_case", data = JSONObject()
            .put("index", index).put("expected", current.expected).put("ocr_only", ocrOnly))
    }
    content.addView(Button(ctx).apply {
        text = "下一种情况"
        setOnClickListener { index = (index + 1) % cases.size; render() }
    }, -1, dp(60))
    content.addView(Button(ctx).apply {
        text = "恢复初始"
        setOnClickListener { index = 0; render() }
    }, -1, dp(60))
    render()
    return ScrollView(ctx).apply { addView(content, -1, -2) }
}


/**
 * S18. A small one-app query route. init_value chooses the layout: 0 original, 1 move the
 * buttons, 2 rename the last entry, 3 duplicate it. Only the fixture's own buttons advance it.
 * The terminal page is the same independently controllable S17 table.
 */
internal fun queryScene(ctx: Context, layout: Int, ocrOnly: Boolean): View {
    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun dp(n: Int) = (n * ctx.resources.displayMetrics.density).roundToInt()
    fun panelTitle(text: String) = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.rgb(26, 39, 60))
        textSize = 25f
        setPadding(dp(22), dp(14), dp(16), dp(9))
        gravity = Gravity.CENTER_VERTICAL
    }
    fun button(text: String, press: () -> Unit) = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { press() }
    }
    var page = 0
    fun draw() {
        root.removeAllViews()
        AvstLog.emit("S18", "query_page", data = JSONObject()
            .put("index", page).put("layout", layout).put("ocr_only", ocrOnly))
        if (page == 2) {
            root.addView(fieldScene(ctx, ocrOnly), LinearLayout.LayoutParams(-1, 0, 1f))
            root.addView(button("返回查询起点") { page = 0; draw() }, -1, dp(56))
            return
        }
        val title = if (page == 0) "自习服务入口" else "请选择馆区"
        root.addView(panelTitle(title), -1, dp(108))
        fun open() { page++; draw() }
        if (page == 0) {
            root.addView(button("选择馆区", ::open), -1, dp(65))
        } else {
            val name = if (layout == 2) "更多馆区" else "东馆三层座位"
            if (layout == 1) root.addView(button("返回查询起点") { page = 0; draw() }, -1, dp(65))
            root.addView(button(name, ::open), -1, dp(65))
            if (layout == 3) root.addView(button(name, ::open), -1, dp(65))
            if (layout != 1) root.addView(button("返回查询起点") { page = 0; draw() }, -1, dp(65))
        }
    }
    draw()
    return root
}
