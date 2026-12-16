package com.kilon.agentvscreen.ui

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.view.Display
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.api.PrivatePhoneState
import com.kilon.agentvscreen.api.PrivateQueries
import com.kilon.agentvscreen.api.PrivateRunState
import com.kilon.agentvscreen.api.PublicOAuth
import com.kilon.agentvscreen.api.Tokens
import com.kilon.agentvscreen.cmd.FieldRule
import com.kilon.agentvscreen.cmd.LocalQueries
import com.kilon.agentvscreen.cmd.LocalQuery
import com.kilon.agentvscreen.cmd.QueryReading
import com.kilon.agentvscreen.cmd.QueryRepairChoices
import com.kilon.agentvscreen.cmd.QueryRun
import com.kilon.agentvscreen.cmd.Teach
import com.kilon.agentvscreen.cmd.TeachLine
import com.kilon.agentvscreen.cmd.previewQueryRepair
import com.kilon.agentvscreen.cmd.runLocalQuery
import com.kilon.agentvscreen.cmd.saveLocalQueryFromLesson
import com.kilon.agentvscreen.cmd.saveQueryRepair
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.Control
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.host.PublicAccess
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.steps
import com.kilon.agentvscreen.tr
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.3 示教: what the user just showed, as the steps an agent will run. Untick a step that was a slip, choose whether
 * typed words are kept as they were or become a blank the agent fills ({1}), name it, save. Saved, it is a segment of
 * the app (`use 名字`); when an agent asked for the lesson, the agent gets the steps as the answer.
 * 1.4.0-beta11: the REVIEW pane of the one screen page (was its own page, TeachActivity).
 */
private fun defaultName(r: Teach.Result): String = (r.name ?: r.purpose?.take(16) ?: tr(S.teach_review_routine) + "-" +
        java.text.SimpleDateFormat("HHmm", java.util.Locale.ROOT).format(java.util.Date())).trim().replace(Regex("\\s+"), "-")

