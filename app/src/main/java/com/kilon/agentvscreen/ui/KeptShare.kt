package com.kilon.agentvscreen.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.KeptPack
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

/**
 * 2.0.2-beta2: import, export and share what is kept (lessons, routines agents saved, notes, habits) as one
 * [KeptPack] file. Export goes to the system share sheet or a file the user picks; import comes from a file the user
 * picks or from another app's share (MainActivity puts the text in [incoming]); it is always shown before it is
 * written, with one choice for name clashes.
 */
internal object KeptShare {
    /** A pack shared into the app (ACTION_SEND / ACTION_VIEW), waiting for this page to show it. */
    val incoming = MutableStateFlow<String?>(null)

    /** Read a picked or shared file, at most [KeptPack.MAX_BYTES]. */
    fun readUri(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() <= KeptPack.MAX_BYTES) { val n = s.read(buf); if (n < 0) break; out.write(buf, 0, n) }
            out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()

    fun labelOf(ctx: Context, pkg: String): String? =
        runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrNull()

    fun build(ctx: Context, picks: List<KeptPack.Pick>): KeptPack.Built =
        KeptPack.build(picks, BuildConfig.VERSION_NAME, { labelOf(ctx, it) }, com.kilon.agentvscreen.host.Feedback.userHosts())

    /** Hand [b] to the share sheet as a file (FileProvider; the cache copy is replaced on the next share). */
    fun share(ctx: Context, b: KeptPack.Built, apps: List<String>) {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val f = File(dir, KeptPack.fileName(apps)).apply { writeText(b.json) }
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND).setType(KeptPack.MIME).putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, f.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(f.name, uri)
        ctx.startActivity(Intent.createChooser(send, tr(S.kept_share_chooser)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun problem(p: KeptPack.Problem): String = when (p) {
        KeptPack.Problem.NOT_A_PACK -> tr(S.kept_share_not_a_pack)
        KeptPack.Problem.NEWER -> tr(S.kept_share_newer)
        KeptPack.Problem.DAMAGED -> tr(S.kept_share_damaged)
        KeptPack.Problem.EMPTY -> tr(S.kept_share_empty)
        KeptPack.Problem.TOO_BIG -> tr(S.kept_share_too_big)
    }

    fun built(b: KeptPack.Built): String = tr(S.kept_share_summary, b.apps, b.segments, b.notes + b.habits)
}

/** Settings-style page: export (share sheet or file), import (file), and the import preview. */
@Composable
fun KeptSharePage() {
    val ctx = LocalContext.current
    val host = LocalHost.current
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var again by remember { mutableIntStateOf(0) }
    var all by remember { mutableStateOf<KeptPack.Built?>(null) }
    LaunchedEffect(app.tick, again) { all = withContext(Dispatchers.IO) { KeptShare.build(ctx, KeptPack.everything()) } }
    var pending by remember { mutableStateOf<KeptPack.Pack?>(null) }
    val incoming by KeptShare.incoming.collectAsState()

    fun open(text: String?) {
        scope.launch {
            val r = withContext(Dispatchers.Default) { text?.takeIf { it.isNotEmpty() }?.let { KeptPack.read(it) } }
            when (r) {
                null -> host.say(tr(S.kept_share_failed))
                is KeptPack.Read.Bad -> host.say(KeptShare.problem(r.problem))
                is KeptPack.Read.Ok -> pending = r.pack
            }
        }
    }
    LaunchedEffect(incoming) { incoming?.let { KeptShare.incoming.value = null; open(it) } }

    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(KeptPack.MIME)) { uri ->
        val b = all ?: return@rememberLauncherForActivityResult
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(b.json.toByteArray()) } != null }.getOrDefault(false) }
            host.say(if (ok) tr(S.kept_share_saved) + hiddenNote(b) else tr(S.kept_share_write_failed))
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { open(withContext(Dispatchers.IO) { KeptShare.readUri(ctx, uri) }) }
    }

    MiuixPage(tr(S.kept_share_title)) {
        val b = all
        val none = b == null || b.empty
        Group(tr(S.kept_share_export)) {
            ArrowPreference(title = tr(S.kept_share_share_all), summary = if (none) tr(S.kept_share_nothing) else KeptShare.built(b), enabled = !none,
                startAction = { SettingsIconBadge(Icons.Outlined.Share) },
                onClick = { b?.let { runCatching { KeptShare.share(ctx, it, KeptPack.everything().map { p -> p.pkg }) }; if (it.hidden > 0) host.say(hiddenNote(it).trimStart(' ', '·')) } })
            ArrowPreference(title = tr(S.kept_share_save_file), enabled = !none, startAction = { SettingsIconBadge(Icons.Outlined.Save) },
                onClick = { runCatching { saveFile.launch(KeptPack.fileName(emptyList())) } })
        }
        Group(tr(S.kept_share_import)) {
            ArrowPreference(title = tr(S.kept_share_from_file), startAction = { SettingsIconBadge(Icons.Outlined.FileOpen) },
                onClick = { runCatching { pickFile.launch(arrayOf(KeptPack.MIME, "application/octet-stream", "text/plain")) } })
        }
        Text(tr(S.kept_share_footer), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = Edge.text, vertical = 8.dp))
    }

    pending?.let { p -> ImportDialog(p, onDone = { r ->
        pending = null; again++; app.bump()
        host.say(tr(S.kept_share_done, r.added + r.renamed, r.replaced, r.skipped + r.same + r.full + p.dropped) + if (r.icons > 0) " · " + tr(S.kept_share_icons_to_show, r.icons) else "")
    }, onCancel = { pending = null }) }
}

