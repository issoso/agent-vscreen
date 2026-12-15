package com.kilon.agentvscreen.api

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.cmd.CommandSpec
import com.kilon.agentvscreen.cmd.FieldValue
import com.kilon.agentvscreen.cmd.LocalQueries
import com.kilon.agentvscreen.cmd.LocalQuery
import com.kilon.agentvscreen.cmd.NativeOffloadResult
import com.kilon.agentvscreen.cmd.QueryRun
import com.kilon.agentvscreen.cmd.ShotStore
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.host.PublicAccess
import com.kilon.agentvscreen.host.quiet
import com.kilon.agentvscreen.tr
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dual-stack Model Context Protocol over Streamable HTTP:
 *  - Modern stateless `2026-07-28` (`server/discover`, SEP-2243 headers, `io.modelcontextprotocol/tasks`, chunked SSE)
 *    handled by [McpModern] / [McpProtocol] / [McpTasks].
 *  - Legacy `initialize`-based revisions (`2025-06-18`, `2025-03-26`, `2024-11-05`) kept compatible in full here.
 */
internal object Mcp {
    private val VERSIONS = McpProtocol.LEGACY_VERSIONS
    private const val PREFIX = "vscreen_"

    private fun lineTool() = JSONObject()
        .put("name", "vscreen")
        .put("description", tr(S.mcp_operates_apps_on_the_phone) + AgentGuide.loop())
        .put("inputSchema", JSONObject()
            .put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            .put("type", "object")
            .put("properties", JSONObject()
                .put("command", JSONObject().put("type", "string").put("description", tr(S.mcp_what_follows_vscreen_e_g)))
                .put("session", JSONObject().put("type", "string").put("description", tr(S.mcp_optional_session_name_the_screen))))
            .put("required", JSONArray().put("command")))
        .put("annotations", McpProtocol.lineToolAnnotations())

    internal fun toolsList(): JSONArray = JSONArray(listOf(lineTool()) + typedTools())

    private fun typedTools(): List<JSONObject> = CommandSpec.commands.filterNot { it.hidden }.map { c ->
        JSONObject().put("name", PREFIX + c.name)
            .put("description", c.description)
            .put("inputSchema", CommandSpec.inputSchema(c))
            .put("annotations", McpProtocol.toolAnnotations(c))
    }

    /** Shared pre-auth check for /mcp used by both ApiServer and PublicServer. */
    fun preAuthCheck(r: ApiServer.Req): ApiServer.Resp? =
        if (r.path == "/mcp" && r.method != "POST") {
            ApiServer.Resp(405, "text/plain; charset=utf-8", "MCP: POST JSON-RPC".toByteArray(), mapOf("Allow" to "POST"))
        } else {
            null
        }

    /** Expose modern request detection for protocol tests. */
    internal fun isModern2026Request(r: ApiServer.Req, msg: JSONObject?): Boolean =
        McpProtocol.isModernRequest(r, msg)

    internal fun resolveToolArgv(p: JSONObject): List<String>? {
        val name = p.optString("name")
        val a = p.optJSONObject("arguments") ?: JSONObject()
        return when {
            name == "vscreen" -> ApiServer.splitCommand(a.optString("command").trim())
            name.startsWith(PREFIX) -> {
                val c = CommandSpec.of(name.removePrefix(PREFIX)) ?: return null
                CommandSpec.argvOf(c, a.opt("args")?.takeIf { it != JSONObject.NULL }?.toString(), a)
            }
            else -> null
        }
    }