@Composable
internal fun ReviewPane(r: Teach.Result, screenGone: Boolean, onLeave: () -> Unit, onAgain: () -> Unit) {
        var name by remember { mutableStateOf(defaultName(r)) }
        var keep by remember { mutableStateOf(r.lines.indices.toSet()) }
        var literal by remember { mutableStateOf(emptySet<Int>()) }
        // 1.4.0-beta11: after which steps the agent checks (marked while recording, or added here), and what it looks at.
        var checks by remember { mutableStateOf(r.lines.withIndex().mapNotNull { (i, l) -> l.check?.let { i to it } }.toMap()) }
        val (steps, params) = Teach.build(r.lines, keep, literal, checks)
        val ask = r.ask ?: r.askId?.let { UserAsk.byId(it) }
        val ctx = LocalContext.current
        var sure by remember { mutableStateOf(false) }

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(24.dp)).padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr(S.teach_review_save_this_routine), fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    ask?.let { Text(tr(S.teach_review_asked_you_to_show, it.tokenName, it.title), fontSize = 14.sp, color = MaterialTheme.colorScheme.primary) }
                    Text((r.app ?: tr(S.teach_review_app_not_recognised)) + " · " + steps(r.lines.size),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // 1.4.0-beta11: nobody waits for it (no request, or the request ended while recording): say where it goes.
                    if (ask == null) Text(tr(S.teach_review_no_agent_is_waiting_for),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedTextField(name, { name = it.replace(Regex("\\s+"), "-").take(32) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(tr(S.teach_review_name_agents_call_it_with)) }, shape = RoundedCornerShape(18.dp))
                if (r.lines.isEmpty()) Text(tr(S.teach_review_nothing_was_recorded), fontSize = 15.sp)
                r.lines.forEachIndexed { i, l -> StepRow(i, l, i in keep, i in literal, params = paramOf(r.lines, keep, literal, i),
                    onKeep = { keep = if (i in keep) keep - i else keep + i }, onLiteral = { literal = if (i in literal) literal - i else literal + i },
                    check = checks[i], onCheck = { v -> checks = if (v == null) checks - i else checks + (i to v.take(80)) }) }
                if (!screenGone && com.kilon.agentvscreen.core.ManualScreen.isManual(r.session)) {
                    if (r.query != null) QueryDraftCard(r, name, canKeep = keep.size == r.lines.size && checks.isEmpty())
                    else Text(tr(S.local_query_ineligible), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (keep.isNotEmpty()) Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), lift = false).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr(S.teach_review_how_an_agent_runs_it), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("act \"use $name" + (1..params).joinToString("") { " <$it>" } + "\"", fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                }
            }
            Row(Modifier.fillMaxWidth().glassSheet(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 1.4.0-beta11: discarding asks once more (it cannot be undone).
                TextButton(onClick = { if (sure) { discard(ctx, r); onLeave() } else sure = true }) {
                    Text(if (sure) tr(S.asks_discard_for_sure) else tr(S.asks_discard), color = if (sure) Palette.stopped else androidx.compose.ui.graphics.Color.Unspecified)
                }
                Spacer(Modifier.weight(1f))
                // 1.4.0-beta11: 重录 stays on this page (the live pane); without the screen it is off and says why.
                OutlinedButton(enabled = !screenGone, onClick = onAgain, modifier = Modifier.height(48.dp)) { Text(if (screenGone) tr(S.fullscreen_activity_background_screen_closed_cannot_record) else tr(S.teach_review_record_again)) }
                Button(enabled = name.isNotBlank() && keep.isNotEmpty() && r.app != null, onClick = { save(ctx, r, name, steps, params, keep); onLeave() }, modifier = Modifier.height(48.dp)) {
                    Text(tr(S.automation_save), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

/** The blank number this typing line gets, or 0. */
private fun paramOf(lines: List<TeachLine>, keep: Set<Int>, literal: Set<Int>, i: Int): Int {
        fun blank(j: Int) = (lines[j].kind == "type" || (lines[j].kind == "value" && lines[j].typed != null)) && j in keep && !(j in literal && !lines[j].secret)
        if (!blank(i)) return 0
        return (0..i).count { blank(it) }
    }

@Composable
private fun StepRow(i: Int, l: TeachLine, kept: Boolean, lit: Boolean, params: Int, onKeep: () -> Unit, onLiteral: () -> Unit,
                        check: String? = null, onCheck: (String?) -> Unit = {}) {
        val shown = when {
            l.kind == "value" && l.typed != null && !lit -> l.head + " until " + l.until.orEmpty().replaceFirst("text:${l.typed} in ", "text:{$params} in ")
            l.kind != "type" -> l.head + (l.until?.let { " until $it" } ?: "")
            lit && !l.secret -> "type ${l.typed}"
            else -> "type {$params}"
        }
        Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), lift = false).clickable(onClick = onKeep).padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Top) {
            Checkbox(kept, { onKeep() })
            Column(Modifier.weight(1f).padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(Glass.accent), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(shown, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = if (kept) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
                }
                Text(l.why, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                l.warn?.let { Text(it, fontSize = 12.sp, color = Palette.stopped) }
                // 1.4.0-beta11: a check after this step: the run stops here and the agent looks (or puts it right) first.
                if (kept) {
                    if (check == null) Text(tr(S.teach_review_add_a_checkpoint_agent_verifies), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onCheck(Teach.CHECK_DEFAULT) }.padding(vertical = 2.dp))
                    else Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        OutlinedTextField(check, { onCheck(it) }, Modifier.fillMaxWidth(), singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp),
                            label = { Text(tr(S.teach_review_checkpoint)) }, shape = RoundedCornerShape(14.dp))
                        Text(tr(S.teach_review_remove_this_check), fontSize = 12.sp, color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onCheck(null) }.padding(vertical = 2.dp))
                    }
                }
                if (l.kind == "value" && l.typed != null && kept) Text(if (lit) tr(S.teach_review_fixed_to_tap_to_let, l.typed)
                    else tr(S.teach_review_filled_in_by_the_agent, params, l.typed),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onLiteral).padding(vertical = 2.dp))
                if (l.kind == "type" && kept) {
                    if (l.secret) Text(tr(S.teach_review_the_password_is_not_saved), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    else Text(if (lit) tr(S.teach_review_always_types_this_text_tap)
                        else tr(S.teach_review_filled_by_the_agent_each, params),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onLiteral).padding(vertical = 2.dp))
                }
            }
        }
    }

private fun save(ctx: android.content.Context, r: Teach.Result, name: String, steps: String, params: Int, keep: Set<Int>) {
    val app = r.app ?: return
    VScreenMap.saveSegment(app, name, steps, r.start, com.kilon.agentvscreen.api.Agents.ofSession(r.session), taught = true,
        // 1.4.0-beta14 (test R2: B6 still asked again): the request it answered is written down even when that request
        // ended or was forgotten meanwhile (expired, words said, app restarted): its text and name are the same key.
        asked = (r.ask ?: r.askId?.let { com.kilon.agentvscreen.host.UserAsk.byId(it) })?.key?.let { Teach.askedOf(it) }
            ?: r.purpose?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it:${r.name.orEmpty()}" })
    // 1.3.0: the lesson's contact sheet, kept with the segment (before the answer: the agent's reply attaches it).
    Teach.sheet(r, keep)?.let { VScreenMap.savePicture(app, name, it); it.recycle() } ?: VScreenMap.pictureFile(app, name)?.delete()
    if (r.askId != null || r.ask != null) {
        val lines = JSONArray(r.lines.withIndex().filter { it.index in keep }.map { it.value.why })
        Teach.deliver(ctx, r, JSONObject().put("kind", "teach").put("name", name).put("app", app).put("steps", steps)
            .put("params", params).put("described", lines))
    }
    Toast.makeText(ctx, tr(S.teach_review_saved_as, name), Toast.LENGTH_SHORT).show()
    Teach.clearResult(ctx)
}

private fun discard(ctx: android.content.Context, r: Teach.Result) {
    r.askId?.let { UserAsk.answer(ctx, it, false) }
    Teach.clearResult(ctx)
}


@Composable
private fun QueryChoice(label: String, choices: List<String>, value: String?, onChange: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { menu = true }, enabled = choices.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()) {
            Text(if (value == null) label else "$label: $value", maxLines = 2)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(choice, maxLines = 2) },
                    onClick = { menu = false; onChange(choice) })
            }
        }
    }
}

