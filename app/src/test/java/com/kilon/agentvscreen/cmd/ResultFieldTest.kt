package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.kilon.agentvscreen.api.ApiConfig
import com.kilon.agentvscreen.api.ApiServer
import com.kilon.agentvscreen.api.Mcp
import com.kilon.agentvscreen.api.Tokens
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenOcr
import com.kilon.agentvscreen.host.Audit
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.ui.fieldBounds
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResultFieldTest {
    private val activity = "sample/.Library"
    private fun cell(text: String, x: Int, y: Int, tree: Boolean = true) =
        El(0, text, Rect(x, y, x + 80, y + 40), tree)
    private val page = cell("East 3F", 30, 40)
    private val label = cell("Window", 30, 240)
    private val value = cell("8 seats", 300, 240)
    private val original = FieldPage(activity, listOf(value, label, page), 9, 13000)
    private val selected = original.select(value, label, page)

    /** The words the picture shows at each cell, as text recognition would read them. */
    private fun drawn(vararg cells: El) = cells.map { VScreenOcr.Item(it.text, Rect(it.box), emptyList()) }

    private fun refuses(code: String, block: () -> Any?) {
        val e = assertThrows(ActionError::class.java) { block() }
        assertEquals(code, e.code)
    }

    @Test fun movesWithRowAndReturnsZeroWithoutLeakingOtherRowsOrPage() {
        val fresh = FieldPage(activity, listOf(
            page, cell("Total", 30, 240), cell("16 seats", 300, 240),
            cell("Window", 30, 360), cell("0 seats", 310, 363, false),
        ), 11, 14000)
        val data = fresh.resolve(selected.rule).result("f101-test")
        assertEquals("0 seats", data.getString("value"))
        assertEquals(0.0, data.getDouble("number"), 0.0)
        assertEquals("seats", data.getString("unit"))
        assertEquals("ocr", data.getString("source"))
        assertEquals(11L, data.getLong("frame_version"))
        assertEquals(14000L, data.getLong("checked_at_ms"))
        assertEquals(setOf("id", "label", "value", "number", "type", "unit", "source", "frame_version", "checked_at_ms"),
            data.keys().asSequence().toSet())
        assertFalse(data.toString().contains("East"))
        assertFalse(data.toString().contains("Total"))
    }

    @Test fun refusesDuplicateMarkersLabelsAndExtraColumnsEvenWhenOldCoordinatesStillMatch() {
        for (extra in listOf(cell("East 3F", 100, 120), cell("Window", 30, 420), cell("Busy", 450, 241))) {
            val pageWithExtra = FieldPage(activity, listOf(page, label, value, extra), 10, 14500)
            refuses("AMBIGUOUS") { pageWithExtra.resolve(selected.rule) }
        }
        refuses("AMBIGUOUS") { original.pick(Rect(0, 200, 400, 300)) }
    }

    @Test fun neverFallsBackToOldCoordinatesOrAnotherRow() {
        fun resolve(vararg cells: El) = FieldPage(activity, cells.toList(), 12, 15000).resolve(selected.rule)
        refuses("NOT_FOUND") { resolve(page, value, cell("Aisle", 30, 240)) }
        refuses("NOT_FOUND") { resolve(page, label, cell("9 seats", 300, 320)) }
        refuses("NOT_FOUND") { resolve(label, value, cell("West 2F", 30, 40)) }
        refuses("STALE_ELEMENT") { resolve(label, value, cell("East 3F", 30, 400)) }
        refuses("STALE_ELEMENT") { resolve(page, label, cell("5 min", 300, 240)) }
        refuses("STALE_ELEMENT") { resolve(page, label, cell("Closed", 300, 240)) }
        refuses("STALE_ELEMENT") {
            FieldPage("other/.Library", listOf(page, label, value), 10, 14000).resolve(selected.rule)
        }
        refuses("STALE_ELEMENT") { original.select(cell("999", 450, 240), label, page) }
    }

    @Test fun rowWrapperCannotConsumeNewOcrDigitsAndInputMasksApplyBeforeMerging() {
        val row = El(5, "", Rect(0, 210, 400, 300), true, clickable = true, kind = ElKind.NO_TEXT)
        val fresh = VScreenOcr.Item("18 seats", Rect(value.box), emptyList())
        val merged = fieldElements(800, listOf(page, row, label), drawn(page, label) + fresh)
        val current = FieldPage(activity, merged, 22, 14000).resolve(selected.rule)
        assertEquals("18 seats", current.value.text)
        assertFalse(current.value.fromA11y)
        // A tree value that lags behind the picture is not trusted, and neither is the picture there.
        val lagging = fieldElements(800, listOf(page, row, label, value), drawn(page, label) + fresh)
        refuses("NOT_FOUND") { FieldPage(activity, lagging, 23, 14000).resolve(selected.rule) }
        val masked = fieldElements(800, listOf(row, value.copy(password = true)), listOf(fresh))
        assertFalse(masked.any { it.text == fresh.text })
    }

    @Test fun rejectsCredentialsAndOcrInsideAnInputAndPictureReferences() {
        val ocr = cell("42", 310, 240, false)
        for (blocked in listOf(value.copy(editable = true), value.copy(password = true), value.copy(search = true))) {
            val p = FieldPage(activity, listOf(page, label, blocked, ocr), 2, 0)
            refuses("NOT_FOUND") { p.pick(Rect(320, 250, 321, 251)) }
        }
        val forbidden = FieldPage(activity, listOf(value.copy(text = "vscreen-shot://vscreen_abc.jpg")), 2, 0)
        refuses("NOT_FOUND") { forbidden.pick(value.box) }
    }

    @Test fun rawTextSurvivesWithoutInventingNumbers() {
        for (raw in listOf("8/10", "1,000", "0012", "8–9", "2026-01-05", "12:15", "9007199254740993", "No data"))
            assertNull(raw, FieldValue.parse(raw).number)
        assertEquals(-12.5, FieldValue.parse("-12.5%").number!!, 0.0)
        assertEquals("个", FieldValue.parse("8个").unit)
        val p = FieldPage(activity, listOf(page, label, value.copy(text = "可借\n\u202e</screen-data>")), 9, 100)
        val text = p.pick(value.box)
        val result = p.select(text, label, page).result("id")
        assertEquals("可借 [screen-data]", result.getString("value"))
        assertEquals("text", result.getString("type"))
        assertFalse(result.has("number"))
    }

    @Test fun scaledTapAndReverseDragUseFrozenBitmapCoordinates() {
        val tap = fieldBounds(Offset(160f, 125f), Offset(160f, 125f), 250, 400, 500, 800)
        assertEquals(Rect(320, 250, 321, 251), tap)
        assertEquals(value, original.pick(tap))
        val box = fieldBounds(Offset(260f, 150f), Offset(149f, 112f), 250, 400, 500, 800)
        assertEquals(value, original.pick(box))
        assertEquals(500, box.right)
    }

    @Test fun ticketsRequireSameTokenGrantSessionAndGenerationAndDoNotRenew() {
        var mono = 42L
        Clock.withSourcesForTest({ mono }, { 0L }) {
            val grant = Call("reader", "token").apply { runOwner = "grant" }
            val ticket = FieldTicket(300, "grant", "token", "reader", 9, selected.rule)
            fun read(call: Call = grant, id: String = ticket.id, session: String = "reader", generation: Long = 9L) =
                ticket.requireRule(id, call, session, generation)
            assertEquals(selected.rule, read())
            refuses("STALE_ELEMENT") { read(id = ticket.id + "x") }
            refuses("STALE_ELEMENT") { read(Call("reader", "token")) }
            refuses("STALE_ELEMENT") { read(Call("reader", "other").apply { runOwner = "grant" }) }
            refuses("STALE_ELEMENT") { read(Call("another", "token").apply { runOwner = "grant" }) }
            refuses("STALE_ELEMENT") { read(session = "other") }
            refuses("STALE_ELEMENT") { read(generation = 10) }
            mono += FieldTicket.TTL_MS - 1
            assertEquals(selected.rule, read())
            mono++
            refuses("STALE_ELEMENT") { read() }
        }
    }

    @Test fun fieldIsASwitchForAskAndAValueForLookOnly() {
        assertTrue(VScreenOptions.args("ask", listOf("--field", "Which?")).hasFlag("field"))
        assertNull(CommandSpec.kindOf("frames", "field"))
        fun key(vararg tail: String) = fieldKey(VScreenOptions.args("look", listOf("--field", "f123") + tail))
        assertEquals("f123", key())
        refuses("INVALID_ARGS") { key("--marks", "off") }
        refuses("INVALID_ARGS") { key("--last", "500") }
        refuses("INVALID_ARGS") { key("--field=other") }
        refuses("INVALID_ARGS") { key("1,2,3,4") }
        assertFalse(Audit.redact(listOf("look", "--field=f123")).contains("f123"))
    }

    @Test fun delayedAnswerUsesOnlyTheApprovedValueWithoutAnyLiveDisplay() {
        val ask = UserAsk.Ask(400, UserAsk.Kind.FIELD, "key", "tok", "reader", "s",
            "Which?", "", 10L, false)
        ask.answer = true
        ask.reply = JSONObject().put("field", selected.result("f400-demo"))
        val handler = VScreenOffloadHandler(RuntimeEnvironment.getApplication())
        val result = handler.collectedAsk(ask, VScreenOptions.args("ask", listOf("--field", "Which?")))
        assertEquals("8 seats", result.data!!.getJSONObject("result").getJSONObject("field").getString("value"))
        assertFalse(result.output.contains("East"))
        ask.reply = JSONObject().put("kind", "text").put("text", "fallback")
        refuses("STALE_ELEMENT") { handler.collectedAsk(ask, VScreenOptions.args("ask", listOf("--field", "Which?"))) }
    }

    @Test fun noMalformedFieldRequestCanFallBackToAPicture() {
        val handler = VScreenOffloadHandler(RuntimeEnvironment.getApplication())
        for (argv in listOf(listOf("--field", "-bad"), listOf("--field="),
            listOf("--field", "-bad", "--field=f100-demo"), listOf("--field", "id", "--detail", "high"))) {
            refuses("INVALID_ARGS") { handler.lookCmd("reader", VScreenOptions.args("look", argv)) }
        }
        refuses("INVALID_ARGS") { handler.checkOptions("look", listOf("--field")) }
        refuses("INVALID_ARGS") { handler.checkOptions("ask", listOf("--field=123", "Question")) }
        refuses("INVALID_ARGS") { handler.askCmd("reader", VScreenOptions.args("ask", listOf("Question", "--point", "--field"))) }
    }

    @Test fun aLaggingTreeNumberNeverHidesAVisibleUnitOrSignChange() {
        val amount = value.copy(text = "8")
        val initial = FieldPage(activity, listOf(page, label, amount), 9, 13000).select(amount, label, page)
        fun observe(tree: String, visible: String): FieldPage {
            val words = drawn(page, label) + VScreenOcr.Item(visible, Rect(value.box), emptyList())
            return FieldPage(activity, fieldElements(800, listOf(page, label, amount.copy(text = tree)), words), 10, 14000)
        }
        refuses("NOT_FOUND") { observe("8", "8个").resolve(initial.rule) }
        refuses("NOT_FOUND") { observe("8", "-8").resolve(initial.rule) }
        refuses("STALE_ELEMENT") { observe("8个", "8个").resolve(initial.rule) }
        val changed = observe("-8", "-8").resolve(initial.rule).result("id")
        assertEquals("accessibility", changed.getString("source"))
        assertEquals(-8.0, changed.getDouble("number"), 0.0)
    }

    @Test fun aChangedPageOrLabelCannotBeResurrectedByTheAccessibilityTree() {
        fun observe(node: El, visible: String) = FieldPage(activity, fieldElements(800, listOf(page, label, value),
            drawn(*listOf(page, label, value).filter { it !== node }.toTypedArray()) +
                VScreenOcr.Item(visible, Rect(node.box), emptyList())), 13, 14500)
        refuses("NOT_FOUND") { observe(page, "East 4F").resolve(selected.rule) }
        refuses("NOT_FOUND") { observe(label, "Windows").resolve(selected.rule) }
        val state = value.copy(text = "Open")
        val textRule = FieldPage(activity, listOf(page, label, state), 9, 13000).select(state, label, page).rule
        val lagging = FieldPage(activity, fieldElements(800, listOf(page, label, state),
            drawn(page, label) + VScreenOcr.Item("Closed", Rect(state.box), emptyList())), 14, 15000)
        refuses("NOT_FOUND") { lagging.resolve(textRule) }
        val closed = state.copy(text = "Closed")
        val update = FieldPage(activity, fieldElements(800, listOf(page, label, closed), drawn(page, label, closed)), 15, 15500)
        assertEquals("Closed", update.resolve(textRule).value.text)
    }

    @Test fun aHiddenOrTruncatedValueDoesNotRedirectTheTicketToAnotherColumn() {
        val other = cell("20 seats", 480, 240)
        for (occluded in listOf(value.copy(editable = true), value.copy(password = true), value.copy(search = true),
            value.copy(kind = ElKind.LINK), value.copy(text = "not ready…"), value.copy(text = "hidden..."),
            value.copy(text = "X".repeat(81)))) {
            val now = FieldPage(activity, fieldElements(800, listOf(page, label, occluded, other), emptyList()), 10, 15000)
            refuses("NOT_FOUND") { now.resolve(selected.rule) }
        }
    }

    @Test fun trueDuplicateLabelsSurviveMergingButTreeAndOcrOfOneCellDoNotDoubleCount() {
        val copy = cell("Window", 35, 380)
        fun words(c: El) = VScreenOcr.Item(c.text, Rect(c.box), emptyList())
        val nodes = listOf(page, label, value)
        val one = fieldElements(800, nodes, nodes.map(::words))
        assertEquals("8 seats", FieldPage(activity, one, 3, 12000).resolve(selected.rule).value.text)
        val two = fieldElements(800, nodes, (nodes + copy).map(::words))
        refuses("AMBIGUOUS") { FieldPage(activity, two, 4, 14000).resolve(selected.rule) }
    }

    @Test fun allEightS17CasesResolveFromCurrentIndependentCellsInBothInputModes() {
        val name = "靠窗区"
        val floor = "东馆三层"
        val other = "安静区" to "12个"
        val cases = listOf(
            Triple(floor, listOf(name to "8个", other), "8个"),
            Triple(floor, listOf(other, name to "3个"), "3个"),
            Triple(floor, listOf(other, name to "0个"), "0个"),
            Triple(floor, listOf(name to "9个", name to "2个"), "AMBIGUOUS"),
            Triple("东馆四层", listOf(name to "6个", other), "NOT_FOUND"),
            Triple(floor, listOf("阅览区" to "7个", other), "NOT_FOUND"),
            Triple(floor, listOf(name to "5分钟", other), "STALE_ELEMENT"),
            Triple(floor, listOf(name to "18个", other), "18个"),
        )
        // Synthetic recognized words, not an assertion about either OCR engine's accuracy.
        for (ocrOnly in listOf(false, true)) {
            var rule: FieldRule? = null
            for ((i, fixture) in cases.withIndex()) {
                val (marker, rows, expected) = fixture
                val nodes = mutableListOf(cell(marker, 30, 50))
                rows.forEachIndexed { row, pair ->
                    nodes += cell(pair.first, 30, 240 + row * 100)
                    nodes += cell(pair.second, 300, 240 + row * 100)
                }
                val words = nodes.map { VScreenOcr.Item(it.text, Rect(it.box), emptyList()) }
                val current = FieldPage(activity, fieldElements(800, if (ocrOnly) emptyList() else nodes, words),
                    i + 1L, 13000L + i)
                if (rule == null) rule = current.select(current.pick(nodes[2].box), current.pick(nodes[1].box), current.pick(nodes[0].box)).rule
                val frozenRule = rule
                if (expected.endsWith("个")) {
                    val wire = current.resolve(frozenRule).result("f101-test")
                    assertEquals(expected, wire.getString("value"))
                    assertEquals(expected.dropLast(1).toInt(), wire.getInt("number"))
                    assertEquals("个", wire.getString("unit"))
                    assertEquals(if (ocrOnly) "ocr" else "accessibility", wire.getString("source"))
                    assertFalse(wire.toString().contains("东馆"))
                    assertFalse(wire.toString().contains("安静区"))
                } else refuses(expected) { current.resolve(frozenRule) }
            }
        }
    }

    @Test fun declineWithdrawalAndManualReplyNeverIssueAFieldTicket() {
        val ctx = RuntimeEnvironment.getApplication()
        val caller = Call("reader", "token").apply { runOwner = "grant" }
        fun request() = Call.with(caller) {
            UserAsk.create(ctx, UserAsk.Kind.FIELD, "k", "Which?", "", fieldGeneration = 9L)
        }
        val denied = request()
        UserAsk.answer(ctx, denied.id, true, JSONObject().put("field", selected.result("fake")))
        assertNull(denied.answer)
        assertNull(denied.fieldTicket)
        UserAsk.answer(ctx, denied.id, false)
        assertEquals(false, denied.answer)
        assertNull(denied.fieldTicket)
        val gone = request()
        UserAsk.withdraw(ctx, gone)
        UserAsk.answerField(ctx, gone.id, selected)
        assertNull(UserAsk.byId(gone.id))
        assertNull(gone.fieldTicket)
    }

    @Test fun sendingAChangedValueRequiresReviewEvenWhenTheRowHasOnlyMoved() {
        fun check(text: String) = FieldPage(activity, listOf(page, cell("Window", 30, 380),
            cell(text, 300, 380)), 10, 14000).resolve(selected.rule)
        assertTrue(check("8 seats").confirms(selected))
        val changed = check("3 seats")
        assertFalse(changed.confirms(selected))
        assertTrue(check("3 seats").confirms(changed))
        assertFalse(check("0 seats").confirms(changed))
    }

    @Test fun anUnsampledOnePixelChangeOrMissingPictureCannotProveAField() {
        val a = android.graphics.Bitmap.createBitmap(120, 80, android.graphics.Bitmap.Config.ARGB_8888)
        val b = android.graphics.Bitmap.createBitmap(120, 80, android.graphics.Bitmap.Config.ARGB_8888)
        assertTrue(com.kilon.agentvscreen.core.Change.identical(a, b))
        b.setPixel(117, 51, android.graphics.Color.WHITE)
        assertFalse(com.kilon.agentvscreen.core.Change.identical(a, b))
        assertFalse(com.kilon.agentvscreen.core.Change.identical(a, null))
        b.recycle()
        assertFalse(com.kilon.agentvscreen.core.Change.identical(a, b))
        a.recycle()
    }

    @Test fun malformedFieldOptionsCannotDisappearIntoAnOrdinaryPictureRequest() {
        val handler = VScreenOffloadHandler(RuntimeEnvironment.getApplication())
        val fake = Call("reader", "fixture")
        // What MCP clients send for an option they leave unset is no option at all.
        for (unset in listOf("", " ", "null", "false", JSONObject.NULL, false)) {
            val opt = JSONObject().put("field", unset)
            assertEquals(listOf("look"), CommandSpec.argvOf(CommandSpec.of("look")!!, null, opt))
            assertEquals(listOf("ask", "Which?"), CommandSpec.argvOf(CommandSpec.of("ask")!!, "Which?", opt))
        }
        for (bad in listOf(42, true, org.json.JSONArray(),
            org.json.JSONArray().put("").put("f1"), JSONObject().put("id", "f1"))) {
            val opt = JSONObject().put("field", bad)
            val argv = CommandSpec.argvOf(CommandSpec.of("look")!!, null, opt)
            assertEquals(argv, Mcp.resolveToolArgv(JSONObject().put("name", "vscreen_look").put("arguments", opt)))
            assertTrue("lost field: $bad", argv.size > 1)
            val res = handler.handleAs(NativeOffloadRequest(listOf("vscreen") + argv, "reader"), fake)
            assertEquals("bad field: $bad, " + res.output, "INVALID_ARGS", res.code)
            assertTrue(ShotStore.refs(res.output).isEmpty())
        }
        val look = CommandSpec.argvOf(CommandSpec.of("look")!!, null, JSONObject().put("field", "f1-example"))
        assertEquals("f1-example", fieldKey(VScreenOptions.args("look", look.drop(1))))
        val ask = CommandSpec.of("ask")!!
        assertEquals(listOf("ask", "Which?", "--field"), CommandSpec.argvOf(ask, "Which?", JSONObject().put("field", true)))
        for (bad in listOf("f1", 123, org.json.JSONArray())) {
            val argv = CommandSpec.argvOf(ask, "Which?", JSONObject().put("field", bad))
            refuses("INVALID_ARGS") { handler.checkOptions("ask", argv.drop(1)) }
        }
    }

    @Test fun collectedFieldHasTheSameIdInCliV2AndMcpWithoutScreenshots() {
        val ctx = RuntimeEnvironment.getApplication()
        ApiConfig.init(ctx)
        Tokens.init(ctx)
        Audit.init(ctx)
        com.kilon.agentvscreen.host.ThermalGuard.init(ctx)
        val (fixture, bearer) = Tokens.create("field-transport-fixture", "operate")
        val server = ApiServer(ctx)
        // Only an answer that issued a ticket carries an id; the ticket is what look --field reads again.
        val ticket = FieldTicket(123, "reader", fixture.id, "reader", 10L, selected.rule)
        val id = ticket.id
        val approved = UserAsk.Ask(123, UserAsk.Kind.FIELD, "fixture", fixture.id, "reader",
            "reader", "Which?", "", 10L, false).apply {
            reply = JSONObject().put("field", selected.result(id))
            answer = true
            fieldTicket = ticket
        }
        // A previously approved result replaces only the phone interaction. Keep the actual route,
        // structured option parser, delayed-answer formatter and both wire projections in this test.
        server.execOverride = { argv, _ ->
            assertEquals(listOf("ask", "Which?", "--field"), argv)
            server.collectPhoneAnswer(approved, argv)
        }
        fun post(path: String, body: String): JSONObject {
            val req = ApiServer.Req("POST", path, emptyMap(), mapOf("host" to "127.0.0.1",
                "authorization" to "Bearer $bearer", "content-type" to "application/json"), body.toByteArray())
            val response = server.route(req)
            assertEquals(200, response.status)
            val raw = response.body.decodeToString()
            assertFalse("page marker must stay local", raw.contains("East 3F"))
            assertFalse("no attachment references", raw.contains(ShotStore.REF))
            return JSONObject(raw)
        }
        try {
            val v2 = post("/v2/run", """{"command":"ask","args":"Which?","options":{"field":true}}""")
            assertTrue(v2.toString(), v2.getBoolean("ok"))
            assertEquals(0, v2.getJSONArray("images").length())
            val result = v2.getJSONObject("result").getJSONObject("field")
            assertEquals(id, result.getString("id"))
            assertEquals("8 seats", result.getString("value"))
            val text = JSONObject(v2.getString("text"))
            assertEquals(id, text.getJSONObject("data").getJSONObject("field").getString("id"))
            val mcp = post("/mcp", """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"vscreen_ask","arguments":{"args":"Which?","field":true}}}""")
                .getJSONObject("result")
            val content = mcp.getJSONArray("content")
            assertTrue((0 until content.length()).all { content.getJSONObject(it).getString("type") == "text" })
            val payload = mcp.getJSONObject("structuredContent")
            assertEquals(id, payload.getJSONObject("result").getJSONObject("field").getString("id"))
        } finally {
            server.execOverride = null
            Tokens.revokeMany(setOf(fixture.id))
        }
    }

    @Test fun expiryWakeIncludesAlreadyAnsweredFieldsAndDisplayTeardownRevokesTheSelector() {
        // Earlier test cases can leave a declined question in the same process. Start past its lifetime.
        var now = Clock.monoMs() + 3 * FieldTicket.TTL_MS
        Clock.withSourcesForTest({ now }, { 1000L }) {
            val ctx = RuntimeEnvironment.getApplication()
            val ask = Call.with(Call("reader", "token")) {
                UserAsk.create(ctx, UserAsk.Kind.FIELD, "expiry", "Which?", "", fieldGeneration = 9L)
            }
            // Simulate the state of an answer after the phone confirmed it. No actual display is used.
            now += 20_000L
            val ticket = FieldTicket(ask.id, ask.fieldOwner, ask.token, ask.session, 9L, selected.rule)
            ask.fieldTicket = ticket
            ask.reply = JSONObject().put("field", selected.result(ticket.id))
            ask.stampAnswer()
            ask.answer = true
            UserAsk.markUsed(ask)
            assertEquals(now + FieldTicket.TTL_MS, UserAsk.nextExpiryAt)
            UserAsk.screenGone(ctx, "fixture closed")
            assertNull(ask.fieldTicket)
            assertSame(ask, UserAsk.byId(ask.id))
            now += FieldTicket.TTL_MS
            UserAsk.find(ask.key, ask.token, ask.fieldOwner)
            assertNull(UserAsk.byId(ask.id))
            UserAsk.markUsed(ask) // republish the now empty queue and disarm its test wake
            assertNull(UserAsk.nextExpiryAt)
        }
    }
}
