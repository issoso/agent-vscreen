package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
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
        val drawn = VScreenOcr.Item("18 seats", Rect(value.box), emptyList())
        val merged = fieldElements(800, listOf(page, row, label, value), listOf(drawn))
        val current = FieldPage(activity, merged, 22, 14000).resolve(selected.rule)
        assertEquals("18 seats", current.value.text)
        assertFalse(current.value.fromA11y)
        val masked = fieldElements(800, listOf(row, value.copy(password = true)), listOf(drawn))
        assertFalse(masked.any { it.text == drawn.text })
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
}