    fun handle(server: ApiServer, r: ApiServer.Req): ApiServer.Resp {
        if (r.auth?.token?.privateQueriesOnly == true) return PrivateQueryMcp.handle(server, r)
        val body = r.bodyText.trim()
        if (body.startsWith("[")) {
            val arr = runCatching { JSONArray(body) }.getOrElse { return ApiServer.Resp.json(error(null, -32700, "parse error"), 400) }
            // A whole batch is never a short control. Individual commands acquire their
            // verified session wait budget in runFor before they execute.
            r.admit(HttpAdmission.Lane.NORMAL)?.let { return it }
            val anyModern = McpProtocol.isModernRequest(r, null) || (0 until arr.length()).any { McpProtocol.isModernRequest(r, arr.optJSONObject(it)) }
            if (anyModern) return McpModern.handleBatch(server, r, arr)
            val out = JSONArray()
            val afterSends = ArrayList<() -> Unit>()
            for (i in 0 until arr.length()) one(server, r, arr.optJSONObject(i), null) { fn -> fn?.let { afterSends += it } }?.let { out.put(it) }
            val after: (() -> Unit)? = if (afterSends.isEmpty()) null else ({ afterSends.forEach { quiet("mcp-after-send") { it() } } })
            return (if (out.length() == 0) ApiServer.Resp(202, "text/plain", ByteArray(0)) else ApiServer.Resp.json(out)).withAfterSend(after)
        }
        val msg = runCatching { JSONObject(body) }.getOrElse { return ApiServer.Resp.json(error(null, -32700, "parse error"), 400) }
        val params = msg.optJSONObject("params")
        val method = msg.optString("method")
        val lane = when (method) {
            "ping", "tasks/cancel", "tasks/get" -> HttpAdmission.Lane.CONTROL
            "tools/call" -> {
                val argv = params?.let(::resolveToolArgv)
                when {
                    argv == null -> HttpAdmission.Lane.NORMAL
                    r.accepts("text/event-stream") && params?.optJSONObject("_meta")?.has("progressToken") == true -> HttpAdmission.Lane.WAIT
                    else -> HttpAdmission.command(argv)
                }
            }
            // tasks/get leaves the reserve before an inline terminal payload is rendered.
            else -> HttpAdmission.Lane.NORMAL
        }
        r.admit(lane, if (lane == HttpAdmission.Lane.WAIT) server.sessionOf(r, params?.optJSONObject("arguments")) else null)?.let { return it }
        if (McpProtocol.isModernRequest(r, msg)) return McpModern.handleSingle(server, r, msg)

        // Legacy initialize-based MCP flow.
        val token = msg.optJSONObject("params")?.optJSONObject("_meta")?.opt("progressToken")
        if (msg.optString("method") == "tools/call" && token != null && token != JSONObject.NULL && r.accepts("text/event-stream")) return ApiServer.Resp.sse { em ->
            var n = 0
            var after: (() -> Unit)? = null
            val res = one(server, r, msg, { line ->
                quiet("mcp-progress") { em.send("message", JSONObject().put("jsonrpc", "2.0").put("method", "notifications/progress")
                    .put("params", JSONObject().put("progressToken", token).put("progress", ++n).put("message", line)).toString()) }
            }) { fn -> if (fn != null) after = fn }
            if (res != null) quiet("mcp-result") { em.send("message", res.toString()) }
            after?.let { quiet("mcp-sse-after-send") { it() } }
        }
        var after: (() -> Unit)? = null
        val res = one(server, r, msg, null) { fn -> if (fn != null) after = fn } ?: return ApiServer.Resp(202, "text/plain", ByteArray(0))
        val headers = if (msg.optString("method") == "initialize") mapOf("Mcp-Session-Id" to java.util.UUID.randomUUID().toString()) else emptyMap()
        return ApiServer.Resp.json(res, 200, headers).withAfterSend(after)
    }