@Composable
private fun QueryDraftCard(lesson: Teach.Result, name: String, canKeep: Boolean) {
    val group = lesson.query ?: return
    val ctx = LocalContext.current
    val activity = group.activity
    val markers = remember(lesson) { mutableStateListOf<String?>().also { list -> group.taps.forEach { list.add(null) } } }
    var outputs by remember(lesson) { mutableStateOf(emptyList<FieldRule>()) }
    var pick by remember(lesson) { mutableStateOf(false) }
    var saved by remember(lesson) { mutableStateOf(false) }
    var status by remember(lesson) { mutableStateOf<String?>(null) }
    var request by remember(lesson) { mutableStateOf<QuerySave?>(null) }
    // Using a dialog below doesn't grant agent access or convert this into an answer to a teach request.
    if (pick) FieldPicker(lesson.session, group.generation, null, onlyActivity = activity, onLocalPick = { result ->
        val more = outputs + result.rule
        val first = more.first()
        if (more.map { it.label }.distinct().size != more.size || result.rule.activity != first.activity ||
            result.rule.page != first.page || result.rule.numeric != first.numeric || result.rule.unit != first.unit) {
            status = tr(S.local_query_option_conflict)
        } else {
            outputs = more
            status = null
        }
        pick = false
    }) { pick = false }

    LaunchedEffect(request) {
        val save = request ?: return@LaunchedEffect
        val job = currentCoroutineContext()[Job]
        try {
            withContext(Dispatchers.IO) {
                saveLocalQueryFromLesson(ctx, lesson, save.name, save.markers, save.outputs, save.epoch) { job?.isActive == false }
            }
            saved = true
            status = tr(S.local_query_saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = saveProblem(e)
        } finally { request = null }
    }
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), lift = false).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr(S.local_query_title), fontWeight = FontWeight.SemiBold)
        Text(tr(S.local_query_draft_hint), fontSize = 13.sp)
        if (!canKeep) Text(tr(S.local_query_full_lesson), fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
        if (canKeep && !saved) {
            group.taps.forEachIndexed { i, step ->
                Text(tr(S.local_query_step, i + 1, step.target), fontSize = 13.sp)
                QueryChoice(tr(S.local_query_marker), step.markers, markers[i]) { markers[i] = it }
            }
            outputs.forEachIndexed { i, rule ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(rule.label, modifier = Modifier.weight(1f), fontSize = 13.sp)
                    TextButton(onClick = { outputs = outputs.filterIndexed { n, _ -> n != i }; status = null },
                        enabled = request == null) { Text(tr(S.automation_delete)) }
                }
            }
            OutlinedButton(onClick = { pick = true }, enabled = outputs.size < LocalQueries.MAX_OUTPUTS && request == null) {
                Text(tr(if (outputs.isEmpty()) S.local_query_pick_output else S.local_query_add_option))
            }
            val selected = markers.filterNotNull()
            val valid = selected.size == group.taps.size && outputs.isNotEmpty() && runCatching {
                LocalQueries.verify(checkNotNull(lesson.app), group.reviewed(selected), outputs)
            }.isSuccess
            Button(enabled = valid && LocalQueries.text(name, 40) && request == null,
                onClick = { request = QuerySave(name, selected, outputs, Control.epoch) }) {
                Text(tr(S.local_query_save))
            }
        }
        status?.let { Text(it, fontSize = 13.sp) }
    }
}

private data class QuerySave(val name: String, val markers: List<String>, val outputs: List<FieldRule>, val epoch: Long)
private data class QueryLaunch(val item: LocalQuery, val option: Int, val epoch: Long,
                               val cancel: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean())
private data class QueryFix(val item: LocalQuery, val step: Int, val epoch: Long, val choices: QueryRepairChoices)
private data class QueryCardRead(val result: QueryReading)

/** Words for a refusal the user can act on; anything else is the generic line (the code is never shown). */
private fun saveProblem(e: Exception): String = when (e) {
    is com.kilon.agentvscreen.cmd.QueryRefusal -> e.message?.takeIf { it.isNotBlank() } ?: tr(S.local_query_save_failed)
    is com.kilon.agentvscreen.core.BackgroundOperation.ActionError -> e.message?.takeIf { it.isNotBlank() } ?: tr(S.local_query_save_failed)
    else -> tr(S.local_query_save_failed)
}

