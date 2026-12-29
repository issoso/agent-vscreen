package com.kilon.agentvscreen.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.cmd.Teach
import com.kilon.agentvscreen.cmd.TeachLine
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.core.VScreenOwnership
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.steps
import com.kilon.agentvscreen.tr
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 1.3 示教: pure native Miuix review pane for a recorded routine. Untick a slip, toggle literal vs parameter blank
 * (`{1}`), add agent checkpoints, name it and save into [VScreenMap] together with its storyboard contact sheet.
 */
private fun defaultName(r: Teach.Result): String = (r.name ?: r.purpose?.take(16) ?: tr(S.teach_review_routine) + "-" +
    java.text.SimpleDateFormat("HHmm", java.util.Locale.ROOT).format(java.util.Date())).trim().replace(Regex("\\s+"), "-")

@Composable
internal fun ReviewPane(
    r: Teach.Result,
    screenGone: Boolean,
    onProtectionDemand: (ProtectionDemand) -> Unit,
    onLeave: () -> Unit,
    onAgain: () -> Unit,
) {
    val ctx = LocalContext.current
    val cs = MiuixTheme.colorScheme
    val ask = r.ask ?: r.askId?.let { UserAsk.byId(it) }
    val appLabel = remember(r.app) { r.app?.let { VScreenOwnership.label(ctx, it) } ?: tr(S.teach_review_app_not_recognised) }
    var name by remember(r) { mutableStateOf(defaultName(r)) }
    var keep by remember(r) { mutableStateOf(r.lines.indices.toSet()) }
    var literal by remember(r) { mutableStateOf(emptySet<Int>()) }
    var checks by remember(r) { mutableStateOf(r.lines.withIndex().mapNotNull { (i, l) -> l.check?.let { i to it } }.toMap()) }
    var iconNames by remember(r) { mutableStateOf(emptyMap<String, String>()) }
    val lines = Teach.withIconNames(r.lines, iconNames)
    val (stepsText, params) = Teach.build(lines, keep, literal, checks)
    var confirmDiscard by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { onProtectionDemand(ProtectionDemand.LIVE_OPEN) }

    if (confirmDiscard) {
        GlassDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { DialogTitle(tr(S.asks_discard_for_sure)) },
            text = { Text(tr(S.teach_review_save_this_routine) + " · $appLabel (${steps(r.lines.size)})", fontSize = 14.sp, color = cs.onSurfaceVariantSummary) },
            confirmButton = {
                LinkButton(onClick = { confirmDiscard = false; discard(ctx, r); onLeave() }) {
                    Text(tr(S.asks_discard), color = Palette.stopped, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                LinkButton(onClick = { confirmDiscard = false }) { Text(tr(S.app_picker_cancel)) }
            },
        )
    }

    Column(Modifier.fillMaxSize().background(cs.surface).statusBarsPadding().imePadding()) {
        PureTopBar(
            title = tr(S.teach_review_save_this_routine),
            subtitle = "$appLabel · ${steps(r.lines.size)}",
            onClose = {
                if (r.lines.isEmpty() && ask == null) { discard(ctx, r); onLeave() }
                else confirmDiscard = true
            },
            trailing = {
                if (!screenGone) {
                    Text(
                        tr(S.teach_review_record_again),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = cs.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable(onClick = onAgain)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            },
        )

        RoutineReviewBody(
            r = r,
            ask = ask,
            name = name,
            onNameChange = { name = it.replace(Regex("\\s+"), "-").take(32) },
            keep = keep,
            onToggleKeep = { i -> keep = if (i in keep) keep - i else keep + i },
            literal = literal,
            onToggleLiteral = { i -> literal = if (i in literal) literal - i else literal + i },
            checks = checks,
            onChangeCheck = { i, v -> checks = if (v == null) checks - i else checks + (i to v.take(80)) },
            params = params,
            screenGone = screenGone,
            canSave = name.isNotBlank() && keep.isNotEmpty() && r.app != null,
            onSave = { save(ctx, r, name, stepsText, params, keep, lines); onLeave() },
            onAgain = onAgain,
            lines = lines,
            onIconName = { i, v -> r.lines[i].iconName?.let { given ->
                val to = VScreenMap.iconName(v.filter { it !in ";；\"'“”{}|,，" })
                // One name for one icon: a name another icon of the lesson has is not taken over.
                if (lines.none { it.iconName == to && it.iconName != lines[i].iconName }) iconNames = iconNames + (given to to)
            } },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun RoutineReviewBody(
    r: Teach.Result,
    ask: UserAsk.Ask?,
    name: String,
    onNameChange: (String) -> Unit,
    keep: Set<Int>,
    onToggleKeep: (Int) -> Unit,
    literal: Set<Int>,
    onToggleLiteral: (Int) -> Unit,
    checks: Map<Int, String>,
    onChangeCheck: (Int, String?) -> Unit,
    params: Int,
    screenGone: Boolean,
    canSave: Boolean,
    onSave: () -> Unit,
    onAgain: () -> Unit,
    modifier: Modifier = Modifier,
    lines: List<TeachLine> = r.lines,
    onIconName: (Int, String) -> Unit = { _, _ -> },
) {
    val cs = MiuixTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (ask != null) {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = Edge.card, vertical = 6.dp),
                    insideMargin = PaddingValues(14.dp),
                ) {
                    Text(
                        tr(S.teach_review_asked_you_to_show, ask.tokenName, ask.title),
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp,
                        color = cs.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            Card(
                Modifier.fillMaxWidth().padding(horizontal = Edge.card),
                insideMargin = PaddingValues(12.dp),
            ) {
                AvsField(
                    value = name,
                    onValueChange = onNameChange,
                    placeholder = tr(S.teach_review_name_agents_call_it_with),
                    singleLine = true,
                )
            }

            SmallTitle("${tr(S.teach_review_routine).replaceFirstChar { it.titlecase() }} · ${steps(r.lines.size)}")
            if (r.lines.isEmpty()) {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = Edge.card),
                    insideMargin = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            tr(S.teach_review_nothing_was_recorded),
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = cs.onSurfaceVariantSummary,
                        )
                        if (!screenGone) {
                            SoftButton(onClick = onAgain, modifier = Modifier.fillMaxWidth()) {
                                Text(tr(S.teach_review_record_again), fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            } else {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = Edge.card),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    lines.forEachIndexed { i, line ->
                        if (i > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 52.dp, end = 16.dp),
                                thickness = 0.5.dp,
                                color = cs.dividerLine,
                            )
                        }
                        StepRow(
                            i = i,
                            l = line,
                            kept = i in keep,
                            lit = i in literal,
                            params = paramOf(r.lines, keep, literal, i),
                            onKeep = { onToggleKeep(i) },
                            onLiteral = { onToggleLiteral(i) },
                            check = checks[i],
                            onCheck = { v -> onChangeCheck(i, v) },
                            onIconName = { v -> onIconName(i, v) },
                        )
                    }
                }
            }

            if (keep.isNotEmpty()) {
                var preview by remember(r) { mutableStateOf(false) }
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = Edge.card),
                    insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Row(Modifier.fillMaxWidth().clickable { preview = !preview }, verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(S.teach_review_how_an_agent_runs_it), modifier = Modifier.weight(1f))
                        Value(tr(if (preview) S.connect_hide else S.connect_show))
                    }
                    if (preview) Text(
                        "act \"use $name" + (1..params).joinToString("") { " <$it>" } + "\"",
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        color = cs.onSurface,
                    )
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .background(cs.surfaceContainer)
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(thickness = 0.5.dp, color = cs.dividerLine)
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                PrimaryButton(
                    enabled = canSave,
                    onClick = onSave,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(tr(S.teach_review_save_routine), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
internal fun PureTopBar(
    title: String,
    subtitle: String?,
    onClose: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    val cs = MiuixTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(cs.secondaryContainer)
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, tr(S.ask_activity_close), tint = cs.onSurface, modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, fontSize = 12.sp, color = cs.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        trailing()
    }
}

/** The blank number this typing line gets, or 0. */
private fun paramOf(lines: List<TeachLine>, keep: Set<Int>, literal: Set<Int>, i: Int): Int {
    fun blank(j: Int) = (lines[j].kind == "type" || (lines[j].kind == "value" && lines[j].typed != null)) && j in keep && !(j in literal && !lines[j].secret)
    if (!blank(i)) return 0
    return (0..i).count { blank(it) }
}

@Composable
private fun StepRow(
    i: Int,
    l: TeachLine,
    kept: Boolean,
    lit: Boolean,
    params: Int,
    onKeep: () -> Unit,
    onLiteral: () -> Unit,
    check: String? = null,
    onCheck: (String?) -> Unit = {},
    onIconName: (String) -> Unit = {},
) {
    val cs = MiuixTheme.colorScheme
    var expanded by remember(i) { mutableStateOf(false) }
    val shown = when {
        l.kind == "value" && l.typed != null && !lit -> l.head + " until " + l.until.orEmpty().replaceFirst("text:${l.typed} in ", "text:{$params} in ")
        l.kind != "type" -> l.head + (l.until?.let { " until $it" } ?: "")
        lit && !l.secret -> "type ${l.typed}"
        else -> "type {$params}"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.padding(top = 2.dp)) {
            Checkbox(state = ToggleableState(kept), onClick = onKeep)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.size(20.dp).clip(CircleShape).background(if (kept) cs.primary else cs.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${i + 1}",
                        color = if (kept) cs.onPrimary else cs.onSurfaceVariantSummary,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    l.why.ifBlank { l.kind },
                    modifier = Modifier.weight(1f), maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (kept) cs.onSurface else cs.onSurfaceVariantSummary,
                )
                l.icon?.let { ic -> Image(remember(ic) { ic.crop.asImageBitmap() }, null, Modifier.size(24.dp).clip(RoundedCornerShape(6.dp))) }
                Value(if (expanded) "−" else "+")
            }
            l.warn?.let { Text(it, fontSize = 12.sp, color = Palette.stopped) }
            if (kept && l.kind == "type" && l.secret) {
                Text(tr(S.teach_review_the_password_is_not_saved), fontSize = 12.sp, color = cs.primary)
            }
            if (!expanded) return@Column
            Text(
                shown,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = cs.onSurfaceVariantSummary,
            )
            if (kept) {
                if (l.icon != null) {
                    var typed by remember(i) { mutableStateOf(l.iconName.orEmpty()) }
                    AvsField(value = typed, onValueChange = { typed = it; onIconName(it) }, placeholder = tr(S.automation_icon_name), title = tr(S.automation_icon_name), singleLine = true)
                }
                if (check == null) {
                    Text(
                        tr(S.teach_review_add_a_checkpoint_agent_verifies),
                        fontSize = 12.sp,
                        color = cs.primary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onCheck(Teach.CHECK_DEFAULT) }.padding(vertical = 2.dp),
                    )
                } else {
                    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        AvsField(
                            value = check,
                            onValueChange = onCheck,
                            placeholder = tr(S.teach_review_checkpoint),
                            title = tr(S.teach_review_checkpoint),
                            singleLine = true,
                        )
                        Text(
                            tr(S.teach_review_remove_this_check),
                            fontSize = 12.sp,
                            color = cs.onSurfaceVariantSummary,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onCheck(null) }.padding(vertical = 2.dp),
                        )
                    }
                }
                if (l.kind == "value" && l.typed != null) {
                    Text(
                        if (lit) tr(S.teach_review_fixed_to_tap_to_let, l.typed)
                        else tr(S.teach_review_filled_in_by_the_agent, params, l.typed),
                        fontSize = 12.sp,
                        color = cs.primary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onLiteral).padding(vertical = 2.dp),
                    )
                }
                if (l.kind == "type" && !l.secret) {
                    Text(
                        if (lit) tr(S.teach_review_always_types_this_text_tap)
                        else tr(S.teach_review_filled_by_the_agent_each, params),
                        fontSize = 12.sp,
                        color = cs.primary,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onLiteral).padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}

private fun save(ctx: Context, r: Teach.Result, name: String, stepsText: String, params: Int, keep: Set<Int>, lines0: List<TeachLine>) {
    val app = r.app ?: return
    val steps = Teach.keepIcons(app, stepsText, lines0.filterIndexed { i, _ -> i in keep }, com.kilon.agentvscreen.api.Agents.ofSession(r.session))
    VScreenMap.saveSegment(app, name, steps, r.start, com.kilon.agentvscreen.api.Agents.ofSession(r.session), taught = true,
        asked = (r.ask ?: r.askId?.let { UserAsk.byId(it) })?.key?.let { Teach.askedOf(it) }
            ?: r.purpose?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it:${r.name.orEmpty()}" })
    Teach.sheet(r, keep)?.let { VScreenMap.savePicture(app, name, it); it.recycle() } ?: VScreenMap.pictureFile(app, name)?.delete()
    if (r.askId != null || r.ask != null) {
        val lines = JSONArray(lines0.withIndex().filter { it.index in keep }.map { it.value.why })
        Teach.deliver(ctx, r, JSONObject().put("kind", "teach").put("name", name).put("app", app).put("steps", steps)
            .put("params", params).put("described", lines))
    }
    Toast.makeText(ctx, tr(S.teach_review_saved_as, name), Toast.LENGTH_SHORT).show()
    Teach.clearResult(ctx)
}

private fun discard(ctx: Context, r: Teach.Result) {
    r.askId?.let { UserAsk.answer(ctx, it, false) }
    Teach.clearResult(ctx)
}