    /** null for notifications (no response). */
    private fun one(server: ApiServer, r: ApiServer.Req, m: JSONObject?, onStep: ((String) -> Unit)?, onAfterSend: (((() -> Unit)?) -> Unit)? = null): JSONObject? {
        if (m == null) return error(null, -32600, "invalid request")
        val id = m.opt("id")
        val method = m.optString("method")
        if (id == null || id == JSONObject.NULL) return null
        val p = m.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> {
                val want = p.optString("protocolVersion")
                result(id, JSONObject()
                    .put("protocolVersion", if (want in VERSIONS) want else VERSIONS.first())
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "agent-vscreen").put("version", BuildConfig.VERSION_NAME))
                    .put("instructions", McpProtocol.serverInstructions()))
            }
            "ping" -> result(id, JSONObject())
            "tools/list" -> result(id, JSONObject().put("tools", toolsList()))
            "tools/call" -> {
                val argv = resolveToolArgv(p) ?: return error(id, -32602, "unknown tool ${p.optString("name")}")
                val a = p.optJSONObject("arguments") ?: JSONObject()
                val session = server.sessionOf(r, a)
                val reqId = p.optJSONObject("_meta")?.optString("requestId")?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                val (res, replayed) = server.runFor(r, argv, session, reqId, onStep)
                onAfterSend?.invoke(res.afterSend)
                result(id, toolResult(server, res, replayed, session))
            }
            "resources/list" -> result(id, JSONObject().put("resources", JSONArray()))
            "prompts/list" -> result(id, JSONObject().put("prompts", JSONArray()))
            else -> error(id, -32601, "method not found: $method")
        }
    }

    internal fun toolResult(server: ApiServer, res: NativeOffloadResult, replayed: Boolean, session: String?): JSONObject {
        val shots = ShotStore.refs(res.output)
        val sent = ImagePolicy.pick(res, shots)
        val content = JSONArray().put(JSONObject().put("type", "text"))
        val attachment = LinkedHashMap<String, String>()
        for (n in sent) {
            val f = ShotStore.file(server.ctxFiles(), ImagePolicy.sendName(server.ctxFiles(), res, n)) ?: continue
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            // content[0] is the text, so the first attached image is content[1], i.e. picture 1.
            attachment[n] = tr(S.mcp_picture_attached, content.length())
            content.put(JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)))
        }
        val text = ShotStore.IN_TEXT.replace(res.output) { attachment[it.groupValues[1]] ?: ImagePolicy.leftOut() }
        content.getJSONObject(0).put("text", text)
        // MCP already sends inline images, including on public servers without a /shot route. Reuse the actual
        // attachment labels instead of leaking internal names, inventing URLs, or adding more image bytes.
        val structured = res.data?.let { projectShotRefs(it) { name -> attachment[name] ?: JSONObject.NULL } } ?: JSONObject()
        structured.put("ok", res.exitCode == 0).put("code", res.codeOrDefault).put("exit", res.exitCode)
            .put("next", if (res.exitCode == 0) "none" else com.kilon.agentvscreen.cmd.Codes.next(res.codeOrDefault))
            .put("returned_at", res.data?.optLong("returned_at")?.takeIf { it > 0L } ?: System.currentTimeMillis())
        if (replayed) structured.put("replayed", true)
        val meter = com.kilon.agentvscreen.core.Meter.of(
            text,
            com.kilon.agentvscreen.core.Meter.sentDimensions(server.ctxFiles(), res, sent),
            structured = structured.toString(),
        )
        structured.put("meter", meter.json())
        return JSONObject().put("content", content).put("structuredContent", structured).put("isError", res.exitCode != 0)
    }

    private fun result(id: Any, r: JSONObject) = McpProtocol.jsonRpcResult(id, r)
    private fun error(id: Any?, code: Int, msg: String) = McpProtocol.jsonRpcError(id, code, msg)
}

// ── Restricted MCP surface ──

/** Static descriptors only. Per-pairing directory and results are ordinary no-store calls, never discovery. */
internal object PrivateQueryMcp {
    internal const val LIST = "vscreen_private_list"
    internal const val REQUEST = "vscreen_private_request"
    internal const val RESULT = "vscreen_private_result"

    private fun descriptor(name: String, about: Int, keys: List<String>, readOnly: Boolean) =
        JSONObject().put("name", name).put("description", tr(about)).put("inputSchema", JSONObject()
            .put("type", "object").put("additionalProperties", false)
            .put("properties", JSONObject().apply {
                keys.forEach { put(it, JSONObject().put("type", "string").put("format", "uuid")) }
            }).put("required", JSONArray(keys)))
            .put("annotations", JSONObject().put("readOnlyHint", readOnly).put("idempotentHint", true)
                .put("destructiveHint", false).put("openWorldHint", false))

    private fun descriptors() = JSONArray(listOf(
        descriptor(LIST, S.private_mcp_list, emptyList(), true),
        descriptor(REQUEST, S.private_mcp_request, listOf("query_id", "request_id"), false),
        descriptor(RESULT, S.private_mcp_result, listOf("run_id"), true),
    ))
    private fun parseArgs(p: JSONObject, names: Set<String>): Map<String, String>? {
        val a = p.optJSONObject("arguments") ?: if (!p.has("arguments") && names.isEmpty()) JSONObject() else return null
        if (a.keys().asSequence().toSet() != names) return null
        return names.associateWith { a.opt(it).let { s -> (s as? String)?.takeIf(privateId::matches) ?: return null } }
    }
    private fun wire(data: JSONObject, modern: Boolean, error: Boolean = false): JSONObject {
        val approved = data.put("ok", !error)
        // Older clients may ignore structuredContent. Mirror only the already-filtered projection;
        // never format the query definition, local reading or journal row into a content item.
        val caption = tr(if (error) S.private_mcp_unavailable else S.private_mcp_check_state)
        return JSONObject().put("isError", error)
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", caption + "\n" + approved)))
            .put("structuredContent", approved).apply { if (modern) put("resultType", "complete") }
    }

