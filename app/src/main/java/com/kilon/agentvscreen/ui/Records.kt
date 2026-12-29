package com.kilon.agentvscreen.ui

import com.kilon.agentvscreen.S
import top.yukonga.miuix.kmp.basic.SmallTitle
import androidx.compose.ui.Alignment

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn

import androidx.compose.foundation.layout.size

import androidx.compose.foundation.shape.CircleShape

import androidx.compose.material.icons.outlined.History

import androidx.compose.material.icons.outlined.QuestionAnswer

import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.kilon.agentvscreen.core.TaskLog
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.Icon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.ReportProblem
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.ui.graphics.vector.ImageVector
import com.kilon.agentvscreen.host.DiagTriage
import com.kilon.agentvscreen.host.Feedback
import com.kilon.agentvscreen.host.FeedbackTopic
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.core.VScreenRules
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.Audit
import com.kilon.agentvscreen.host.DiagReport
import com.kilon.agentvscreen.host.DiagRequest
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Copy
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Import
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * 1.4.0-beta3 记录 = a timeline (rainbow approved the prototype). beta2 listed four boxes of settings-like rows. Now it
 * reads like a diary: day by day, each task an agent did as a card with its frames, the questions the user answered
 * between them. Chips on top narrow it to tasks, questions, plans (bookings and watches) or lessons. The raw command
 * log moved to Settings › 关于与诊断.
 */

private enum class Filter { ALL, TASKS, ASKS, LESSONS, PLANS }

private sealed class Line(val at: Long) {
    data class T(val t: TaskLog.Card) : Line(t.start)
    data class A(val time: Long, val what: String, val answer: String, val session: String, val occurrence: Int) : Line(time)
}

private fun recordAnswers(): List<Line.A> {
    val occurrences = HashMap<Long, Int>()
    return Audit.tail(400).mapNotNull { row ->
        if (row.optString("kind") != "consent") return@mapNotNull null
        val answer = row.optString("answer")
        if (answerWord(answer) == null) return@mapNotNull null
        val key = Line.A(row.optLong("at"), row.optString("what"), answer, row.optString("session"), 0)
        val occurrence = occurrences[key.at] ?: 0
        occurrences[key.at] = occurrence + 1
        key.copy(occurrence = occurrence)
    }
}

private val dayFmt = SimpleDateFormat("M月d日", Locale.ROOT)

private fun dayOf(at: Long): String {
    val c = java.util.Calendar.getInstance()
    fun key(t: Long) = c.apply { timeInMillis = t }.let { it.get(java.util.Calendar.YEAR) * 400 + it.get(java.util.Calendar.DAY_OF_YEAR) }
    val now = System.currentTimeMillis()
    return when (key(at)) {
        key(now) -> tr(S.records_today)
        key(now - 86_400_000L) -> tr(S.records_yesterday)
        else -> if (!com.kilon.agentvscreen.I18n.en) dayFmt.format(Date(at)) else SimpleDateFormat("MMM d", Locale.ENGLISH).format(Date(at))
    }
}

/** 1.4.0-beta11: whose records the tab shows; an agent's page opens the tab on that agent's records. */
object RecordsWho { var value by androidx.compose.runtime.mutableStateOf<String?>(null) }

