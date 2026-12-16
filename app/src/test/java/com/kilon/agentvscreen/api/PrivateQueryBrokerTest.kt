package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.cmd.FieldRule
import com.kilon.agentvscreen.cmd.LocalQuery
import com.kilon.agentvscreen.cmd.QueryReading
import com.kilon.agentvscreen.cmd.QueryRevision
import com.kilon.agentvscreen.cmd.QueryRun
import com.kilon.agentvscreen.cmd.QueryTap
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PrivateQueryBrokerTest {
    private val dir = java.nio.file.Files.createTempDirectory("private-query-journal-test").toFile()
    private val file = File(dir, "runs.json")
    private val journal = PrivateQueryJournal(file)
    private var tick = 12_000L
    private var wall = 1_800_123_400_000L
    private val pkg = "com.example.fixture"
    private val field = FieldRule("$pkg/.Room", "Result heading", "Window area", true, "个")
    private val item = LocalQuery(UUID.randomUUID().toString(), "Library seats", pkg, "a".repeat(64), 1L, 1,
        listOf(QueryRevision(1, listOf(QueryTap("$pkg/.Room", "Start", "Next")), listOf(field, field.copy(label = "Quiet area")))))
    private var current: LocalQuery? = item
    private val peer = PrivatePeer("pq_aabc23", "grant_first")
    private val stranger = PrivatePeer("pq_aabc24", "grant_second")
    private val newPairSameToken = PrivatePeer(peer.token, "grant_replaced")
    private val live = mutableSetOf(peer, stranger)
    private var credentialLive = true
    private var installed: PrivateAppBuild? = PrivateAppBuild(21, wall)
    private fun broker() = PrivateQueryBroker(journal, { id -> current?.takeIf { it.id == id } }, { it in live },
        { pkgName -> installed.takeIf { pkgName == pkg } }, { tick }, { wall })
    private val b = broker()
    private fun allow(broker: PrivateQueryBroker = b, opt: Int = 0) = checkNotNull(broker.allow(peer, item, opt))
    private fun ask(e: PrivateEndpoint, broker: PrivateQueryBroker = b, nonce: String = UUID.randomUUID().toString()) =
        broker.offer(peer, e.id, nonce) { credentialLive }
    private fun read(value: String = "8个", label: String = field.label, at: Long = wall) =
        QueryRun.Read(QueryReading(label, value, at, "ocr"), 1)
    private fun offset(delta: Long) { tick += delta; wall += delta }
    @After fun clean() { dir.deleteRecursively() }

    @Test fun onePairingRevisionAndOutputHaveASeparateDirectoryAndRequestNamespace() {
        val e = allow(opt = 1)
        assertEquals(listOf(PrivateDirectoryEntry(e.id, item.name)), b.directory(peer))
        assertTrue(b.directory(stranger).isEmpty())
        assertNull(b.offer(stranger, e.id, UUID.randomUUID().toString()) { true }.state)
        val r = ask(e)
        assertEquals(PrivateRunState.QUEUED, r.state)
        assertEquals(1, b.phone().pending.single().output)
        assertNull(b.status(stranger, r.id).state)
        assertNull(b.status(newPairSameToken, r.id).state)
        assertEquals(0, b.phone().pending.count { it.record.state == PrivateRunState.ATTEMPTED })
        assertFalse(file.readText().contains(item.name))
        assertFalse(file.readText().contains(field.label))
    }

    @Test fun requestDoesNotExecuteThenReviewDoesNotPublishThenOnlyExactCheckedNumberLeaves() {
        val e = allow()
        val r = ask(e)
        assertFalse(b.canProceed(r.id))
        assertFalse(b.publish(r.id, PrivateNumber(8.0, "个")))
        assertEquals(item, b.begin(r.id)?.item)
        assertEquals(PrivateRunState.ATTEMPTED, journal.load().single().state)
        assertTrue(b.canProceed(r.id))
        assertNull(b.begin(r.id))
        b.finish(r.id, read("18个"))
        assertEquals(PrivateRunState.CHECKED, journal.load().single().state)
        assertEquals(PrivateNumber(18.0, "个"), b.phone().pending.single().preview)
        assertTrue(b.status(peer, r.id).waitingShare)
        assertNull(b.status(peer, r.id).value)
        assertFalse(b.publish(r.id, PrivateNumber(8.0, "个")))
        assertFalse(b.publish(r.id, PrivateNumber(18.0, "units")))
        assertTrue(b.publish(r.id, PrivateNumber(18.0, "个")))
        assertEquals(PrivateNumber(18.0, "个"), b.status(peer, r.id).value)
        assertFalse(b.publish(r.id, PrivateNumber(18.0, "个")))
        val keys = org.json.JSONObject(file.readText()).getJSONArray("runs").getJSONObject(0).keys().asSequence().toSet()
        assertEquals(setOf("id", "peer", "query", "created", "updated", "state"), keys)
        assertFalse(file.readText().contains("18个") || file.readText().contains("18.0") || file.readText().contains("ocr"))
    }

    @Test fun neitherChangedUnitNorDifferentLabelNorFutureStampCanBePublished() {
        val e = allow()
        listOf(read("8米"), read(label = "Quiet area"), read(at = wall + 1), read("8-18个")).forEach {
            val r = ask(e)
            assertNotNull(b.begin(r.id))
            b.finish(r.id, it)
            assertEquals(PrivateRunState.UNKNOWN, b.status(peer, r.id).state)
            assertNull(b.status(peer, r.id).value)
            assertFalse(b.publish(r.id, PrivateNumber(8.0, "个")))
        }
    }

    @Test fun exactIdempotenceNoRepeatedApprovalAndBoundedRequests() {
        val e = allow()
        val key = UUID.randomUUID().toString()
        val r = ask(e, nonce = key)
        assertEquals(r, ask(e, nonce = key))
        assertNull(ask(e).state)
        b.deny(r.id)
        assertEquals(PrivateRunState.NOT_RUN, ask(e, nonce = key).state)
        assertNull(b.begin(r.id))
        repeat(4) { b.deny(ask(e).id) }
        assertNull(ask(e).state)
        assertEquals(5, journal.load().size)
        assertEquals(r.id, ask(e, nonce = key).id)
    }

    @Test fun timeLimitsUseMonotonicTimeAndRollbackClosesGrant() {
        val e = allow()
        val r = ask(e)
        tick += PrivateQueryBroker.REQUEST_MS
        assertEquals(PrivateRunState.NOT_RUN, b.status(peer, r.id).state)
        assertNull(b.begin(r.id))
        tick -= PrivateQueryBroker.REQUEST_MS
        wall--
        // The grant closes; the same pairing still learns that the request did not run, and nothing more.
        assertEquals(PrivateStatus(r.id, PrivateRunState.NOT_RUN), b.status(peer, r.id))
        assertTrue(b.directory(peer).isEmpty())
        wall++
        assertTrue(b.directory(peer).isEmpty())
    }

    @Test fun liveRevocationStopsRunAndClearsAnyPublishedValue() {
        val e = allow()
        val r1 = ask(e)
        b.begin(r1.id); b.finish(r1.id, read()); assertTrue(b.publish(r1.id, PrivateNumber(8.0, "个")))
        val r2 = ask(e)
        b.begin(r2.id)
        assertTrue(b.canProceed(r2.id))
        b.revoke(e.id)
        assertFalse(b.canProceed(r2.id))
        assertNull(b.status(peer, r1.id).value)
        assertTrue(b.directory(peer).isEmpty())
        assertEquals(listOf(PrivateRunState.CHECKED, PrivateRunState.UNKNOWN), journal.load().map { it.state })
    }

    @Test fun realPairingRevocationAndLostNetworkCredentialAreDistinctFailClosedCases() {
        val e = allow()
        val r = ask(e)
        credentialLive = false
        assertNull(b.begin(r.id))
        assertEquals(PrivateRunState.NOT_RUN, b.status(peer, r.id).state)
        credentialLive = true
        val r2 = ask(e)
        b.begin(r2.id); b.finish(r2.id, read())
        live.remove(peer)
        assertFalse(b.publish(r2.id, PrivateNumber(8.0, "个")))
        assertNull(b.status(peer, r2.id).state)
        assertNull(b.allow(peer, item, 1))
    }

    @Test fun applicationUpdateAndRevisionRollbackNeverRestoreOlderGrant() {
        val e = allow()
        val r = ask(e)
        installed = PrivateAppBuild(21, wall + 2) // Same version code, new install.
        assertNull(b.begin(r.id))
        assertTrue(b.directory(peer).isEmpty())
        assertEquals(PrivateRunState.NOT_RUN, journal.load().single().state)
        val second = allow()
        val r2 = ask(second)
        current = item.copy(serial = 2L)
        assertFalse(b.canProceed(r2.id))
        assertTrue(b.directory(peer).isEmpty())
        current = item.copy(serial = 3L) // Active revision number restored, serial deliberately differs.
        assertTrue(b.directory(peer).isEmpty())
    }

    @Test fun noGrantWithoutAnInstalledAppANumericFieldAndExplicitLivePairing() {
        installed = null
        assertNull(b.allow(peer, item, 0))
        installed = PrivateAppBuild(21, wall)
        assertNull(b.allow(peer, item, 2))
        val text = item.copy(revisions = listOf(QueryRevision(1, emptyList(), listOf(field.copy(numeric = false, unit = "")))))
        current = text
        assertNull(b.allow(peer, text, 0))
        assertNull(b.allow(PrivatePeer("main", "grant_first"), text, 0))
    }

    @Test fun leavingAppOrStoppingBeforeAndAfterDispatchAreRecordedDifferently() {
        val e = allow()
        val a = ask(e)
        b.begin(a.id); b.finish(a.id, QueryRun.Halt("CONTROL_CHANGED", 0, 0, false))
        val c = ask(e)
        b.begin(c.id); b.finish(c.id, QueryRun.Halt("CANCELLED", 1, 1, false))
        assertEquals(PrivateRunState.NOT_RUN, b.status(peer, a.id).state)
        assertEquals(PrivateRunState.UNKNOWN, b.status(peer, c.id).state)
    }

    @Test fun processDeathDuringQueueAttemptAndKnownResultNeverResumesOrReleasesOldValue() {
        val e = allow()
        val done = ask(e)
        b.begin(done.id); b.finish(done.id, read())
        b.publish(done.id, PrivateNumber(8.0, "个"))
        val running = ask(e)
        b.begin(running.id)
        val other = allow(opt = 1)
        val queued = ask(other)
        assertEquals(listOf(PrivateRunState.CHECKED, PrivateRunState.ATTEMPTED, PrivateRunState.QUEUED), journal.load().map { it.state })
        val recovered = broker()
        assertEquals(emptyList<PrivateDirectoryEntry>(), recovered.directory(peer))
        assertEquals(emptyList<PrivatePhoneRun>(), recovered.phone().pending)
        assertEquals(listOf(PrivateRunState.CHECKED, PrivateRunState.UNKNOWN, PrivateRunState.NOT_RUN), journal.load().map { it.state })
        assertNull(recovered.status(peer, done.id).value)
        assertFalse(recovered.publish(done.id, PrivateNumber(8.0, "个")))
        assertNull(recovered.begin(running.id))
        assertNull(recovered.begin(queued.id))
    }

    @Test fun previewsAndPublishedNumbersExpireWithoutASecondDispatch() {
        val e = allow()
        val r = ask(e)
        b.begin(r.id); b.finish(r.id, read())
        offset(PrivateQueryBroker.PREVIEW_MS)
        assertFalse(b.publish(r.id, PrivateNumber(8.0, "个")))
        assertEquals(PrivateRunState.CHECKED, b.status(peer, r.id).state)
        val second = ask(e)
        b.begin(second.id); b.finish(second.id, read())
        assertTrue(b.publish(second.id, PrivateNumber(8.0, "个")))
        offset(PrivateQueryBroker.RESULT_MS)
        assertNull(b.status(peer, second.id).value)
        assertNull(b.begin(second.id))
    }

    @Test fun publicAccessStopLocksDownQueuedAndAttemptedWork() {
        val r = ask(allow())
        b.begin(r.id)
        val q = ask(allow(opt = 1))
        b.stop()
        assertEquals(listOf(PrivateRunState.UNKNOWN, PrivateRunState.NOT_RUN), journal.load().map { it.state })
        assertFalse(b.canProceed(r.id))
        assertNull(b.begin(q.id))
        assertTrue(b.directory(peer).isEmpty())
    }

    @Test fun failedWriteAheadBlocksExecutionAndUnknownSchemaIsSetAsideNotOverwritten() {
        file.writeText("""{"version":333,"runs":[]}""")
        val bad = broker()
        assertTrue(bad.directory(peer).isEmpty())
        assertFalse(file.exists())
        assertEquals("""{"version":333,"runs":[]}""", File(file.path + ".broken").readText())
        assertEquals(PrivateRunState.QUEUED, ask(allow(bad), bad).state)

        val other = File(dir, "blocked-parent")
        // The target's parent is a file, so no queued request can be recorded.
        other.writeText("not a directory")
        val broken = PrivateQueryBroker(PrivateQueryJournal(File(other, "history.json")),
            { item }, { true }, { installed }, { tick }, { wall })
        val end = allow(broken)
        assertThrows(Exception::class.java) { ask(end, broken) }
        // Nothing was recorded, so nothing waits on the phone; a failed write never disables the broker for good.
        assertTrue(broken.phone().pending.isEmpty())
    }

    @Test fun announcesEachNewRequestOnceAndKeepsStatusAfterRestartForTheSamePairing() {
        val heard = mutableListOf<String>()
        val loud = PrivateQueryBroker(journal, { id -> current?.takeIf { it.id == id } }, { it in live },
            { pkgName -> installed.takeIf { pkgName == pkg } }, { tick }, { wall }, announce = { heard += it.id })
        val e = allow(loud)
        val key = UUID.randomUUID().toString()
        val r = ask(e, loud, key)
        assertEquals(r, ask(e, loud, key))
        assertEquals(listOf(r.id), heard)
        assertEquals(1, loud.waiting())
        val before = loud.revision.value
        loud.deny(r.id)
        assertTrue(loud.revision.value > before)
        assertEquals(0, loud.waiting())
        val restarted = broker()
        assertEquals(PrivateRunState.NOT_RUN, restarted.status(peer, r.id).state)
        assertNull(restarted.status(stranger, r.id).state)
        assertNull(restarted.status(peer, r.id).value)
    }

    @Test fun nextDeadlineIsTheNearestExpiry() {
        assertNull(b.nextDeadlineMs())
        val e = allow()
        assertEquals(PrivateQueryBroker.GRANT_MS, b.nextDeadlineMs())
        ask(e)
        assertEquals(PrivateQueryBroker.REQUEST_MS, b.nextDeadlineMs())
        offset(60_000L)
        assertEquals(PrivateQueryBroker.REQUEST_MS - 60_000L, b.nextDeadlineMs())
    }

    @Test fun terminalHistoryIsBoundedAndNeverDeletesANonTerminalRun() {
        val spare = allow(opt = 1)
        val keep = ask(spare)
        repeat(PrivateQueryJournal.MAX_ROWS + 5) {
            val e = allow()
            val r = ask(e)
            assertNotEquals("", r.id)
            b.deny(r.id)
            b.revoke(e.id)
        }
        assertEquals(PrivateQueryJournal.MAX_ROWS, journal.load().size)
        assertEquals(PrivateRunState.QUEUED, b.status(peer, keep.id).state)
    }
}