    /** Only after real HTTP or PublicOAuth auth. This branch cannot reach any legacy tool, image or task handler. */
    fun handle(server: ApiServer, r: ApiServer.Req): ApiServer.Resp {
        val token = r.auth?.token
        val pairing = r.publicGrantId
        if (!r.viaPublic || token?.privateQueriesOnly != true || pairing.isNullOrBlank())
            return ApiServer.Resp.err(403, "SCOPE_DENIED", "Private query pairing required.")
        val m = runCatching { JSONObject(r.bodyText.trim()) }.getOrElse {
            return ApiServer.Resp.json(McpProtocol.jsonRpcError(null, -32600, "A single MCP request is required."), 400)
        }
        val id = m.opt("id")
        if (id == null || id == JSONObject.NULL) return ApiServer.Resp(202, "text/plain", ByteArray(0))
        val method = m.optString("method")
        val modern = McpProtocol.isModernRequest(r, m)
        if (modern) McpProtocol.validateModern(r, m, id)?.let { (status, err) -> return ApiServer.Resp.json(err, status) }
        if (m.opt("jsonrpc") != "2.0" || id !is String && id !is Number)
            return ApiServer.Resp.json(McpProtocol.jsonRpcError(null, -32600, "Invalid MCP request."), 400)
        r.admit(HttpAdmission.Lane.NORMAL)?.let { return it }
        val p = m.optJSONObject("params") ?: JSONObject()
        val instructions = tr(S.private_mcp_instructions)
        val info = JSONObject().put("name", "agent-vscreen").put("version", BuildConfig.VERSION_NAME)
        val caps = JSONObject().put("tools", JSONObject().put("listChanged", false))
        val caller = DeferredCaller(r)
        if (caller.liveToken() == null || PublicOAuth.privatePeer(token.id) != PrivatePeer(token.id, pairing))
            return ApiServer.Resp.err(403, "SCOPE_DENIED", "Private query pairing required.")
        fun complete(j: JSONObject) = j.apply { if (modern) put("resultType", "complete") }

        val result = when (method) {
            "initialize" -> {
                if (modern) return ApiServer.Resp.json(McpProtocol.jsonRpcError(id, -32601, "Use server/discover."))
                val version = p.optString("protocolVersion").takeIf { it in McpProtocol.LEGACY_VERSIONS }
                    ?: McpProtocol.LEGACY_VERSIONS.first()
                JSONObject().put("protocolVersion", version).put("serverInfo", info).put("capabilities", caps).put("instructions", instructions)
            }
            "server/discover" -> complete(JSONObject().put("supportedVersions", JSONArray(McpProtocol.SUPPORTED_VERSIONS))
                .put("_meta", JSONObject().put(McpProtocol.META_SERVER_INFO, info))
                .put("capabilities", caps).put("instructions", instructions).put("ttlMs", 0))
            "ping" -> complete(JSONObject())
            "tools/list" -> complete(JSONObject().put("tools", descriptors()).apply { if (modern) put("ttlMs", 0) })
            "resources/list" -> complete(JSONObject().put("resources", JSONArray()))
            "prompts/list" -> complete(JSONObject().put("prompts", JSONArray()))
            "tools/call" -> {
                val name = p.optString("name")
                val names = when (name) {
                    LIST -> emptySet()
                    REQUEST -> setOf("query_id", "request_id")
                    RESULT -> setOf("run_id")
                    else -> return ApiServer.Resp.json(McpProtocol.jsonRpcError(id, -32602, "Tool not available for this pairing."))
                }
                val args = parseArgs(p, names)
                    ?: return ApiServer.Resp.json(McpProtocol.jsonRpcError(id, -32602, "Invalid private tool arguments."))
                val peer = PrivatePeer(token.id, pairing)
                val reply = runCatching {
                    val broker = PrivateQueries.broker(server.ctxFiles())
                    if (name == LIST) {
                        JSONObject().put("queries", JSONArray(broker.directory(peer).map {
                            JSONObject().put("query_id", it.id).put("name", it.name)
                        }))
                    } else {
                        val status = if (name == REQUEST) broker.offer(peer, args.getValue("query_id"), args.getValue("request_id")) {
                            caller.liveToken() != null
                        } else broker.status(peer, args.getValue("run_id"))
                        status.state?.let { s ->
                            JSONObject().put("run_id", status.id).put("state", s.name.lowercase(java.util.Locale.ROOT))
                                .put("result_available", status.value != null).put("awaiting_phone_share", status.waitingShare)
                                .apply { if (name == RESULT) status.value?.let { put("result", JSONObject().put("number", it.number).put("unit", it.unit)) } }
                        }
                    }
                }.getOrNull()
                // Revocation wins even when it raced journal I/O or response construction. No separate replay store.
                if (reply == null || caller.liveToken() == null || PublicOAuth.privatePeer(token.id) != peer)
                    wire(JSONObject().put("code", "UNAVAILABLE"), modern, true)
                else wire(reply, modern)
            }
            else -> return ApiServer.Resp.json(McpProtocol.jsonRpcError(id, -32601, "Method not available for this pairing."))
        }
        val headers = if (method == "initialize") mapOf("Mcp-Session-Id" to java.util.UUID.randomUUID().toString()) else emptyMap()
        return ApiServer.Resp.json(McpProtocol.jsonRpcResult(id, result), headers = headers)
    }
}

