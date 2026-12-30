package com.kilon.agentvscreen.ui

import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.delay
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/**
 * 1.3: where the user answers an agent's question that is not a plain yes / no: tap a place on the picture of the
 * background screen, drag a box on it, pick an option, or write a line. The answer goes back to the waiting `ask`.
 * Points are sent in background-screen coordinates (the same ones act uses), worked out from where the finger
 * landed on the picture as drawn.
 *
 * Pure native Miuix page: surface background, borderless Miuix Cards, borderless AvsField for text answers, and a
 * clean bottom action bar shared across all question types.
 */
class AskActivity : PageActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (MainDisplay.moved(this)) return
        val id = intent.getIntExtra("id", -1)
        val ask = UserAsk.byId(id)
        setContent {
            AvsTheme {
                Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) {
                    if (ask == null || !ask.live || ask.kind == UserAsk.Kind.FIELD) Gone() else Answer(ask)
                }
            }
        }
    }

    @Composable
    private fun Gone() {
        val cs = MiuixTheme.colorScheme
        Column(
            Modifier.fillMaxSize().clearOfTop().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AskMark(48f, alpha = 0.5f)
            Text(tr(S.ask_activity_this_question_was_already_answered), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
            PrimaryButton(onClick = { back() }) { Text(tr(S.ask_activity_close)) }
        }
    }

    private fun send(a: UserAsk.Ask, reply: JSONObject?) {
        UserAsk.answer(this, a.id, reply != null, reply)
        back()
    }

    @Composable
    private fun Answer(a: UserAsk.Ask) {
        val cs = MiuixTheme.colorScheme
        val bmp = remember { a.picture?.takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) } }
        DisposableEffect(bmp) { onDispose { bmp?.recycle() } }
        var point by remember { mutableStateOf<Offset?>(null) }
        var boxA by remember { mutableStateOf<Offset?>(null) }
        var boxB by remember { mutableStateOf<Offset?>(null) }
        var view by remember { mutableStateOf(IntSize.Zero) }
        var text by remember { mutableStateOf("") }
        var picked by remember { mutableIntStateOf(-1) }
        var now by remember { mutableLongStateOf(Clock.monoMs()) }
        LaunchedEffect(a.id) { while (true) { delay(1000); now = Clock.monoMs(); if (!a.live) { back(); break } } }
        fun toScreen(o: Offset): Pair<Int, Int> {
            val w = view.width.coerceAtLeast(1); val h = view.height.coerceAtLeast(1)
            return (o.x / w * a.screenW).roundToInt().coerceIn(0, a.screenW - 1) to (o.y / h * a.screenH).roundToInt().coerceIn(0, a.screenH - 1)
        }
        val ready = when (a.kind) {
            UserAsk.Kind.POINT -> point != null
            UserAsk.Kind.AREA -> boxA != null && boxB != null && boxA != boxB
            UserAsk.Kind.CHOOSE -> picked >= 0
            UserAsk.Kind.CONFIRM -> true
            else -> text.isNotBlank()
        }
        fun reply(): JSONObject = when (a.kind) {
            UserAsk.Kind.POINT -> { val (x, y) = toScreen(point!!); JSONObject().put("kind", a.kind.key).put("x", x).put("y", y) }
            UserAsk.Kind.AREA -> {
                val (x1, y1) = toScreen(boxA!!); val (x2, y2) = toScreen(boxB!!)
                JSONObject().put("kind", a.kind.key).put("x1", minOf(x1, x2)).put("y1", minOf(y1, y2)).put("x2", maxOf(x1, x2)).put("y2", maxOf(y1, y2))
            }
            UserAsk.Kind.CHOOSE -> JSONObject().put("kind", "choose").put("index", picked + 1).put("choice", a.options[picked])
            else -> JSONObject().put("kind", "text").put("text", text.trim())
        }

        val accent = cs.primary

        Column(Modifier.fillMaxSize().clearOfTop().imePadding()) {
            // Compact native Miuix top bar.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AskMark(30f)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(AskWords.who(a), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                StatusChip(AskWords.left(a, now), cs.primary)
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(cs.secondaryContainer).clickable { back() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, tr(S.ask_activity_answer_later), tint = cs.onSurface, modifier = Modifier.size(18.dp))
                }
            }

            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Edge.card, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(a.title, fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, color = cs.onSurface)
                        AskDetails(a)
                    }
                }
                when (a.kind) {
                    UserAsk.Kind.POINT, UserAsk.Kind.AREA -> {
                        Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (a.kind == UserAsk.Kind.POINT) tr(S.ask_activity_tap_the_target_on_the)
                                else tr(S.ask_activity_drag_a_box_on_the),
                                fontSize = 13.sp,
                                color = cs.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            if (point != null || boxA != null) {
                                LinkButton(onClick = { point = null; boxA = null; boxB = null }, compact = true) {
                                    Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp), tint = cs.primary)
                                    Spacer(Modifier.width(4.dp))
                                    Text(tr(S.ask_activity_reselect))
                                }
                            }
                        }
                        if (bmp == null) {
                            Text(tr(S.ask_activity_screen_unavailable), color = Palette.stopped, modifier = Modifier.padding(horizontal = 6.dp))
                        } else {
                            val shape = RoundedCornerShape(20.dp)
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                                    .shadow(10.dp, shape, ambientColor = Color(0x18000000), spotColor = Color(0x18000000))
                                    .clip(shape)
                                    .border(1.dp, cs.dividerLine, shape)
                                    .aspectRatio(bmp.width.toFloat() / bmp.height)
                                    .onSizeChanged { view = it }
                                    .pointerInput(a.kind) {
                                        if (a.kind == UserAsk.Kind.POINT) detectTapGestures { point = it }
                                        else detectDragGestures(onDragStart = { boxA = it; boxB = it }) { c, _ -> boxB = c.position }
                                    },
                            ) {
                                Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                                Canvas(Modifier.fillMaxSize()) {
                                    point?.let { p ->
                                        drawCircle(Color(0x55000000), radius = 34f, center = p)
                                        drawCircle(accent, radius = 26f, center = p, style = Stroke(6f))
                                        drawCircle(Color.White, radius = 7f, center = p)
                                    }
                                    val s = boxA; val e = boxB
                                    if (s != null && e != null) {
                                        val tl = Offset(minOf(s.x, e.x), minOf(s.y, e.y))
                                        val sz = Size(kotlin.math.abs(e.x - s.x), kotlin.math.abs(e.y - s.y))
                                        drawRect(accent.copy(alpha = 0.22f), topLeft = tl, size = sz)
                                        drawRect(accent, topLeft = tl, size = sz, style = Stroke(5f))
                                    }
                                }
                            }
                        }
                    }
                    UserAsk.Kind.CHOOSE -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        a.options.forEachIndexed { i, o -> OptionRow(i, o, selected = picked == i) { picked = i } }
                    }
                    UserAsk.Kind.CONFIRM -> {}
                    else -> Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            AvsField(
                                value = text,
                                onValueChange = { text = it.take(500) },
                                placeholder = tr(S.ask_activity_write_your_answer),
                                singleLine = false,
                                minLines = 4,
                            )
                            Text(
                                "${text.length}/500",
                                fontSize = 11.5.sp,
                                color = cs.onSurfaceVariantSummary,
                                modifier = Modifier.align(Alignment.End),
                            )
                        }
                    }
                }
            }

            // Clean native Miuix bottom action bar.
            Column(Modifier.fillMaxWidth().background(cs.surfaceContainer).navigationBarsPadding()) {
                HorizontalDivider(thickness = 0.5.dp, color = cs.dividerLine)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LinkButton(onClick = { send(a, null) }, compact = true) {
                        Text(when (a.kind) {
                            UserAsk.Kind.CHOOSE -> tr(S.ask_activity_none_decline)
                            UserAsk.Kind.CONFIRM -> tr(S.ask_activity_deny)
                            else -> tr(S.ask_activity_decline)
                        })
                    }
                    Spacer(Modifier.weight(1f))
                    PrimaryButton(
                        enabled = ready,
                        onClick = {
                            if (a.kind == UserAsk.Kind.CONFIRM) {
                                UserAsk.answer(this@AskActivity, a.id, true, null); back()
                            } else send(a, reply())
                        },
                    ) {
                        Text(when (a.kind) {
                            UserAsk.Kind.POINT, UserAsk.Kind.AREA -> tr(S.ask_activity_select_here)
                            UserAsk.Kind.CONFIRM -> tr(S.ask_activity_allow)
                            else -> tr(S.ask_activity_send)
                        }, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
