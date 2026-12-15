package com.kilon.agentvscreen.api

import android.content.pm.PackageInfo
import com.kilon.agentvscreen.cmd.FieldRule
import com.kilon.agentvscreen.cmd.LocalQueries
import com.kilon.agentvscreen.cmd.QueryReading
import com.kilon.agentvscreen.cmd.QueryRun
import com.kilon.agentvscreen.host.Audit
import com.kilon.agentvscreen.host.PublicAccess
import com.kilon.agentvscreen.host.StrongConfirm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

/** Exercises production PublicServer/OAuth/StrongConfirm decision/MCP paths with isolated synthetic identities. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PrivateQueryMcpTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val base = "https://private-query.test"
    private val resource = "$base/mcp"
    private val bridge = "synthetic-test-bridge"
    private val wall = 1_800_000_000_000L
    private val pkg = "com.example.syntheticlibrary"
    private val numeric = FieldRule("$pkg/.List", "Room", "Window seats", true, "个")
    private lateinit var local: ApiServer
    private lateinit var pub: PublicServer
    private lateinit var store: File
    private var wakes = 0
    private data class Credential(val client: String, val peer: PrivatePeer?, val token: Tokens.Token, val bearer: String, val refresh: String)
    @Before fun setup() {
        ApiConfig.init(ctx)
        Tokens.init(ctx)
        Audit.init(ctx)
        StrongConfirm.resetForTests(File(ctx.filesDir, "approvals-test.json"))
        StrongConfirm.postNotification = false
        StrongConfirm.clock = { wall }
        store = File(ctx.filesDir, "oauth-private-test.json")
        PublicOAuth.resetForTests(store)
        PublicOAuth.clock = { wall }
        PublicOAuth.deviceSecureCheck = { true }
        PublicAccess.resetForTests()
        PublicAccess.clock = { wall }
        PublicAccess.startServerOnEnable = false
        PublicAccess.postNotifications = false
        PublicAccess.enable(ctx)
        local = ApiServer(ctx)
        local.failLimiter.sleepFn = {}
        pub = PublicServer(ctx, local, { bridge }, { base }, { wakes++ })
        shadowOf(ctx.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            setLongVersionCode(1L)
            lastUpdateTime = wall
        })
    }
    @After fun finish() {
        pub.stop()
        PrivateQueries.stop()
        PublicAccess.resetForTests()
        PublicOAuth.resetForTests()
        StrongConfirm.resetForTests()
    }
    private fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") {
        (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8")
    }
    private fun req(method: String, path: String, body: String = "", headers: Map<String, String> = emptyMap()): ApiServer.Req =
        ApiServer.Req(method, path, HttpCore.parseForm(path.substringAfter('?', "")),
            mapOf("host" to "private-query.test", "x-avs-public" to bridge, "x-avs-public-src" to "198.51.100.9") + headers,
            body.toByteArray()).apply { peer = InetAddress.getLoopbackAddress() }
    private fun json(resp: ApiServer.Resp): JSONObject = JSONObject(String(resp.body))
    private fun pair(level: String, priorClient: String? = null): Credential {
        val redirect = "http://127.0.0.1:6274/cb"
        val client = priorClient ?: pub.route(req("POST", "/oauth/register", JSONObject()
            .put("client_name", "Synthetic query client").put("redirect_uris", JSONArray().put(redirect))
            .put("grant_types", JSONArray(listOf("authorization_code", "refresh_token")))
            .put("response_types", JSONArray().put("code")).put("token_endpoint_auth_method", "none")
            .put("application_type", "native").toString())).let {
            assertEquals(201, it.status)
            json(it).getString("client_id")
        }
        val verifier = "j".repeat(64)
        val auth = pub.route(req("GET", "/oauth/authorize?" + form(
            "response_type" to "code", "client_id" to client, "redirect_uri" to redirect,
            "code_challenge" to PublicOAuth.pkceS256Challenge(verifier), "code_challenge_method" to "S256",
            "scope" to if (level == Tokens.FREE) "operate" else "look", "resource" to resource,
        )))
        assertEquals(200, auth.status)
        val pending = checkNotNull(PublicOAuth.latestPendingPairingForTests())
        val claimed = PublicOAuth.claimPairingByCode(ctx, pending.code, openActivity = false, postNotify = false) as PublicOAuth.ClaimResult.Opened
        val review = checkNotNull(StrongConfirm.byId(claimed.confirmId))
        assertTrue(Tokens.PRIVATE_QUERIES in review.selectableScopes)
        assertFalse(StrongConfirm.approve(ctx, claimed.confirmId, StrongConfirm.BY_HOLD, level))
        assertTrue(StrongConfirm.approve(ctx, claimed.confirmId, StrongConfirm.BY_BIOMETRIC, level))
        val location = json(pub.route(req("GET", "/oauth/authorize/status?id=" + pending.id))).getString("redirect_uri")
        val code = HttpCore.parseForm(URI(location).rawQuery)["code"]!!.single()
        val token = pub.route(req("POST", "/oauth/token", form("grant_type" to "authorization_code", "code" to code,
            "redirect_uri" to redirect, "client_id" to client, "code_verifier" to verifier, "resource" to resource)))
        assertEquals(200, token.status)
        val body = json(token)
        val bearer = body.getString("access_token")
        val access = checkNotNull(PublicOAuth.validateAccessToken(bearer, resource))
        assertEquals(level == Tokens.PRIVATE_QUERIES, access.token.privateQueriesOnly)
        return Credential(client, PublicOAuth.privatePeer(access.token.id), access.token, bearer, body.getString("refresh_token"))
    }
    private fun rpc(cred: Credential, method: String, p: JSONObject? = null, modern: Boolean = false,
                    headers: Map<String, String> = emptyMap()): ApiServer.Resp {
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).apply { if (p != null) put("params", p) }
        val mode = if (modern) mapOf("mcp-protocol-version" to McpProtocol.MODERN_VERSION, "mcp-method" to method) else emptyMap()
        return pub.route(req("POST", "/mcp", payload.toString(), mode + headers + mapOf("authorization" to "Bearer " + cred.bearer)))
    }
    private fun call(cred: Credential, name: String, args: JSONObject = JSONObject(), modern: Boolean = true) =
        json(rpc(cred, "tools/call", JSONObject().put("name", name).put("arguments", args), modern))
    private fun data(response: JSONObject) = response.getJSONObject("result").getJSONObject("structuredContent")
    private fun offer(cred: Credential, query: String, request: String = UUID.randomUUID().toString(), modern: Boolean = true) =
        data(call(cred, PrivateQueryMcp.REQUEST, JSONObject().put("query_id", query).put("request_id", request), modern))
    private fun check(cred: Credential, run: String, modern: Boolean = true) =
        data(call(cred, PrivateQueryMcp.RESULT, JSONObject().put("run_id", run), modern))
    private fun give(cred: Credential, name: String = "Fixture catalogue secret label") =
        checkNotNull(PrivateQueries.broker(ctx).allow(checkNotNull(cred.peer),
            LocalQueries.create(ctx, name, pkg, "a".repeat(64), emptyList(), listOf(numeric)), 0))

    @Test fun actualProtectedMcpLegacyAndModernDiscoverOnlyStaticPrivateToolsWithoutWake() {
        val restricted = pair(Tokens.PRIVATE_QUERIES)
        val normal = pair(Tokens.FREE)
        val granted = give(restricted)
        assertEquals(0, wakes)
        val legacy = json(rpc(restricted, "initialize", JSONObject().put("protocolVersion", "2025-06-18"))).getJSONObject("result")
        assertEquals("2025-06-18", legacy.getString("protocolVersion"))
        val discover = json(rpc(restricted, "server/discover", modern = true)).getJSONObject("result")
        assertEquals(0, discover.getInt("ttlMs"))
        assertFalse(discover.has("cacheScope"))
        assertFalse(discover.getJSONObject("capabilities").has("extensions"))
        listOf(false, true).forEach {
            val response = rpc(restricted, "tools/list", modern = it)
            val raw = String(response.body)
            val list = JSONObject(raw).getJSONObject("result").getJSONArray("tools")
            assertEquals(listOf(PrivateQueryMcp.LIST, PrivateQueryMcp.REQUEST, PrivateQueryMcp.RESULT),
                List(list.length()) { i -> list.getJSONObject(i).getString("name") })
            assertFalse(raw.contains(granted.id) || raw.contains("Fixture catalogue") || raw.contains("vscreen_launch"))
            val http = ByteArrayOutputStream()
            HttpCore.writeResponse(http, response, "test")
            assertTrue(String(http.toByteArray()).contains("\r\nCache-Control: no-store\r\n"))
        }
        val only = data(call(restricted, PrivateQueryMcp.LIST)).getJSONArray("queries").getJSONObject(0)
        assertEquals(setOf("query_id", "name"), only.keys().asSequence().toSet())
        assertEquals(granted.id, only.getString("query_id"))
        assertEquals(0, wakes)
        val general = json(rpc(normal, "tools/list", modern = true)).getJSONObject("result")
        assertEquals("public", general.getString("cacheScope"))
        assertFalse(general.toString().contains(PrivateQueryMcp.LIST))
        assertTrue(call(normal, PrivateQueryMcp.LIST).has("error"))
    }

    @Test fun oneOAuthClientTwoPairingsCannotReadEachOtherAndNoResultUntilPhoneConfirmsBothSteps() {
        val first = pair(Tokens.PRIVATE_QUERIES)
        val second = pair(Tokens.PRIVATE_QUERIES, first.client)
        assertNotEquals(first.peer, second.peer)
        val e = give(first)
        assertEquals(0, data(call(second, PrivateQueryMcp.LIST)).getJSONArray("queries").length())
        assertEquals("UNAVAILABLE", offer(second, e.id).getString("code"))
        val nonce = UUID.randomUUID().toString()
        val r = offer(first, e.id, nonce, modern = false)
        val id = r.getString("run_id")
        assertEquals("queued", r.getString("state"))
        assertEquals(id, offer(first, e.id, nonce).getString("run_id"))
        assertEquals("UNAVAILABLE", check(second, id).getString("code"))
        val broker = PrivateQueries.broker(ctx)
        assertNotNull(broker.begin(id)) // Simulates the foreground phone decision, never a client RPC.
        assertEquals("attempted", check(first, id).getString("state"))
        broker.finish(id, QueryRun.Read(QueryReading(numeric.label, "18个", com.kilon.agentvscreen.core.Clock.wallMs(), "ocr"), 0))
        assertTrue(check(first, id).getBoolean("awaiting_phone_share"))
        assertFalse(check(first, id).has("result"))
        assertTrue(broker.publish(id, PrivateNumber(18.0, "个")))
        assertFalse(offer(first, e.id, nonce).has("result"))
        assertTrue(offer(first, e.id, nonce).getBoolean("result_available"))
        val legacy = call(first, PrivateQueryMcp.RESULT, JSONObject().put("run_id", id), modern = false)
        val actual = data(legacy).getJSONObject("result")
        val payload = legacy.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
        assertEquals(data(legacy).toString(), JSONObject(payload.substringAfter('\n')).toString())
        assertEquals(setOf("number", "unit"), actual.keys().asSequence().toSet())
        assertEquals(18.0, actual.getDouble("number"), 0.0)
        assertFalse(check(first, id).toString().contains("Window seats"))
        Tokens.revoke(first.token.id)
        assertEquals(401, rpc(first, "tools/list", modern = true).status)
        assertEquals(200, rpc(second, "tools/list", modern = true).status)
    }

    @Test fun scopedPairingRefusesLegacyCommandTaskShotOtherTransportsAndMalformedRequests() {
        val key = pair(Tokens.PRIVATE_QUERIES)
        val args = JSONObject().put("query_id", UUID.randomUUID().toString()).put("request_id", UUID.randomUUID().toString())
        listOf("vscreen", "vscreen_look", "vscreen_act", "vscreen_launch", "vscreen_tasks", "vscreen_ask", "vscreen_stop").forEach {
            assertTrue(call(key, it, JSONObject().put("command", "look")).has("error"))
        }
        assertTrue(json(rpc(key, "tasks/list")).has("error"))
        assertEquals(404, pub.route(req("GET", "/v2/shot/unused", headers = mapOf("authorization" to "Bearer " + key.bearer))).status)
        val bad = local.route(req("POST", "/v2/run", "{}",
            headers = mapOf("host" to "127.0.0.1", "authorization" to "Bearer " + key.bearer, "x-vscreen-session" to "manual")))
        assertEquals(401, bad.status)
        assertEquals("BAD_TOKEN", json(bad).getString("code"))
        assertEquals(400, rpc(key, "tools/call", JSONObject().put("name", PrivateQueryMcp.REQUEST)
            .put("arguments", args), modern = true, headers = mapOf("mcp-name" to PrivateQueryMcp.LIST)).status)
        assertTrue(call(key, PrivateQueryMcp.REQUEST, args.put("session", "manual")).has("error"))
        args.remove("session")
        assertTrue(call(key, PrivateQueryMcp.REQUEST, args.put("request_id", 123)).has("error"))
        val auth = mapOf("authorization" to "Bearer " + key.bearer, "accept" to "text/event-stream")
        val batch = JSONArray().put(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call"))
        assertEquals(400, pub.route(req("POST", "/mcp", batch.toString(), auth)).status)
        assertEquals(202, pub.route(req("POST", "/mcp",
            """{"jsonrpc":"2.0","method":"tools/call","params":{"name":"vscreen_private_request"}}""", auth)).status)
        assertTrue(PrivateQueries.broker(ctx).phone().records.isEmpty())
    }

    @Test fun pairingNeverWidensAndCredentialPartitionsDoNotLoadInAnOlderReader() {
        val normal = pair(Tokens.FREE)
        val restricted = pair(Tokens.PRIVATE_QUERIES)
        for (scope in listOf(Tokens.FREE, Tokens.FREE_SYSTEM, Tokens.CAREFUL, Policy.CUSTOM)) Tokens.setLevel(restricted.token.id, scope)
        Tokens.setAct(restricted.token.id, Policy.OPERATE, Policy.Act.ALLOW)
        Tokens.trust(restricted.token.id, 100)
        val current = checkNotNull(Tokens.byId(restricted.token.id))
        assertEquals(Tokens.LOOK, current.level)
        assertFalse(current.trusted)
        val persisted = JSONObject(store.readText())
        val regular = persisted.getJSONObject("access_tokens")
        val scoped = persisted.getJSONObject("access_tokens_private_queries")
        assertFalse(regular.has(Tokens.sha256(restricted.bearer)))
        assertTrue(regular.has(Tokens.sha256(normal.bearer)))
        assertTrue(scoped.has(Tokens.sha256(restricted.bearer)))
        assertFalse(persisted.getJSONObject("refresh_tokens").has(Tokens.sha256(restricted.refresh)))
        assertFalse(persisted.getJSONArray("grants").toString().contains(restricted.token.id))
        PublicOAuth.initFile(store)
        assertTrue(checkNotNull(PublicOAuth.validateAccessToken(restricted.bearer, resource)).token.privateQueriesOnly)
        assertFalse(checkNotNull(PublicOAuth.validateAccessToken(normal.bearer, resource)).token.privateQueriesOnly)

        val olderProjection = JSONObject(store.readText())
        val legacyFile = File(ctx.filesDir, "older-oauth.json")
        listOf("access_tokens", "refresh_tokens", "grants").forEach { olderProjection.remove(it + "_private_queries") }
        legacyFile.writeText(olderProjection.toString())
        PublicOAuth.initFile(legacyFile)
        assertNull(PublicOAuth.validateAccessToken(restricted.bearer, resource))
        assertNotNull(PublicOAuth.validateAccessToken(normal.bearer, resource))
    }

    @Test fun realLoopbackHttpUsesNoStoreAndNeverReturnsAGeneralTool() {
        val key = pair(Tokens.PRIVATE_QUERIES)
        give(key)
        val port = java.net.ServerSocket(0).use { it.localPort }
        assertEquals(port, pub.start(port, 1))
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        val wire = java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(("POST /mcp HTTP/1.1\r\nHost: private-query.test\r\nX-AVS-Public: " + bridge +
                    "\r\nAuthorization: Bearer " + key.bearer + "\r\nContent-Type: application/json\r\n" +
                    "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n" + body).toByteArray())
                flush()
            }
            socket.getInputStream().bufferedReader().readText()
        }
        assertTrue(wire.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(wire.contains("\r\nCache-Control: no-store\r\n"))
        val response = JSONObject(wire.substringAfter("\r\n\r\n")).getJSONObject("result")
        assertTrue(response.toString().contains(PrivateQueryMcp.RESULT))
        assertFalse(response.toString().contains("Fixture catalogue") || response.toString().contains("vscreen_act"))
        assertEquals(0, wakes)
    }

    @Test fun refreshRetainsRestrictedPairingAndPublicOffErasesTemporaryGrants() {
        val key = pair(Tokens.PRIVATE_QUERIES)
        val e = give(key)
        val r = offer(key, e.id).getString("run_id")
        val refresh = pub.route(req("POST", "/oauth/token", form("grant_type" to "refresh_token",
            "refresh_token" to key.refresh, "client_id" to key.client, "resource" to resource)))
        assertEquals(200, refresh.status)
        val rotated = key.copy(bearer = json(refresh).getString("access_token"))
        assertEquals("queued", check(rotated, r).getString("state"))
        assertTrue(call(rotated, "vscreen_look").has("error"))
        PublicAccess.disable(ctx, "test")
        PublicAccess.enable(ctx)
        // The grant is gone; the request's last state is still this pairing's answer.
        assertEquals("not_run", check(rotated, r).getString("state"))
        assertEquals(0, data(call(rotated, PrivateQueryMcp.LIST)).getJSONArray("queries").length())
        assertEquals(PrivateRunState.NOT_RUN, PrivateQueries.broker(ctx).phone().records.single().state)
    }
}