// ── Private query authorization and durable run states ──

/** Only these opaque IDs, dates and states survive a process. Not the selected field, the answer or OAuth material. */
internal enum class PrivateRunState { QUEUED, NOT_RUN, ATTEMPTED, CHECKED, UNKNOWN }
internal data class PrivateRunRecord(
    val id: String, val peer: String, val query: String, val createdAt: Long, val updatedAt: Long, val state: PrivateRunState,
)
internal val privateId = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

internal class PrivateQueryJournal(file: File) {
    private val atomic = AtomicFile(file)
    fun load(): List<PrivateRunRecord> {
        val raw = try { atomic.openRead().use { stream ->
            val bytes = ByteArray(MAX_BYTES + 1)
            var count = 0
            while (count < bytes.size) {
                val n = stream.read(bytes, count, bytes.size - count)
                if (n < 0) break
                count += n
            }
            bytes.copyOf(count)
        } }
        catch (e: FileNotFoundException) {
            if (atomic.baseFile.exists() || File(atomic.baseFile.path + ".bak").exists() ||
                File(atomic.baseFile.path + ".new").exists()) throw e
            return emptyList()
        }
        require(raw.size <= MAX_BYTES)
        val root = JSONObject(String(raw, Charsets.UTF_8))
        require(root.keys().asSequence().toSet() == setOf("version", "runs") && root.get("version") == 1)
        val runs = root.getJSONArray("runs")
        require(runs.length() <= MAX_ROWS)
        return List(runs.length()) { index ->
            runs.getJSONObject(index).let { o ->
                require(o.keys().asSequence().toSet() == setOf("id", "peer", "query", "created", "updated", "state"))
                val created = o.long("created")
                val updated = o.long("updated")
                PrivateRunRecord(o.getString("id"), o.getString("peer"), o.getString("query"), created, updated,
                    PrivateRunState.valueOf(o.getString("state"))).also {
                    require(privateId.matches(it.id) && privateId.matches(it.query) && Tokens.isPrivateQueryId(it.peer))
                    require(it.createdAt > 0 && it.updatedAt >= it.createdAt)
                }
            }
        }.also { require(it.map(PrivateRunRecord::id).distinct().size == it.size) }
    }

    private fun JSONObject.long(key: String): Long = when (val n = get(key)) {
        is Int -> n.toLong()
        is Long -> n
        else -> error("invalid date")
    }

    fun write(rows: List<PrivateRunRecord>) {
        require(rows.size <= MAX_ROWS)
        val runs = JSONArray(rows.map {
            JSONObject().put("id", it.id).put("peer", it.peer).put("query", it.query).put("created", it.createdAt)
                .put("updated", it.updatedAt).put("state", it.state.name)
        })
        val bytes = JSONObject().put("version", 1).put("runs", runs).toString().toByteArray()
        require(bytes.size <= MAX_BYTES)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
            // AtomicFile logs some replacement failures instead of throwing. Do not perform UI work on unverified evidence.
            check(load() == rows)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
    }
    companion object {
        const val MAX_ROWS = 128
        private const val MAX_BYTES = 80 * 1024
    }
}