/** Why a run stopped, in the user's words. The code stays inside the app. */
private fun haltReason(code: String): String = tr(when (code) {
    "NOT_AT_START" -> S.local_query_not_at_start
    "PAGE_NOT_REACHED" -> S.local_query_page_not_reached
    "APP_CHANGED" -> S.local_query_wrong_page
    "NOT_FOUND" -> S.field_missing
    "AMBIGUOUS" -> S.field_ambiguous
    "UNSAFE_STEP" -> S.local_query_not_a_button
    "CANCELLED", "USER_STOPPED" -> S.local_query_cancelled
    "STALE_QUERY", "CONTROL_CHANGED", "FIELD_CHANGED" -> S.local_query_stale
    "SIGNER_CHANGED" -> S.local_query_signer_changed
    "STALE_ELEMENT", "TIMEOUT" -> S.local_query_timeout
    "NO_FRAME" -> S.field_unavailable
    else -> S.local_query_failed
})

/** Date and time: a reading from yesterday must not look like today's. */
private fun whenText(ctx: android.content.Context, at: Long): String =
    android.text.format.DateUtils.formatDateTime(ctx, at, android.text.format.DateUtils.FORMAT_SHOW_DATE or
        android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_MONTH)

/** What the list knows about each saved query besides its rules (read off the main thread). */
private data class QueryFacts(val signerChanged: Boolean, val appUpdated: Boolean)

/**
 * 2.1.0-beta1: the page keeps touches away when another app's window covers it (the Run and Share buttons decide
 * what the background screen does), like the private query panel did on its own before.
 */
@Composable
private fun RefuseObscuredTouches() {
    val view = LocalView.current
    DisposableEffect(view) {
        val before = view.filterTouchesWhenObscured
        view.filterTouchesWhenObscured = true
        val dialog = (view.parent as? DialogWindowProvider)?.window
        if (Build.VERSION.SDK_INT >= 31) dialog?.setHideOverlayWindows(true)
        onDispose {
            view.filterTouchesWhenObscured = before
            if (Build.VERSION.SDK_INT >= 31) dialog?.setHideOverlayWindows(false)
        }
    }
}