@Composable
fun RecordsTab(bottom: Dp) {
    val app = LocalApp.current
    val nav = LocalNav.current
    var filter by remember { mutableStateOf(Filter.ALL) }
    // 1.4.0-beta7: whose records (null = every agent); shown once more than one agent left any.
    var who by RecordsWho::value
    var tasks by remember { mutableStateOf(emptyList<Line.T>()) }
    var asks by remember { mutableStateOf(emptyList<Line.A>()) }
    ObserveUiUpdates(sources = listOf(TaskLog.revision)) {
        tasks = withContext(Dispatchers.IO) { TaskLog.cards(60).map { Line.T(it) } }
    }
    ObserveUiUpdates(sources = listOf(Audit.revision), fallbackMs = null) {
        asks = withContext(Dispatchers.IO) { recordAnswers() }
        // Conflate bursts of writes, including non-consent commands that can shift the 400-row window.
        // This is backpressure after a read, not a periodic refresh of a quiet log.
        delay(4_000)
    }
    var day by remember { mutableStateOf(java.time.LocalDate.now()) }
    ObserveUiUpdates { day = java.time.LocalDate.now() }
    val lines = remember(tasks, asks) { (tasks + asks).sortedByDescending { it.at } }
    fun agentOf(l: Line) = com.kilon.agentvscreen.api.Agents.ofSession(when (l) { is Line.T -> l.t.session; is Line.A -> l.session })
    val whoList = lines.map(::agentOf).distinct()
    var picking by remember { mutableStateOf(false) }
    // 1.4.0-beta9 (rainbow: the page was flat, two rows of chips stacked): one row of kinds; whose records is a
    // choice in the top bar, shown only when more than one agent left any.
    // 2.0.0-beta9 (feedback 6): the records are a lazy list (each task card, question and day header is its own item).
    val shown = remember(lines, filter, who) {
        lines.filter { (filter == Filter.ALL || (filter == Filter.TASKS && it is Line.T) || (filter == Filter.ASKS && it is Line.A)) && (who == null || agentOf(it) == who) }
    }
    val now = remember(shown) { shown.filter { it is Line.T && it.t.running } }
    val past = remember(shown, now) { (shown - now.toSet()) }
    val pastRows = remember(past, day) {
        val rows = ArrayList<Any>(past.size + 8)
        var label = ""
        past.forEach { l -> val header = dayOf(l.at); if (header != label) { label = header; rows += header }; rows += l }
        rows
    }
    // Whose records: at the end of the first heading, where it scrolls away with the list and leaves the page's title
    // in the middle like every other page's.
    val whose: (@Composable () -> Unit)? = if (whoList.size < 2) null else { {
        val tint = if (who != null) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
        Row(Modifier.padding(end = Edge.text - 8.dp).clip(RoundedCornerShape(50)).clickable { picking = true }.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(who?.let { com.kilon.agentvscreen.api.Agents.name(it) } ?: tr(S.records_every_agent), fontSize = 13.sp, color = tint, maxLines = 1, softWrap = false,
                modifier = Modifier.widthIn(max = 200.dp).scrollIfLong())
            Icon(androidx.compose.material.icons.Icons.Outlined.ArrowDropDown, null, tint = tint, modifier = Modifier.size(20.dp))
        }
    } }
    MiuixLazyPage(
        tr(S.app_records),
        back = false,
        bottom = bottom,
        floatingActionButton = {
            if (filter == Filter.LESSONS) {
                KeptImportFab(
                    modifier = Modifier.padding(end = 6.dp, bottom = bottom),
                    onClick = { nav.go(Route.KeptShare) },
                )
            }
        },
    ) {
        item(key = "chips") {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Edge.text, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(Filter.ALL to tr(S.records_all), Filter.TASKS to tr(S.records_tasks), Filter.ASKS to tr(S.records_questions),
                    Filter.LESSONS to tr(S.records_routines), Filter.PLANS to tr(S.records_schedules_and_watches)).forEach { (f, label) ->
                    FilterChip(label, filter == f) { filter = f }
                }
            }
        }
        when (filter) {
            Filter.PLANS -> item(key = "plans") { Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { Plans() } }
            Filter.LESSONS -> item(key = "lessons") { Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { LessonsList(app.tick) } }
            else -> {
                if (shown.isEmpty() && whose != null) item(key = "whose") { Heading("", whose) }
                if (shown.isEmpty()) item(key = "empty") {
                    Column(Modifier.padding(horizontal = 12.dp)) {
                        if (filter == Filter.ASKS) EmptyState(androidx.compose.material.icons.Icons.Outlined.QuestionAnswer, tr(S.records_no_questions_yet),
                            tr(S.records_when_an_agent_needs_input))
                        else EmptyState(androidx.compose.material.icons.Icons.Outlined.History, tr(S.records_no_tasks_yet),
                            tr(S.records_what_an_agent_did_on))
                    }
                }
                if (now.isNotEmpty()) {
                    item(key = "now") { Heading(tr(S.records_under_way), whose) }
                    items(now.size, key = { i -> "now:" + lineKey(now[i]) }) { i -> val l = now[i] as Line.T
                        Box(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) { TaskCard(l.t) { nav.go(Route.Task(l.t.id)) } } }
                }
                // Day headers are their own items: computed once per list, not while composing.
                val rows = pastRows
                items(rows.size, key = { i -> rows[i].let { r -> if (r is String) "day:$r" else lineKey(r as Line) } }) { i ->
                    when (val r = rows[i]) {
                        is String -> Heading(r, whose.takeIf { i == 0 && now.isEmpty() })
                        is Line.T -> Box(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) { TaskCard(r.t) { nav.go(Route.Task(r.t.id)) } }
                        is Line.A -> Box(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) {
                            val a = r.answer
                            TimelineNote(hhmm(r.at) + " · " + r.what.substringBefore(" — ").take(40) + " → " + answerWord(a),
                                if (a == "allowed" || a.startsWith("allowed") || a.startsWith("answered") || a == "covered") Palette.takeover else Palette.stopped)
                        }
                    }
                }
            }
        }
    }
    if (picking) GlassDialog(onDismissRequest = { picking = false }, title = { Text(tr(S.records_whose_records)) }, text = {
        androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items((listOf<String?>(null) + whoList).size) { i -> val id = (listOf<String?>(null) + whoList)[i]
                Text((if (who == id) "✓  " else "    ") + (id?.let { com.kilon.agentvscreen.api.Agents.name(it) } ?: tr(S.records_every_agent)), fontSize = 15.sp,
                    color = if (who == id) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { who = id; picking = false }.padding(vertical = 10.dp))
            }
        }
    }, confirmButton = {}, dismissButton = {})
}