internal data class PrivatePeer(val token: String, val pairing: String)
internal data class PrivateEndpoint(
    val peer: PrivatePeer, val id: String, val query: String, val serial: Long, val output: Int,
    val issuedTick: Long, val issuedWall: Long, val appBuild: PrivateAppBuild,
)
internal data class PrivateAppBuild(val version: Long, val installedAt: Long)
internal data class PrivateDirectoryEntry(val id: String, val name: String)
internal data class PrivateNumber(val number: Double, val unit: String)
internal data class PrivateStatus(val id: String, val state: PrivateRunState?, val value: PrivateNumber? = null, val waitingShare: Boolean = false)
internal data class PrivatePhoneRun(
    val record: PrivateRunRecord, val item: LocalQuery, val output: Int, val preview: PrivateNumber?,
)
internal data class PrivatePhoneState(
    val endpoints: List<PrivateEndpoint>, val pending: List<PrivatePhoneRun>, val records: List<PrivateRunRecord>,
)
internal data class PrivateExecution(val id: String, val item: LocalQuery, val output: Int)

/**
 * A process-local delegation is never resumed after restart. It binds one pairing, revision and numeric output.
 * No RPC calls the execution function: these APIs only offer a request and collect the phone's explicit decision.
 * A write-ahead state is durable before foreground phone UI is allowed to inspect the selected page.
 */
