package com.kilon.agentvscreen.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.ManualScreen
import com.kilon.agentvscreen.core.VScreenOwnership
import com.kilon.agentvscreen.tr
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * The app of the background screen that the user has on the main screen, for every place that shows that screen: the
 * floating window (large, small and folded), the full screen page, the home page and the Skydive page. Each asked by
 * itself, or did not ask, so the small window went on showing the page the app had left while the large one said that it
 * was with the user.
 */
internal class WithUser(val app: String, val manual: Boolean, val busy: Boolean) {
    /** On the user's own screen there is no agent to hand anything to: the app is only put back. */
    val handBack: String get() = tr(if (manual) S.overlay_put_back else S.fullscreen_activity_hand_back_to_agent)
    val icon get() = if (manual) Icons.Filled.PhoneAndroid else Icons.Filled.SmartToy
}

@Composable
internal fun withUser(s: BackgroundOperation.State): WithUser? {
    val given by VScreenOwnership.given.collectAsState()
    val returning by VScreenOwnership.returning.collectAsState()
    val ctx = LocalContext.current
    val g = given.values.firstOrNull { it.session == s.ownerSessionId && !it.agentMovedOn } ?: return null
    val app = remember(g.pkg) { VScreenOwnership.label(ctx, g.pkg) }
    return WithUser(app, ManualScreen.isManual(g.session), g.pkg in returning)
}

/** [modeOf], and yours while its app is with you, whatever the agent is doing meanwhile. */
internal fun modeOf(s: BackgroundOperation.State, with: WithUser?): Mode = modeOf(s).let { if (with != null && it != Mode.STOPPED) Mode.TAKEOVER else it }

/** The one "Hand back" of every surface. It takes a moment; when the system refuses the move, it says so. */
internal fun giveBack(ctx: Context, by: String) {
    val app = ctx.applicationContext
    Thread({ VScreenOwnership.giveBack(app, by)?.let { sayShort(app, it) } }, "vscreen-give-back").apply { isDaemon = true }.start()
}

internal fun sayShort(ctx: Context, line: String) {
    if (line.isNotEmpty()) Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, line, Toast.LENGTH_LONG).show() }
}

/** In place of the picture while [w]'s app is on the main screen. [brief]: only what fits a small window. */
@Composable
internal fun WithUserCover(w: WithUser, k: Float, modifier: Modifier, brief: Boolean = false) {
    val c = MiuixTheme.colorScheme
    Column(modifier.background(c.surfaceContainer).padding((if (brief) 6 * k else 12 * k).dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Filled.PanTool, null, tint = c.primary, modifier = Modifier.size((26 * k).dp))
        Spacer(Modifier.height((6 * k).dp))
        Text(tr(S.overlay_is_on_your_main_screen, w.app), color = c.onSurface, fontSize = (12 * k).sp, lineHeight = (16 * k).sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
            maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (!brief && !w.manual) Text(tr(S.overlay_when_done_tap_hand_back), color = c.onSurfaceVariantSummary, fontSize = (10 * k).sp, lineHeight = (14 * k).sp, textAlign = TextAlign.Center)
    }
}
