package com.kilon.agentvscreen.ui

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.cmd.El
import com.kilon.agentvscreen.cmd.FieldCapture
import com.kilon.agentvscreen.cmd.FieldMatch
import com.kilon.agentvscreen.cmd.QueryRefusal
import com.kilon.agentvscreen.cmd.VScreenOffloadHandler
import com.kilon.agentvscreen.cmd.captureField
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class Read { OPEN, CHECK, SEND }

private val ink = listOf(Color(0xFF48EDD1), Color(0xFFFFC669), Color(0xFFB1ACFF))

/** Touches here only select text on a frozen image. No input path to the display, no saved state
 * containing a bitmap. A local preview never becomes an answer when a new request arrives. */
@Composable
internal fun FieldPicker(
    session: String,
    generation: Long,
    ask: UserAsk.Ask?,
    onlyActivity: String? = null,
    onLocalPick: ((FieldMatch) -> Unit)? = null,
    onClose: () -> Unit,
) {
    require(ask == null || onLocalPick == null)
    require((onlyActivity == null) == (onLocalPick == null))
    val context = LocalContext.current
    val handler = remember { VScreenOffloadHandler(context.applicationContext) }
    var captured by remember { mutableStateOf<FieldCapture?>(null) }
    var picked by remember { mutableStateOf(emptyList<El>()) }
    var match by remember { mutableStateOf<FieldMatch?>(null) }
    var request by remember { mutableStateOf<Read?>(Read.OPEN) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun reset() { picked = emptyList(); match = null; problem = null }
    LaunchedEffect(request) {
        val action = request ?: return@LaunchedEffect
        val earlier = match
        problem = null
        try {
            val (fresh, current) = withContext(Dispatchers.IO) {
                val fresh = handler.captureField(session, generation, onlyActivity?.substringBefore('/'))
                if (onlyActivity != null && onlyActivity != fresh.page.activity)
                    throw ActionError("NOT_AT_START", tr(S.local_query_wrong_page))
                val current = earlier?.let { fresh.page.resolve(it.rule) }
                if (current != null) fresh.verify(session, current)
                fresh to current
            }
            captured = fresh
            if (earlier == null) reset()
            if (current != null && earlier != null) {
                picked = listOf(current.value, current.label, current.page)
                match = current
                // A refresh is never a confirmation. If the value changed under a Send tap,
                // the new result has to be seen and approved first.
                if (!current.confirms(earlier)) problem = tr(S.field_new_value)
                else if (action == Read.SEND && ask != null && ask.live) {
                    UserAsk.answerField(context, ask.id, current)
                    if (ask.live) problem = tr(S.field_changed)
                } else if (action == Read.SEND && onLocalPick != null) {
                    onLocalPick(current)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            captured = null
            reset()
            problem = (e as? ActionError)?.message ?: (e as? QueryRefusal)?.message ?: tr(S.field_unavailable)
        } finally {
            request = null
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        Column(Modifier.fillMaxSize().background(Color(0xFF10141D)).systemBarsPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    ask != null -> AskWords.who(ask)
                    onLocalPick != null -> tr(S.local_query_pick_output)
                    else -> tr(S.field_local)
                }, color = Color.White,
                    fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = onClose) {
                    Text(tr(if (ask == null) S.ask_activity_close else S.screen_request_skip), color = Color.White)
                }
            }
            if (ask != null) Text(ask.title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val result = match
            val line = when (picked.size) {
                0 -> tr(S.field_value)
                1 -> tr(S.field_label, picked[0].text)
                2 -> tr(S.field_page, picked[1].text)
                else -> tr(S.field_preview, picked[2].text, picked[1].text)
            }
            // Keep the actual value in view after refresh, not clipped behind a long marker or label.
            if (result != null) {
                key(result.value.text) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 104.dp).verticalScroll(rememberScrollState())) {
                        Text(result.value.text, color = ink.first(), fontSize = 20.sp)
                        Text(line, color = Color.White, fontSize = 14.sp)
                    }
                }
            } else Text(line, color = ink[picked.size % 3], fontSize = 15.sp,
                modifier = Modifier.horizontalScroll(rememberScrollState()))
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val image = captured
                if (image != null) FieldImage(image, picked, request == null && result == null) { bounds ->
                    try {
                        val cell = image.page.pick(bounds)
                        if (picked.size == 2) match = image.page.select(picked[0], picked[1], cell)
                        picked = picked + cell
                        problem = null
                    } catch (e: ActionError) {
                        problem = e.message
                    }
                }
                if (request != null) CircularProgressIndicator(color = ink.first())
            }
            problem?.let { Text(it, color = Color(0xFFFFB6A8), fontSize = 14.sp) }
            if (ask != null && result != null) Text(tr(S.field_consent), color = Color.White, fontSize = 13.sp)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val ready = request == null
                TextButton(onClick = { reset() }, enabled = ready && picked.isNotEmpty()) {
                    Text(tr(S.field_reset), color = Color.LightGray)
                }
                Button(onClick = { request = Read.CHECK }, enabled = ready) { Text(tr(S.field_read)) }
                if (ask != null && result != null) {
                    Button(onClick = { request = Read.SEND }, enabled = ready && ask.live) { Text(tr(S.ask_activity_send)) }
                } else if (onLocalPick != null && result != null) {
                    Button(onClick = { request = Read.SEND }, enabled = ready) { Text(tr(S.local_query_keep_output)) }
                }
            }
        }
    }
}

@Composable
private fun FieldImage(capture: FieldCapture, picked: List<El>, enabled: Boolean, onPick: (Rect) -> Unit) {
    val bitmap = capture.frame
    val callback by rememberUpdatedState(onPick)
    var drag by remember(capture) { mutableStateOf<Rect?>(null) }
    Box(Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height).pointerInput(capture, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val start = down.position
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                    val end = change.position
                    val tap = (end - start).getDistance() < viewConfiguration.touchSlop
                    val bounds = fieldBounds(start, if (tap) start else end, size.width, size.height, bitmap.width, bitmap.height)
                    change.consume()
                    if (!change.pressed) { callback(bounds); break }
                    if (!tap) drag = bounds
                }
            } finally { drag = null }
        }
    }) {
        Image(bitmap.asImageBitmap(), tr(S.field_pick), Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
        Canvas(Modifier.matchParentSize()) {
            val sx = size.width / bitmap.width
            val sy = size.height / bitmap.height
            fun mark(box: Rect, color: Color) {
                val origin = Offset(box.left * sx, box.top * sy)
                val extent = Size(box.width() * sx, box.height() * sy)
                drawRect(color.copy(alpha = 0.18f), origin, extent)
                drawRect(color, origin, extent, style = Stroke(2.dp.toPx()))
            }
            picked.forEachIndexed { i, cell -> mark(cell.box, ink[i]) }
            drag?.let { mark(it, ink[picked.size.coerceAtMost(2)]) }
        }
    }
}

internal fun fieldBounds(start: Offset, end: Offset, w: Int, h: Int, frameW: Int, frameH: Int): Rect {
    fun x(point: Offset) = (point.x * frameW / w).toInt().coerceIn(0, frameW - 1)
    fun y(point: Offset) = (point.y * frameH / h).toInt().coerceIn(0, frameH - 1)
    return Rect(minOf(x(start), x(end)), minOf(y(start), y(end)),
        maxOf(x(start), x(end)) + 1, maxOf(y(start), y(end)) + 1)
}