internal class PrivateQueryBroker(
    private val journal: PrivateQueryJournal,
    private val lookup: (String) -> LocalQuery?,
    private val pairingLive: (PrivatePeer) -> Boolean,
    private val installed: (String) -> PrivateAppBuild?,
    private val mono: () -> Long = Clock::monoMs,
    private val wall: () -> Long = Clock::wallMs,
) {
    private class Endpoint(val key: PrivateEndpoint, val requestIds: MutableMap<String, String> = LinkedHashMap())
    private class Run(
        val endpoint: Endpoint,
        val tick: Long,
        val callerLive: () -> Boolean,
        var started: Long? = null,
        var checked: Long? = null,
        var preview: PrivateNumber? = null,
        var published: PrivateNumber? = null,
        var released: Long? = null,
    )

    private val endpoints = LinkedHashMap<String, Endpoint>()
    private val runs = LinkedHashMap<String, Run>()
    private var failed = false
    private var rows: List<PrivateRunRecord> = try {
        val saved = journal.load()
        saved.map {
            when (it.state) {
                PrivateRunState.QUEUED -> it.end(PrivateRunState.NOT_RUN)
                PrivateRunState.ATTEMPTED -> it.end(PrivateRunState.UNKNOWN)
                else -> it
            }
        }.also { recovered -> if (recovered != saved) journal.write(recovered) }
    } catch (_: Exception) {
        failed = true
        emptyList()
    }

    private fun PrivateRunRecord.end(state: PrivateRunState) = copy(state = state, updatedAt = maxOf(updatedAt, wall()))
    private fun health() { check(!failed) }
    private fun save(next: List<PrivateRunRecord>) {
        try { journal.write(next); rows = next }
        catch (err: Exception) { failed = true; endpoints.clear(); runs.clear(); throw err }
    }
    private fun stage(id: String, next: PrivateRunState) {
        val prior = rows.single { it.id == id }
        save(rows.map { if (it === prior) prior.end(next) else it })
    }
    private fun within(from: Long, duration: Long, now: Long = mono()): Boolean = now >= from && now - from < duration
    private fun boundItem(end: PrivateEndpoint): LocalQuery? =
        lookup(end.query)?.takeIf {
            it.serial == end.serial && it.current.outputs.getOrNull(end.output)?.numeric == true &&
                installed(it.pkg) == end.appBuild
        }
    private fun inScope(end: PrivateEndpoint): Boolean =
        within(end.issuedTick, GRANT_MS) && within(end.issuedWall, GRANT_MS, wall()) && pairingLive(end.peer)
    private fun activeRun(run: Run): Boolean = inScope(run.endpoint.key) && run.callerLive() &&
        within(run.tick, REQUEST_MS) && run.started?.let { within(it, EXECUTE_MS) } != false

    private fun remove(end: Endpoint) {
        val runIds = end.requestIds.values.toSet()
        val updated = rows.map {
            if (it.id !in runIds) it else when (it.state) {
                PrivateRunState.QUEUED -> it.end(PrivateRunState.NOT_RUN)
                PrivateRunState.ATTEMPTED -> it.end(PrivateRunState.UNKNOWN)
                else -> it
            }
        }
        if (updated != rows) save(updated)
        endpoints.remove(end.key.id)
        runIds.forEach(runs::remove)
    }
    private fun sweep() {
        health()
        endpoints.values.toList().filterNot { inScope(it.key) && boundItem(it.key) != null }.forEach(::remove)
        val updated = rows.map { row ->
            val run = runs[row.id] ?: return@map row
            when (row.state) {
                PrivateRunState.QUEUED -> if (activeRun(run)) row else row.end(PrivateRunState.NOT_RUN)
                PrivateRunState.ATTEMPTED -> if (activeRun(run)) row else row.end(PrivateRunState.UNKNOWN)
                PrivateRunState.CHECKED -> row.also {
                    if (run.checked?.let { within(it, PREVIEW_MS) } != true) run.preview = null
                    if (run.released?.let { within(it, RESULT_MS) } != true) run.published = null
                }
                else -> row
            }
        }
        if (updated != rows) save(updated)
    }

    @Synchronized fun allow(peer: PrivatePeer, item: LocalQuery, output: Int): PrivateEndpoint? {
        sweep()
        if (!pairingLive(peer) || !Tokens.isPrivateQueryId(peer.token) || item.current.outputs.getOrNull(output)?.numeric != true ||
            lookup(item.id)?.serial != item.serial) return null
        val build = installed(item.pkg) ?: return null
        endpoints.values.firstOrNull {
            it.key.peer == peer && it.key.query == item.id && it.key.serial == item.serial && it.key.output == output
        }?.let { return it.key }
        if (endpoints.size >= MAX_ENDPOINTS) return null
        return PrivateEndpoint(peer, UUID.randomUUID().toString(), item.id, item.serial, output, mono(), wall(), build).also {
            endpoints[it.id] = Endpoint(it)
        }
    }
    @Synchronized fun revoke(endpoint: String) {
        health()
        endpoints[endpoint]?.let(::remove)
    }
    @Synchronized fun stop() {
        if (failed) return
        val updated = rows.map {
            when (it.state) {
                PrivateRunState.QUEUED -> it.end(PrivateRunState.NOT_RUN)
                PrivateRunState.ATTEMPTED -> it.end(PrivateRunState.UNKNOWN)
                else -> it
            }
        }
        endpoints.clear()
        runs.clear()
        if (updated != rows) save(updated)
    }
    @Synchronized fun directory(peer: PrivatePeer): List<PrivateDirectoryEntry> {
        sweep()
        if (!pairingLive(peer)) return emptyList()
        return endpoints.values.filter { it.key.peer == peer }.mapNotNull { end ->
            boundItem(end.key)?.let { PrivateDirectoryEntry(end.key.id, it.name) }
        }
    }
    @Synchronized fun offer(peer: PrivatePeer, endpoint: String, request: String, callerLive: () -> Boolean): PrivateStatus {
        sweep()
        val end = endpoints[endpoint]?.takeIf { it.key.peer == peer && callerLive() } ?: return PrivateStatus("", null)
        end.requestIds[request]?.let { return status(peer, it) }
        if (end.requestIds.size >= MAX_REQUESTS || rows.count { it.state == PrivateRunState.QUEUED || it.state == PrivateRunState.ATTEMPTED } >= MAX_PENDING ||
            end.requestIds.values.any { id -> rows.any { it.id == id && it.state in inProgress } })
            return PrivateStatus("", null)
        val id = UUID.randomUUID().toString()
        val now = wall()
        require(now > 0L)
        val row = PrivateRunRecord(id, peer.token, end.key.query, now, now, PrivateRunState.QUEUED)
        val next = if (rows.size == PrivateQueryJournal.MAX_ROWS) {
            val drop = rows.first { it.state !in inProgress }
            rows.filterNot { it === drop }
        } else rows
        save(next + row)
        end.requestIds[request] = id
        // If the rolling journal drops a finished record, the request ID remains a tombstone until the grant is gone.
        runs.keys.retainAll(rows.mapTo(HashSet(), PrivateRunRecord::id))
        runs[id] = Run(end, mono(), callerLive)
        return PrivateStatus(id, row.state)
    }
    @Synchronized fun status(peer: PrivatePeer, id: String): PrivateStatus {
        sweep()
        val run = runs[id]?.takeIf { it.endpoint.key.peer == peer } ?: return PrivateStatus("", null)
        val row = rows.firstOrNull { it.id == id } ?: return PrivateStatus("", null)
        return PrivateStatus(id, row.state, run.published, run.preview != null)
    }
    @Synchronized fun phone(): PrivatePhoneState {
        sweep()
        val pending = rows.mapNotNull { row ->
            val run = runs[row.id] ?: return@mapNotNull null
            if (row.state !in inProgress && run.preview == null) return@mapNotNull null
            boundItem(run.endpoint.key)?.let { PrivatePhoneRun(row, it, run.endpoint.key.output, run.preview) }
        }
        return PrivatePhoneState(endpoints.values.map { it.key }, pending, rows.takeLast(64).asReversed())
    }
    /** Foreground phone UI only. Never infer approval from age, client requests or prior rows. */
    @Synchronized fun begin(id: String): PrivateExecution? {
        sweep()
        val row = rows.firstOrNull { it.id == id && it.state == PrivateRunState.QUEUED } ?: return null
        val run = runs[id]?.takeIf(::activeRun) ?: return null
        val item = boundItem(run.endpoint.key) ?: return null
        stage(row.id, PrivateRunState.ATTEMPTED)
        run.started = mono()
        return PrivateExecution(id, item, run.endpoint.key.output)
    }
    @Synchronized fun canProceed(id: String): Boolean {
        return !failed && rows.any { it.id == id && it.state == PrivateRunState.ATTEMPTED } &&
            runs[id]?.let { activeRun(it) && boundItem(it.endpoint.key) != null } == true
    }
    @Synchronized fun finish(id: String, outcome: QueryRun) {
        sweep()
        if (!canProceed(id)) return
        val run = runs.getValue(id)
        val read = (outcome as? QueryRun.Read)?.value
        val rule = boundItem(run.endpoint.key)?.current?.outputs?.getOrNull(run.endpoint.key.output)
        val parsed = read?.let { FieldValue.parse(it.value) }
        val number = parsed?.number
        if (number != null && rule != null && rule.numeric && read.label == rule.label && parsed.unit == rule.unit &&
            Clock.recentWallStamp(read.checkedAt, wall(), EXECUTE_MS)) {
            stage(id, PrivateRunState.CHECKED)
            run.preview = PrivateNumber(number, parsed.unit)
            run.checked = mono()
        } else {
            val state = if (outcome is QueryRun.Halt && outcome.dispatched == 0 && outcome.code != "QUERY_FAILED")
                PrivateRunState.NOT_RUN else PrivateRunState.UNKNOWN
            stage(id, state)
        }
    }
    @Synchronized fun deny(id: String) {
        sweep()
        val run = runs[id] ?: return
        when (rows.singleOrNull { it.id == id }?.state) {
            PrivateRunState.QUEUED -> stage(id, PrivateRunState.NOT_RUN)
            PrivateRunState.ATTEMPTED -> stage(id, PrivateRunState.UNKNOWN)
            else -> Unit
        }
        run.preview = null
        run.published = null
    }
    /** A second human decision checks the exact finite number locally, after the live read. */
    @Synchronized fun publish(id: String, reviewed: PrivateNumber): Boolean {
        sweep()
        val run = runs[id]?.takeIf { it.callerLive() } ?: return false
        if (run.preview != reviewed || rows.none { it.id == id && it.state == PrivateRunState.CHECKED }) return false
        run.published = reviewed
        run.preview = null
        run.released = mono()
        return true
    }
    companion object {
        const val GRANT_MS = 30L * 60_000L
        const val REQUEST_MS = 5L * 60_000L
        const val EXECUTE_MS = 45_000L
        const val PREVIEW_MS = 90_000L
        const val RESULT_MS = 90_000L
        private const val MAX_ENDPOINTS = 16
        private const val MAX_REQUESTS = 5
        private const val MAX_PENDING = 4
        private val inProgress = setOf(PrivateRunState.QUEUED, PrivateRunState.ATTEMPTED)
    }
}

internal object PrivateQueries {
    private var holder: Pair<File, PrivateQueryBroker>? = null
    @Synchronized fun broker(ctx: Context): PrivateQueryBroker {
        val app = ctx.applicationContext
        val file = File(app.noBackupFilesDir, "vscreen-private-runs.json")
        holder?.takeIf { it.first == file }?.let { return it.second }
        return PrivateQueryBroker(
            PrivateQueryJournal(file),
            { id -> LocalQueries.list(app).firstOrNull { it.id == id } },
            { peer -> PublicAccess.enabled && PublicOAuth.privatePeer(peer.token) == peer },
            { pkg ->
                runCatching {
                    @Suppress("DEPRECATION")
                    val info = app.packageManager.getPackageInfo(pkg, 0)
                    PrivateAppBuild(info.longVersionCode, info.lastUpdateTime).takeIf { it.installedAt > 0 }
                }.getOrNull()
            },
        ).also { holder = file to it }
    }
    @Synchronized fun stop() { runCatching { holder?.second?.stop() } }
}
