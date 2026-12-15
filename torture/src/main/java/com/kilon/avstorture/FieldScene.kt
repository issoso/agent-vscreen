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