/** A heading of the list, with a control at its end when it is the first one. */
@Composable
private fun Heading(text: String, end: (@Composable () -> Unit)?) {
    if (end == null) SmallTitle(text)
    else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { SmallTitle(text, Modifier.weight(1f)); end() }
}

private fun lineKey(l: Line): String = when (l) { is Line.T -> "t:" + l.t.id; is Line.A -> "a:" + l.at + ":" + l.occurrence }

/** What the user did with a question, in their words; null for answers the app gave itself (pre-authorized, automatic). */
private fun answerWord(a: String): String? = when {
    a == "allowed" || a.startsWith("allowed (") -> tr(S.records_you_allowed)
    a == "covered" -> tr(S.records_allowed_by_an_earlier_permission)
    a == "not allowed" -> tr(S.records_not_allowed_by_your_rules)
    a == "denied" -> tr(S.records_you_refused)
    a.startsWith("answered") -> tr(S.records_you_answered)
    a == "declined" -> tr(S.records_you_declined)
    a == "feedback" -> tr(S.records_you_said_something)
    a.startsWith("ended") -> tr(S.records_not_answered_in_time)
    else -> null
}

@Composable
private fun FilterChip(label: String, on: Boolean, onClick: () -> Unit) {
    val c = MiuixTheme.colorScheme
    Text(label, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) c.onPrimary else c.onSurface,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) c.primary else c.surfaceContainer).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp))
}

/**
 * 1.4.0-beta4: an empty list is a small centred card (an icon in a soft circle, what will be here, how it gets here)
 * instead of a bare line printed under the filter chips; it never names a command.
 */