private fun hiddenNote(b: KeptPack.Built) = if (b.hidden > 0) " · " + tr(S.kept_share_hidden, b.hidden) else ""

/** What a pack holds and what importing it would do; one choice for name clashes, then Import. */
@Composable
private fun ImportDialog(p: KeptPack.Pack, onDone: (KeptPack.Result) -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(p) { mutableStateOf<KeptPack.Preview?>(null) }
    LaunchedEffect(p) { preview = withContext(Dispatchers.IO) { KeptPack.preview(p) } }
    var expanded by remember(p) { mutableStateOf(false) }
    var names by remember(p) { mutableStateOf<String?>(null) }
    LaunchedEffect(p, expanded) {
        if (expanded && names == null) names = withContext(Dispatchers.IO) {
            p.apps.joinToString(tr(S.automation_list_sep)) { a -> KeptShare.labelOf(ctx, a.pkg) ?: a.label ?: a.pkg }
        }
    }
    var policy by remember(p) { mutableStateOf(KeptPack.Policy.KEEP_BOTH) }
    var busy by remember { mutableStateOf(false) }
    GlassDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { DialogTitle(tr(S.kept_share_import_title, p.apps.size)) },
        text = {
            Column {
                val v = preview
                if (v == null) Note(tr(S.public_access_checking)) else {
                    // Preview counts classify the input before applying a conflict policy.
                    val skipped = v.same + v.full + p.dropped
                    Text(tr(S.kept_share_counts, v.fresh, v.conflicts.size, skipped), fontSize = 14.sp)
                    Text(tr(if (expanded) S.connect_hide else S.connect_details), color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 10.dp))
                    if (expanded) {
                        if (v.conflicts.isNotEmpty()) Note(tr(S.kept_share_conflicts, v.conflicts.size) +
                            v.conflicts.joinToString(tr(S.automation_list_sep)))
                        if (v.same > 0) Note(tr(S.kept_share_preview_same, v.same))
                        if (v.full > 0) Note(tr(S.kept_share_preview_full, v.full))
                        if (p.dropped > 0) Note(tr(S.kept_share_preview_dropped, p.dropped))
                        p.madeBy?.let { Note(tr(S.kept_share_from, it)) }
                        names?.let { Note(it) }
                    }
                    if (v.conflicts.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth()) {
                            SelectRow(title = tr(S.kept_share_keep_both), icon = Icons.Outlined.ContentCopy,
                                summary = if (p.habits > 0) tr(S.kept_share_habit_conflict) else null,
                                selected = policy == KeptPack.Policy.KEEP_BOTH, onClick = { policy = KeptPack.Policy.KEEP_BOTH })
                            SelectRow(title = tr(S.kept_share_replace), icon = Icons.Outlined.SwapHoriz,
                                summary = tr(S.kept_share_replace_warning), selected = policy == KeptPack.Policy.REPLACE, onClick = { policy = KeptPack.Policy.REPLACE })
                            SelectRow(title = tr(S.kept_share_skip), icon = Icons.Outlined.SkipNext,
                                selected = policy == KeptPack.Policy.SKIP, onClick = { policy = KeptPack.Policy.SKIP })
                        }
                    }
                }
            }
        },
        confirmButton = { LinkButton(enabled = preview != null && !busy, onClick = {
            busy = true
            val selectedPolicy = policy
            scope.launch { onDone(withContext(Dispatchers.IO) { KeptPack.apply(p, selectedPolicy) }) }
        }) { Text(tr(S.kept_share_import)) } },
        dismissButton = { LinkButton(enabled = !busy, onClick = onCancel) { Text(tr(S.app_picker_cancel)) } },
    )
}

/** Share the routines picked in the lessons list (their steps only, no notes or habits). */
internal fun shareSegments(ctx: Context, picked: List<Pair<String, VScreenMap.Segment>>): KeptPack.Built? {
    if (picked.isEmpty()) return null
    val picks = picked.groupBy({ it.first }, { it.second.name }).map { (pkg, names) -> KeptPack.Pick(pkg, names.toSet(), notes = false, habits = false) }
    val b = KeptShare.build(ctx, picks)
    if (!b.empty) runCatching { KeptShare.share(ctx, b, picks.map { it.pkg }) }
    return b
}