@Composable
internal fun LocalQueryDialog(generation: Long, startPrivate: Boolean = false, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val life = LocalLifecycleOwner.current.lifecycle
    var load by remember { mutableStateOf(0) }
    var privatePanel by remember { mutableStateOf(startPrivate) }
    var items by remember { mutableStateOf<List<LocalQuery>?>(null) }
    var facts by remember { mutableStateOf(emptyMap<String, QueryFacts>()) }
    var setAside by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var option by remember { mutableStateOf(0) }
    var launch by remember { mutableStateOf<QueryLaunch?>(null) }
    // Per query: the last run's outcome and the last value read, kept when the user looks at another query.
    val outcomes = remember { androidx.compose.runtime.mutableStateMapOf<String, QueryRun>() }
    val readings = remember { androidx.compose.runtime.mutableStateMapOf<String, QueryReading>() }
    var problem by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var repair by remember { mutableStateOf<QueryFix?>(null) }
    var armRun by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf<Int?>(null) }
    val pending by rememberUpdatedState(launch)
    // Observable, so Run is enabled again when the page comes back; the flag is read by the running query too.
    var resumed by remember { mutableStateOf(life.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val lifeReady = remember { AtomicBoolean(resumed) }
    RefuseObscuredTouches()
    DisposableEffect(life) {
        val observer = LifecycleEventObserver { _, event ->
            val ready = life.currentState.isAtLeast(Lifecycle.State.RESUMED) && event != Lifecycle.Event.ON_PAUSE
            lifeReady.set(ready)
            resumed = ready
            if (!ready) pending?.cancel?.set(true)
        }
        life.addObserver(observer)
        onDispose { pending?.cancel?.set(true); lifeReady.set(false); life.removeObserver(observer) }
    }
    LaunchedEffect(load) {
        try {
            val (list, known) = withContext(Dispatchers.IO) {
                val list = LocalQueries.list(ctx)
                list to list.associate { q ->
                    q.id to QueryFacts(LocalQueries.signer(ctx, q.pkg) != q.signer, LocalQueries.appUpdated(ctx, q))
                }
            }
            items = list
            facts = known
            if (LocalQueries.setAside > 0) { setAside = LocalQueries.setAside; LocalQueries.seenSetAside() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            items = null
            problem = tr(S.local_query_save_failed)
        }
    }
    LaunchedEffect(launch) {
        val go = launch ?: return@LaunchedEffect
        try {
            // Once taps may have started, the run is not cut off by the composition: it stops at its own checks
            // (the cancel flag, the page in front, the screen and control), and its outcome is always recorded.
            val result = withContext(NonCancellable + Dispatchers.IO) {
                runLocalQuery(ctx, go.item, go.option, generation, go.epoch) { go.cancel.get() || !lifeReady.get() }
            }
            outcomes[go.item.id] = result
            (result as? QueryRun.Read)?.let { readings[go.item.id] = it.value }
        } finally { launch = null }
    }

    fun resetView() { problem = null; armRun = false; repair = null; remove = false; restore = null }

    fun <T> update(action: () -> T, done: (T) -> Unit) {
        editing = true
        problem = null
        scope.launch {
            try { done(withContext(Dispatchers.IO) { action() }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem = saveProblem(e) }
            finally { editing = false }
        }
    }
    fun close() {
        if (launch != null) launch?.cancel?.set(true)
        else if (privatePanel && !startPrivate) privatePanel = false
        else if (!editing) onClose()
    }
    val item = items?.firstOrNull { it.id == selected }
    val cur = item?.current
    val itemFacts = item?.let { facts[it.id] }
    Dialog(onDismissRequest = { close() }, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).statusBarsPadding()
            .navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(if (privatePanel) S.private_phone_title else S.local_query_title), Modifier.weight(1f),
                    fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { close() }, enabled = !editing) {
                    Text(tr(if (launch != null) S.automation_cancel else S.ask_activity_close))
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (privatePanel) {
                    PrivateQueryPanel(generation, items.orEmpty())
                } else if (item == null || cur == null) {
                    Text(tr(S.local_query_intro), fontSize = 14.sp)
                    if (setAside > 0) Text(tr(S.local_query_set_aside, setAside), fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error)
                    if (items?.any { q -> q.current.outputs.any { it.numeric } } == true)
                        OutlinedButton(onClick = { privatePanel = true }) { Text(tr(S.private_phone_title)) }
                    if (items?.isEmpty() == true) Text(tr(S.local_query_empty))
                    items?.forEach { q ->
                        OutlinedButton(onClick = { resetView(); selected = q.id; option = 0 }, modifier = Modifier.fillMaxWidth()) {
                            Text(q.name)
                        }
                    }
                } else {
                    TextButton(onClick = { resetView(); selected = null }, enabled = launch == null && !editing) { Text(tr(S.local_query_all)) }
                    Text(item.name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    val appName = remember(item.pkg) { com.kilon.agentvscreen.core.VScreenOwnership.label(ctx, item.pkg) }
                    Text(tr(S.local_query_version, cur.number) + " · " + appName, fontSize = 13.sp)
                    if (itemFacts?.signerChanged == true) Text(tr(S.local_query_signer_changed), fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error)
                    else if (itemFacts?.appUpdated == true) Text(tr(S.local_query_app_updated), fontSize = 13.sp)
                    if (cur.taps.isEmpty()) Text(tr(S.local_query_current_page), fontSize = 13.sp)
                    cur.taps.forEachIndexed { i, step ->
                        Text(tr(S.local_query_step, i + 1, step.target) + " · " + step.marker, fontSize = 14.sp)
                    }
                    if (launch == null && !editing && cur.outputs.size > 1) {
                        QueryChoice(tr(S.local_query_result_option), cur.outputs.map { it.label }, cur.outputs[option].label) { choice ->
                            option = cur.outputs.indexOfFirst { it.label == choice }
                            resetView()
                        }
                    }
                    val outcome = outcomes[item.id]
                    readings[item.id]?.let { value ->
                        Text(value.label + "  " + value.value, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Text(tr(if (outcome is QueryRun.Read) S.local_query_checked else S.local_query_last_checked,
                            whenText(ctx, value.checkedAt),
                            tr(if (value.source == "ocr") S.local_query_source_ocr else S.local_query_source_tree)), fontSize = 13.sp)
                    }
                    val active = launch
                    val fail = outcome as? QueryRun.Halt
                    if (active != null) Text(tr(S.local_query_running))
                    if (fail != null && active == null) {
                        Text(haltReason(fail.code), color = MaterialTheme.colorScheme.error)
                        if (fail.step != null || fail.dispatched > 0)
                            Text(tr(S.local_query_halt_at, (fail.step ?: (cur.taps.size - 1)) + 1, fail.dispatched), fontSize = 13.sp)
                        if (fail.dispatched > 0) Text(tr(S.local_query_unknown_effect), fontSize = 13.sp)
                        if (fail.canRepair && fail.step != null && repair == null && !editing && itemFacts?.signerChanged != true) {
                            OutlinedButton(onClick = {
                                val n = fail.step
                                val e = Control.epoch
                                update({ previewQueryRepair(ctx, item, n, generation, e) }) {
                                    repair = QueryFix(item, n, e, it)
                                }
                            }) { Text(tr(S.local_query_repair_step, fail.step + 1)) }
                        }
                    }
                    repair?.let { fix ->
                        val old = fix.item.current.taps[fix.step]
                        var mark by remember(fix) { mutableStateOf(old.marker.takeIf { it in fix.choices.markers }) }
                        var next by remember(fix) { mutableStateOf(old.target.takeIf { it in fix.choices.targets }) }
                        Text(tr(S.local_query_fix_hint, old.target), fontSize = 13.sp)
                        QueryChoice(tr(S.local_query_marker), fix.choices.markers, mark) { mark = it }
                        QueryChoice(tr(S.local_query_target), fix.choices.targets, next) { next = it }
                        val revised = mark?.let { page -> next?.let { target -> old.copy(marker = page, target = target) } }
                        val valid = revised != null && runCatching { LocalQueries.repairPlan(item, fix.step, revised) }.isSuccess
                        Button(enabled = valid && !editing, onClick = {
                            val step = revised ?: return@Button
                            update({ saveQueryRepair(ctx, fix.item, fix.step, step, generation, fix.epoch) }) {
                                resetView(); outcomes.remove(item.id); load++; problem = tr(S.local_query_repaired, it.active)
                            }
                        }) { Text(tr(S.local_query_save_revision)) }
                        TextButton(enabled = !editing, onClick = { repair = null }) { Text(tr(S.automation_cancel)) }
                    }
                    if (active == null && repair == null && !editing) {
                        if (itemFacts?.signerChanged != true) {
                            if (armRun) Text(tr(S.local_query_run_consent, cur.taps.size), fontSize = 13.sp)
                            Button(onClick = {
                                if (armRun) {
                                    armRun = false; problem = null; outcomes.remove(item.id)
                                    launch = QueryLaunch(item, option, Control.epoch)
                                } else { armRun = true; remove = false; restore = null }
                            }, enabled = resumed) {
                                Text(tr(if (armRun) S.local_query_confirm_run else S.local_query_run))
                            }
                            if (item.revisions.size > 1) {
                                QueryChoice(tr(S.local_query_restore), item.revisions.filter { it.number != item.active }
                                    .map { tr(S.local_query_version, it.number) }, restore?.let { tr(S.local_query_version, it) }) { label ->
                                    restore = item.revisions.first { tr(S.local_query_version, it.number) == label }.number
                                    armRun = false; remove = false
                                }
                                restore?.let { n ->
                                    val prior = item.revisions.single { it.number == n }
                                    prior.taps.forEachIndexed { i, step ->
                                        Text(tr(S.local_query_step, i + 1, step.target) + " · " + step.marker, fontSize = 13.sp)
                                    }
                                    OutlinedButton(onClick = { update({ LocalQueries.activate(ctx, item, n) }) { resetView(); outcomes.remove(item.id); load++ } }) {
                                        Text(tr(S.local_query_activate, n))
                                    }
                                }
                            }
                        }
                        TextButton(onClick = {
                            if (remove) update({ LocalQueries.delete(ctx, item) }) {
                                resetView(); outcomes.remove(item.id); readings.remove(item.id); selected = null; load++
                            }
                            else { remove = true; armRun = false; restore = null }
                        }) { Text(tr(if (remove) S.asks_discard_for_sure else S.automation_delete)) }
                    }
                }
            }
        }
    }
}

// ── Private query consent and local history ──

private fun privateRunLabel(s: PrivateRunState): String = tr(when (s) {
    PrivateRunState.QUEUED -> S.private_state_queued
    PrivateRunState.NOT_RUN -> S.private_state_not_run
    PrivateRunState.ATTEMPTED -> S.private_state_attempted
    PrivateRunState.CHECKED -> S.private_state_checked
    PrivateRunState.UNKNOWN -> S.private_state_unknown
})

/** The number as people write it: no "1.0E7", no trailing ".0". */
private fun plainNumber(n: Double): String =
    runCatching { java.math.BigDecimal(n.toString()).stripTrailingZeros().toPlainString() }.getOrDefault(n.toString())

/**
 * A foreground, secure phone panel. The network cannot activate any of its buttons or execute the query.
 * Exposing a query to a pairing widens what that pairing can ask for, so it takes the same fingerprint as any
 * other wider grant (StrongConfirm, LEVEL_UP) and is written to the security log; revoking and sharing are logged.
 */
@Composable
private fun PrivateQueryPanel(generation: Long, items: List<LocalQuery>) {
    val ctx = LocalContext.current
    val actx = ctx.applicationContext
    val view = LocalView.current
    val keyguard = remember(actx) { actx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }
    val life = LocalLifecycleOwner.current.lifecycle
    val focused = remember { AtomicBoolean(false) }
    val resumed = remember { AtomicBoolean(false) }
    val primary = remember { AtomicBoolean(false) }
    val scope = rememberCoroutineScope()
    val tokens by Tokens.list.collectAsState()
    val publicEnabled by PublicAccess.enabledFlow.collectAsState()
    val peers = tokens.filter { it.privateQueriesOnly && !it.revoked && !it.expired }
    val broker by produceState<com.kilon.agentvscreen.api.PrivateQueryBroker?>(null, actx) {
        value = withContext(Dispatchers.IO) { runCatching { PrivateQueries.broker(actx) }.getOrNull() }
    }
    var state by remember { mutableStateOf<PrivatePhoneState?>(null) }
    var choice by remember { mutableStateOf<String?>(null) }
    var output by remember { mutableStateOf<Int?>(null) }
    var peerId by remember { mutableStateOf<String?>(null) }
    var runId by remember { mutableStateOf<String?>(null) }
    var cancel by remember { mutableStateOf<AtomicBoolean?>(null) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }

    fun foreground() = resumed.get() && focused.get() && primary.get() && keyguard?.isDeviceLocked == false
    fun ready() = foreground() && BackgroundOperation.manualQueryReady(BackgroundOperation.state.value, generation, Control.epoch, held = true)

    DisposableEffect(view, life) {
        focused.set(view.hasWindowFocus())
        resumed.set(life.currentState.isAtLeast(Lifecycle.State.RESUMED))
        primary.set(view.display?.displayId == Display.DEFAULT_DISPLAY)
        val focusListen = ViewTreeObserver.OnWindowFocusChangeListener {
            focused.set(it)
            primary.set(view.display?.displayId == Display.DEFAULT_DISPLAY)
        }
        val lifeListen = LifecycleEventObserver { _, event ->
            resumed.set(life.currentState.isAtLeast(Lifecycle.State.RESUMED) && event != Lifecycle.Event.ON_PAUSE)
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListen)
        life.addObserver(lifeListen)
        onDispose {
            focused.set(false); resumed.set(false); primary.set(false)
            view.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListen)
            life.removeObserver(lifeListen)
        }
    }
    suspend fun refresh() {
        val b = broker ?: return
        try { state = withContext(Dispatchers.IO) { b.phone() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { state = null; error = true }
    }
    // #107: redraw when the broker changes, plus once when the nearest grant, request or preview runs out.
    ObserveUiUpdates(broker, enabled = broker != null, fallbackMs = null, sources = listOfNotNull(broker?.revision)) { refresh() }
    LaunchedEffect(broker, state) {
        val b = broker ?: return@LaunchedEffect
        val wait = withContext(Dispatchers.IO) { b.nextDeadlineMs() } ?: return@LaunchedEffect
        delay(wait + 50L)
        refresh()
    }
    fun mutate(op: (com.kilon.agentvscreen.api.PrivateQueryBroker) -> Boolean) {
        val b = broker ?: return
        if (!foreground() || busy) return
        busy = true
        error = false
        scope.launch {
            try {
                if (!withContext(Dispatchers.IO) { foreground() && op(b) }) error = true
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    fun execute(id: String) {
        val b = broker ?: return
        if (!ready() || busy) return
        busy = true
        error = false
        val ep = Control.epoch
        val stop = AtomicBoolean()
        cancel = stop
        scope.launch {
            try {
                // Once begun, the run finishes or is denied in the journal whatever happens to this page.
                val result = withContext(NonCancellable + Dispatchers.IO) {
                    if (!ready() || ep != Control.epoch || stop.get()) return@withContext false
                    val plan = b.begin(id) ?: return@withContext false
                    try {
                        val outcome = runLocalQuery(actx, plan.item, plan.output, generation, ep) {
                            !foreground() || stop.get() || !b.canProceed(id)
                        }
                        if (foreground() && !stop.get()) b.finish(id, outcome) else b.deny(id)
                    } catch (e: Exception) {
                        runCatching { b.deny(id) }
                        throw e
                    }
                    true
                }
                if (!result) error = true
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally {
                cancel = null
                busy = false
            }
        }
    }
    Text(tr(S.private_phone_intro), fontSize = 13.sp)
    if (error) Text(tr(S.private_phone_unavailable), color = MaterialTheme.colorScheme.error)
    if (!publicEnabled) Text(tr(S.private_phone_public_off), fontSize = 13.sp)
    if (peers.isEmpty()) Text(tr(S.private_phone_pair_first), fontSize = 13.sp)
    if (cancel != null) {
        Text(tr(S.local_query_running))
        TextButton(onClick = { cancel?.set(true) }) { Text(tr(S.automation_cancel)) }
    }

    // Names only. Two queries with the same name (in different apps) get the app's name after them.
    val eligible = items.filter { item -> item.current.outputs.any { it.numeric } }
    val dupes = eligible.groupBy { it.name }.filterValues { it.size > 1 }.keys
    fun queryName(q: LocalQuery) = if (q.name in dupes) q.name + " · " + com.kilon.agentvscreen.core.VScreenOwnership.label(ctx, q.pkg) else q.name
    fun peerName(id: String) = peers.firstOrNull { it.id == id }?.name ?: tr(S.settings_unknown)
    val item = eligible.firstOrNull { it.id == choice }
    val peer = peers.firstOrNull { it.id == peerId }
    val approvedOutput = item?.current?.outputs?.getOrNull(output ?: -1)?.takeIf { it.numeric }
    if (publicEnabled && peers.isNotEmpty() && !busy) {
        if (eligible.isEmpty()) Text(tr(S.private_phone_numeric_only), fontSize = 13.sp)
        val names = eligible.associateBy { queryName(it) }
        if (names.isNotEmpty()) QueryChoice(tr(S.local_query_title), names.keys.toList(), item?.let { queryName(it) }) {
            choice = names.getValue(it).id; output = null
        }
        if (item != null) {
            QueryChoice(tr(S.local_query_result_option), item.current.outputs.filter { it.numeric }.map { it.label },
                approvedOutput?.label) { label -> output = item.current.outputs.indexOfFirst { it.label == label } }
            val paired = peers.groupBy { it.name }.flatMap { (name, same) ->
                if (same.size == 1) listOf(name to same[0]) else same.mapIndexed { i, t -> "$name (${i + 1})" to t }
            }.toMap()
            QueryChoice(tr(S.private_phone_pairing), paired.keys.toList(), paired.entries.firstOrNull { it.value.id == peerId }?.key) {
                peerId = paired.getValue(it).id
            }
            if (peer != null && approvedOutput != null) {
                Text(tr(S.private_phone_grant_report, item.name, approvedOutput.label, approvedOutput.unit.ifEmpty { "—" }, peer.name),
                    fontSize = 13.sp)
                Button(onClick = {
                    val option = output ?: return@Button
                    val b = broker ?: return@Button
                    if (!ready()) { error = true; return@Button }
                    val what = tr(S.private_phone_grant_what, item.name, approvedOutput.label)
                    val req = com.kilon.agentvscreen.host.StrongConfirm.createUiMultiRiskRequest(actx,
                        listOf(com.kilon.agentvscreen.host.Risk.LEVEL_UP), peer, what,
                        tr(S.private_phone_grant_report, item.name, approvedOutput.label, approvedOutput.unit.ifEmpty { "—" }, peer.name),
                        allowHold = false,
                        onApprove = {
                            Thread({
                                val caller = PublicOAuth.privatePeer(peer.id)
                                val granted = caller != null && runCatching { b.allow(caller, item, option) }.getOrNull() != null
                                if (granted) com.kilon.agentvscreen.host.Audit.security("private_query_allow", "${peer.name} ${item.name}")
                            }, "vscreen-private-allow").apply { isDaemon = true }.start()
                        })
                    StrongConfirmActivity.open(actx, req.id)
                }) { Text(tr(S.private_phone_grant)) }
            }
        }
    }

    state?.endpoints?.forEach { endpoint ->
        val q = items.firstOrNull { it.id == endpoint.query }
        val field = q?.current?.outputs?.getOrNull(endpoint.output)
        val who = peerName(endpoint.peer.token)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(listOf(q?.let { queryName(it) } ?: tr(S.settings_unknown), field?.label ?: "—", who).joinToString(" · "),
                Modifier.weight(1f), fontSize = 13.sp)
            TextButton(enabled = !busy, onClick = {
                mutate { b -> b.revoke(endpoint.id); com.kilon.agentvscreen.host.Audit.security("private_query_revoke", "$who ${q?.name ?: ""}"); true }
            }) { Text(tr(S.connect_revoke)) }
        }
    }
    state?.pending?.forEach { waiting ->
        val record = waiting.record
        val label = waiting.item.current.outputs[waiting.output].label
        val who = peerName(record.peer)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr(S.private_phone_requested, who, queryName(waiting.item), label), fontSize = 15.sp)
            Text(whenText(ctx, record.createdAt) + " · " + privateRunLabel(record.state), fontSize = 12.sp)
            if (record.state == PrivateRunState.QUEUED && !busy) {
                if (runId == record.id) {
                    Text(com.kilon.agentvscreen.core.VScreenOwnership.label(ctx, waiting.item.pkg) + " · " +
                        tr(S.local_query_version, waiting.item.active), fontSize = 13.sp)
                    waiting.item.current.taps.forEachIndexed { i, step ->
                        Text(tr(S.local_query_step, i + 1, step.target) + " · " + step.marker, fontSize = 13.sp)
                    }
                    Text(tr(S.private_phone_execute_hint), fontSize = 13.sp)
                    Button(onClick = { runId = null; execute(record.id) }) { Text(tr(S.private_phone_execute)) }
                } else OutlinedButton(onClick = { runId = record.id }) { Text(tr(S.private_phone_review)) }
            }
            val value = waiting.preview
            if (value != null && !busy) {
                Text(tr(S.private_phone_verify, plainNumber(value.number), value.unit), fontSize = 15.sp)
                Button(onClick = {
                    mutate { b ->
                        b.publish(record.id, value).also {
                            if (it) com.kilon.agentvscreen.host.Audit.security("private_query_share", "$who ${waiting.item.name}")
                        }
                    }
                }) { Text(tr(S.private_phone_share)) }
            }
            if (!busy) TextButton(onClick = { runId = null; mutate { b -> b.deny(record.id); true } }) {
                Text(tr(S.ask_activity_deny))
            }
        }
    }
    OutlinedButton(onClick = { showHistory = !showHistory }) { Text(tr(S.private_phone_history)) }
    if (showHistory) {
        Text(tr(S.private_phone_history_note), fontSize = 13.sp)
        state?.records?.forEach { record ->
            val name = items.firstOrNull { it.id == record.query }?.let { queryName(it) } ?: tr(S.private_phone_deleted_query)
            Text(whenText(ctx, record.updatedAt) + " · " + name + " · " + peerName(record.peer) + " · " + privateRunLabel(record.state),
                fontSize = 13.sp)
        }
    }
}