@Composable
internal fun EmptyState(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String) {
    val c = MiuixTheme.colorScheme
    Card(Modifier.fillMaxWidth().padding(top = 8.dp), insideMargin = PaddingValues(horizontal = 24.dp, vertical = 36.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(64.dp).clip(CircleShape).background(c.primary.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = c.primary, modifier = Modifier.size(28.dp))
            }
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text(sub, fontSize = 13.sp, lineHeight = 19.sp, color = c.onSurfaceVariantSummary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

/** Bookings (alarm-like cards) and watches (running first). */
@Composable
private fun Plans() {
    val app = LocalApp.current
    val tokens by com.kilon.agentvscreen.api.Tokens.list.collectAsState()
    val watches by VScreenRules.cards.collectWhileVisible()
    SchedulesCards(app.tick, showEmpty = watches.isEmpty())
    if (watches.isNotEmpty()) Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
        watches.forEach { l ->
            val running = !l.stopped
            val who = if (tokens.size > 1) " · " + com.kilon.agentvscreen.api.Agents.name(l.spec.agentId) else ""
            var details by remember(l.spec) { mutableStateOf(false) }
            val status = watchSummary(l)
            BasicComponent(
                title = tr(S.records_watch) + l.spec.name + who,
                startAction = { SettingsIconBadge(Icons.Outlined.Visibility) },
                summary = if (details) l.spec.describe() + " · " + status else null,
                onClick = { details = !details },
                endActions = {
                    Box(Modifier.widthIn(max = 120.dp)) {
                        Value(status, if (running) Palette.takeover else MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                    LinkButton(onClick = { if (running) VScreenRules.stop(l.spec.agentId, l.spec.name) else VScreenRules.clearEnded(l.spec.agentId, l.spec.name) }) {
                        Text(if (running) tr(S.connect_stop) else tr(S.records_clear))
                    }
                },
            )
        }
    }
}

@Composable
private fun watchSummary(watch: VScreenRules.Card): String {
    if (watch.stopped) return watch.endReason ?: tr(S.records_ended)
    var minutes by remember(watch.spec) { mutableStateOf(watch.remainingMinutes()) }
    // Only a displayed countdown needs a clock; unchanged minutes do not invalidate the summary.
    ObserveUiUpdates(watch.spec, fallbackMs = 4_000L) { minutes = watch.remainingMinutes() }
    return watch.status + tr(S.records_min_left, minutes)
}

private val logTime = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT)

private fun logWhat(o: JSONObject): String = when (o.optString("kind")) {
    "command" -> o.optString("cmd")
    "consent" -> tr(S.records_confirm) + o.optString("what")
    else -> (o.optString("what") + " " + o.optString("detail")).trim()
}

private fun logMeta(o: JSONObject): String = logTime.format(Date(o.optLong("at"))) + " · " + o.optString("token", "-") +
    (o.optString("peer").takeIf { it.isNotEmpty() && it != "null" }?.let { " @ $it" } ?: "") +
    when (o.optString("kind")) {
        "command" -> " · ${o.optString("code")} · ${o.optLong("ms")} ms"
        "consent" -> " · ${o.optString("answer")}"
        else -> ""
    }

private fun logLine(o: JSONObject) = logMeta(o) + " · " + logWhat(o)

@Composable
private fun LogRow(o: JSONObject) = BasicComponent(title = logWhat(o).take(120), summary = logMeta(o))

/** Every booking, each with its editor (time, repeat, length), like an alarm list. */
@Composable
fun SchedulesPage() {
    val app = LocalApp.current
    MiuixPage(tr(S.records_schedules)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { SchedulesCards(app.tick) }
    }
}

/** Every saved lesson: search, open to see its steps, select several to delete. */
@Composable
fun LessonsPage() {
    val app = LocalApp.current
    val nav = LocalNav.current
    MiuixPage(
        tr(S.records_routines),
        floatingActionButton = { KeptImportFab(onClick = { nav.go(Route.KeptShare) }) },
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { LessonsList(app.tick) }
    }
}

/** Floating circular Miuix button for importing/exporting routines and notes (sits cleanly above the floating nav bar). */
@Composable
private fun KeptImportFab(modifier: Modifier = Modifier, onClick: () -> Unit) {
    FloatingActionButton(
        onClick = onClick,
        modifier = modifier,
        containerColor = MiuixTheme.colorScheme.primary,
        shadowElevation = 6.dp,
    ) {
        Icon(
            MiuixIcons.Import,
            contentDescription = tr(S.kept_share_title),
            tint = MiuixTheme.colorScheme.onPrimary,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** The recent activity log; copy and clear are in the top bar. */
@Composable
fun LogPage() {
    val host = LocalHost.current
    var n by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var askClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(n) { rows = withContext(Dispatchers.IO) { Audit.tail(200) } }
    MiuixLazyPage(tr(S.records_activity_log), actions = {
        IconButton(onClick = { n++ }) { Icon(MiuixIcons.Refresh, tr(S.records_refresh)) }
        IconButton(onClick = { host.copy(tr(S.records_activity_log), rows.joinToString("\n") { logLine(it) }) }) { Icon(MiuixIcons.Copy, tr(S.connect_copy)) }
        IconButton(onClick = { askClear = true }, modifier = Modifier.padding(end = 12.dp)) { Icon(MiuixIcons.Delete, tr(S.automation_clear)) }
    }) {
        // 2.0.0-beta9 (feedback 6): lazy rows.
        if (rows.isEmpty()) item(key = "none") { Group { BasicComponent(title = tr(S.records_nothing_recorded_yet)) } }
        else cardItems(null, rows.mapIndexed { i, o -> i to o }, key = { it.first }) { LogRow(it.second) }
        item(key = "foot") {
            Text(tr(S.records_who_token_device_when_what),
                fontSize = 12.sp, color = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        }
    }
    if (askClear) GlassDialog(
        onDismissRequest = { askClear = false },
        title = { DialogTitle(tr(S.records_clear_the_activity_log)) },
        text = { Text(tr(S.records_this_cannot_be_undone)) },
        confirmButton = { LinkButton(onClick = {
            askClear = false
            scope.launch { withContext(Dispatchers.IO) { Audit.clear() }; n++ }
        }) { Text(tr(S.automation_clear), color = Palette.stopped) } },
        dismissButton = { LinkButton(onClick = { askClear = false }) { Text(tr(S.app_picker_cancel)) } },
    )
}

/** Diagnostics & feedback hub: guided issue reporting with local auto-triage, plus developer diagnostic tools. */
@Composable
fun DiagPage() {
    val host = LocalHost.current
    val nav = LocalNav.current
    val app = LocalApp.current
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var collecting by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf("") }
    var ocrResult by remember { mutableStateOf<String?>(null) }
    var testingOcr by remember { mutableStateOf(false) }

    LaunchedEffect(open) {
        if (!open) log = ""
        else AppLogger.revision.collect {
            log = withContext(Dispatchers.IO) { AppLogger.tail(80) }
            delay(750)
        }
    }

    fun collectReport(request: DiagRequest = DiagRequest(), deliver: (DiagReport) -> Unit) {
        if (collecting) return
        collecting = true
        val items = app.items
        scope.launch {
            try {
                deliver(withContext(Dispatchers.IO) { host.diagnostics(items, request) })
            } finally {
                collecting = false
            }
        }
    }

    fun runOcrTest() {
        if (collecting) return
        collecting = true
        testingOcr = true
        ocrResult = null
        scope.launch {
            try {
                ocrResult = withContext(Dispatchers.IO) {
                    try {
                        com.kilon.agentvscreen.core.VScreenOcr.selfTest(ctx)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        tr(S.records_ocr_test_unavailable)
                    }
                }.let { if (it == "THERMAL_LIMIT") tr(S.records_ocr_test_thermal) else it }
            } finally {
                testingOcr = false
                collecting = false
            }
        }
    }

    fun collectDiagnostics(deliver: (String) -> Unit) = collectReport { deliver(it.full) }
    fun redacted(report: String) = Feedback.redact(report, Feedback.userHosts())

    MiuixPage(tr(S.records_diagnostics_and_feedback)) {
        Group(tr(S.records_report_a_problem)) {
            ArrowPreference(
                title = tr(S.records_report_on_github),
                startAction = { SettingsIconBadge(Icons.Outlined.BugReport) },
                onClick = { nav.go(Route.Feedback) },
            )
            Feedback.EMAIL?.let { mail ->
                ArrowPreference(
                    title = tr(S.records_report_by_email),
                    summary = tr(S.records_the_body_is_the_full),
                    startAction = { SettingsIconBadge(Icons.Outlined.Email) },
                    onClick = {
                        collectDiagnostics { report ->
                            runCatching {
                                ctx.startActivity(
                                    android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:"))
                                        .putExtra(android.content.Intent.EXTRA_EMAIL, arrayOf(mail))
                                        .putExtra(android.content.Intent.EXTRA_SUBJECT, "Agent-VScreen ${com.kilon.agentvscreen.BuildConfig.VERSION_NAME} " + tr(S.records_feedback))
                                        .putExtra(android.content.Intent.EXTRA_TEXT, redacted(report))
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }
                    },
                )
            }
        }
        Group(tr(S.feedback_diag_tools_section)) {
            ArrowPreference(
                title = tr(S.records_copy_diagnostics),
                startAction = { SettingsIconBadge(Icons.Outlined.ContentCopy) },
                onClick = { collectDiagnostics { host.copy(tr(S.records_diagnostics), redacted(it)) } },
            )
            ArrowPreference(
                title = tr(S.records_share_diagnostics),
                startAction = { SettingsIconBadge(Icons.Outlined.Share) },
                onClick = {
                    collectDiagnostics { report ->
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent.createChooser(
                                    android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(android.content.Intent.EXTRA_SUBJECT, tr(S.records_agent_vscreen_diagnostics))
                                        .putExtra(android.content.Intent.EXTRA_TEXT, redacted(report)),
                                    tr(S.records_send_diagnostics),
                                ),
                            )
                        }
                    }
                },
            )
            ArrowPreference(
                title = tr(S.records_run_ocr_test),
                summary = if (testingOcr) tr(S.records_ocr_test_running) else null,
                startAction = { SettingsIconBadge(Icons.Outlined.DocumentScanner) },
                onClick = { runOcrTest() },
            )
            ocrResult?.let { report -> SelectionContainer { Text(report, modifier = Modifier.padding(12.dp)) } }
            SwitchPreference(
                checked = open,
                onCheckedChange = { open = it },
                title = tr(S.records_show_the_recent_log),
                startAction = { SettingsIconBadge(Icons.Outlined.Terminal) },
            )
        }
        if (open) Group(padded = true) {
            SelectionContainer {
                Text(log, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private data class TopicChoice(
    val topic: FeedbackTopic,
    val labelKey: Int,
    val icon: ImageVector,
    val quickChips: List<Int>,
)

/**
 * Structured pure-Miuix guided feedback page:
 *  - Runs passive local auto-diagnosis ([DiagTriage]) up front so known OEM/setup faults (e.g. Issue #146 Xiaomi
 *    Shizuku UserService timeout) surface an instant fix before the user opens a blank GitHub issue.
 *  - Collects topic, symptom summary (with 1-tap chips), target app/mode, reproduction steps (soft minimum gate),
 *    and frequency in-app so every GitHub issue arrives complete and actionable.
 *  - Lets users inspect the exact redacted diagnostics preview before opening GitHub.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeedbackPage() {
    val host = LocalHost.current
    val nav = LocalNav.current
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = MiuixTheme.colorScheme

    val topics = remember {
        listOf(
            TopicChoice(
                FeedbackTopic.ACTION, S.records_feedback_topic_action, Icons.Outlined.TouchApp,
                listOf(S.feedback_chip_cant_tap, S.feedback_chip_blank_screen, S.feedback_chip_ocr_wrong, S.feedback_chip_input_fail),
            ),
            TopicChoice(
                FeedbackTopic.CONNECT, S.records_feedback_topic_connect, Icons.Outlined.LinkOff,
                listOf(S.feedback_chip_shizuku_fail, S.feedback_chip_wake_fail, S.feedback_chip_remote_fail),
            ),
            TopicChoice(
                FeedbackTopic.CRASH, S.records_feedback_topic_crash, Icons.Outlined.ReportProblem,
                listOf(S.feedback_chip_recents_crash, S.feedback_chip_open_crash, S.feedback_chip_bg_stop),
            ),
            TopicChoice(
                FeedbackTopic.POWER, S.records_feedback_topic_power, Icons.Outlined.BatteryAlert,
                listOf(S.feedback_chip_heat_high, S.feedback_chip_battery_drain),
            ),
            TopicChoice(
                FeedbackTopic.OTHER, S.records_feedback_topic_other, Icons.Outlined.HelpOutline,
                emptyList(),
            ),
        )
    }

    var selectedTopic by remember { mutableStateOf(FeedbackTopic.ACTION) }
    var oneLine by remember { mutableStateOf("") }
    var scene by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf("") }
    var freq by remember { mutableStateOf(Feedback.ReproFrequency.ALWAYS) }
    var triedSubmit by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }

    var findings by remember { mutableStateOf<List<DiagTriage.Finding>>(emptyList()) }
    var previewReport by remember { mutableStateOf<DiagReport?>(null) }

    LaunchedEffect(selectedTopic, app.items) {
        findings = withContext(Dispatchers.IO) {
            com.kilon.agentvscreen.cmd.Diag.triage(ctx, selectedTopic)
        }
        if (showPreview) {
            previewReport = withContext(Dispatchers.IO) {
                host.diagnostics(app.items, DiagRequest(topic = selectedTopic))
            }
        }
    }
    LaunchedEffect(showPreview, selectedTopic) {
        if (showPreview) {
            previewReport = withContext(Dispatchers.IO) {
                host.diagnostics(app.items, DiagRequest(topic = selectedTopic))
            }
        }
    }

    val activeTopicChoice = topics.first { it.topic == selectedTopic }
    val stepsOk = Feedback.isStepsSufficient(steps)
    val canSubmit = !submitting && oneLine.isNotBlank() && stepsOk

    fun freqLabel(f: Feedback.ReproFrequency): String = when (f) {
        Feedback.ReproFrequency.ALWAYS -> tr(S.feedback_freq_always)
        Feedback.ReproFrequency.SOMETIMES -> tr(S.feedback_freq_sometimes)
        Feedback.ReproFrequency.ONCE -> tr(S.feedback_freq_once)
    }

    fun submit() {
        triedSubmit = true
        if (!canSubmit) return
        submitting = true
        val topic = selectedTopic
        val topicLabel = tr(activeTopicChoice.labelKey)
        val items = app.items
        val fLabel = freqLabel(freq)
        val triageText = DiagTriage.formatBrief(findings)
        scope.launch {
            try {
                val report = withContext(Dispatchers.IO) { host.diagnostics(items, DiagRequest(topic = topic)) }
                val hosts = Feedback.userHosts()
                val fullRedacted = Feedback.redact(report.full, hosts)
                val summaryRedacted = Feedback.redact(report.summary(topic), hosts)
                host.copy(tr(S.records_diagnostics), fullRedacted)
                val draft = Feedback.StructuredDraft(
                    topic = topic,
                    topicLabel = topicLabel,
                    oneLine = oneLine,
                    steps = steps,
                    frequencyLabel = fLabel,
                    scene = scene,
                    triageSummary = triageText,
                )
                val intro = Feedback.formatIssueIntro(
                    draft = draft,
                    unspecifiedScene = tr(S.feedback_scene_unspecified),
                    triageSection = { t -> tr(S.feedback_issue_triage_header, t) },
                    bodyTemplate = { ol, tl, sc, fr, st, trb ->
                        tr(S.records_feedback_issue_body, ol, tl, sc, fr, st, trb)
                    },
                )
                val url = Feedback.issueUrl(
                    title = Feedback.issueTitle(com.kilon.agentvscreen.BuildConfig.VERSION_NAME, topicLabel, oneLine),
                    intro = intro,
                    summary = summaryRedacted,
                )
                runCatching {
                    ctx.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                host.say(tr(S.feedback_copied_and_opened))
            } finally {
                submitting = false
            }
        }
    }

    MiuixPage(tr(S.feedback_page_title)) {
        if (findings.isNotEmpty()) {
            var details by remember(findings) { mutableStateOf(false) }
            val hasError = findings.any { it.severity == DiagTriage.Severity.ERROR }
            val accent = if (hasError) Palette.stopped else c.primary
            val tintBg = (if (hasError) Palette.stopped.copy(alpha = 0.08f) else c.primary.copy(alpha = 0.08f))
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Edge.card)
                    .clip(RoundedCornerShape(16.dp))
                    .background(tintBg)
                    .padding(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.HealthAndSafety, null, tint = accent, modifier = Modifier.size(19.dp))
                    Text(tr(S.feedback_triage_header), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = accent)
                }
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    (if (details) findings else findings.take(1)).forEach { f ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(tr(f.titleKey), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
                            if (details) Text(tr(f.hintKey), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.onSurfaceVariantSummary)
                        }
                    }
                }
                LinkButton(onClick = { details = !details }, compact = true) {
                    Text(when {
                        details -> tr(S.app_collapse)
                        findings.size > 1 -> tr(S.app_more, findings.size - 1)
                        else -> tr(S.connect_details)
                    })
                }
                if (findings.any { it.setupAction }) {
                    Spacer(Modifier.height(12.dp))
                    SoftButton(onClick = { nav.go(Route.Setup) }, compact = true) {
                        Text(tr(S.feedback_triage_open_setup), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        Group(tr(S.feedback_section_topic), padded = true) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                topics.forEach { item ->
                    val on = item.topic == selectedTopic
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (on) c.primary else c.secondaryContainer)
                            .clickable { selectedTopic = item.topic }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            item.icon,
                            null,
                            tint = if (on) c.onPrimary else c.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            tr(item.labelKey),
                            fontSize = 13.5.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (on) c.onPrimary else c.onSurface,
                        )
                    }
                }
            }

            if (activeTopicChoice.quickChips.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    tr(S.feedback_quick_chips_label),
                    fontSize = 12.5.sp,
                    color = c.onSurfaceVariantSummary,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    activeTopicChoice.quickChips.forEach { chipKey ->
                        val chipText = tr(chipKey)
                        val active = oneLine.trim() == chipText
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) c.primary.copy(alpha = 0.14f) else c.surface)
                                .clickable { oneLine = chipText }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                chipText,
                                fontSize = 12.5.sp,
                                color = if (active) c.primary else c.onSurfaceVariantSummary,
                                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }

        Group(tr(S.feedback_section_details), padded = true) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                AvsField(
                    value = oneLine,
                    onValueChange = { oneLine = it.take(160) },
                    title = tr(S.feedback_title_label),
                    placeholder = tr(S.feedback_title_placeholder),
                    singleLine = true,
                )
                AvsField(
                    value = scene,
                    onValueChange = { scene = it.take(80) },
                    title = tr(S.feedback_scene_label),
                    placeholder = tr(S.feedback_scene_placeholder),
                    singleLine = true,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AvsField(
                        value = steps,
                        onValueChange = { steps = it.take(800) },
                        title = tr(S.feedback_steps_label),
                        placeholder = tr(S.feedback_steps_placeholder),
                        singleLine = false,
                        minLines = 3,
                    )
                    if (!stepsOk) {
                        Text(
                            tr(S.feedback_steps_hint_short),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = if (triedSubmit || steps.isNotEmpty()) Palette.stopped else c.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(S.feedback_section_freq),
                        fontSize = 13.sp,
                        color = c.onSurfaceVariantSummary,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Feedback.ReproFrequency.entries.forEach { option ->
                            val on = freq == option
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (on) c.primary else c.secondaryContainer)
                                    .clickable { freq = option }
                                    .padding(vertical = 9.dp, horizontal = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    freqLabel(option),
                                    fontSize = 13.sp,
                                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (on) c.onPrimary else c.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }

        Group {
            SwitchPreference(
                checked = showPreview,
                onCheckedChange = { showPreview = it },
                title = tr(S.feedback_preview_diag),
                startAction = { SettingsIconBadge(Icons.Outlined.Visibility) },
            )
            if (showPreview) {
                val previewText = previewReport?.let { Feedback.redact(it.summary(selectedTopic), Feedback.userHosts()) } ?: "…"
                SelectionContainer {
                    Text(
                        previewText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        lineHeight = 14.5.sp,
                        color = c.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }

        Column(
            Modifier.fillMaxWidth().padding(horizontal = Edge.card),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Note(tr(S.records_feedback_privacy), modifier = Modifier.padding(horizontal = 4.dp))
            PrimaryButton(
                onClick = { submit() },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    tr(S.feedback_submit_github),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.onPrimary,
                )
            }
        }
    }
}
