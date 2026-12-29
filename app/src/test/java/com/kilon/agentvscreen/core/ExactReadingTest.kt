package com.kilon.agentvscreen.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference

/** Words read from one picture stand for another only when it has the same pixels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExactReadingTest {
    private val w = 320
    private val h = 700
    private fun page(vararg ink: Rect): Bitmap {
        val px = IntArray(w * h) { Color.WHITE }
        for (r in ink) for (y in r.top until r.bottom) for (x in r.left until r.right) px[y * w + x] = Color.BLACK
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
    private val line = Rect(20, 100, 200, 112)
    private fun read(from: Bitmap, display: Int = 3) = VScreenOcr.Result(emptyList(), display, 7L, 0L, null, WeakReference(from))

    @Test fun theSamePixelsKeepTheirWords() {
        val a = page(line)
        assertTrue(VScreenOcr.reusable(read(a), 3, a, false))
        assertTrue("drawn again", VScreenOcr.reusable(read(a), 3, page(line), false))
    }

    @Test fun oneDigitIsAnotherPicture() {
        val a = page(line)
        assertFalse(VScreenOcr.reusable(read(a), 3, page(line, Rect(210, 100, 214, 108)), false))
        assertFalse("one pixel", VScreenOcr.reusable(read(a), 3, page(line, Rect(210, 100, 211, 101)), false))
    }

    @Test fun nothingElseProvesThatTheWordsStillHold() {
        val a = page(line)
        assertFalse("another screen", VScreenOcr.reusable(read(a), 4, a, false))
        assertFalse("a field is always read", VScreenOcr.reusable(read(a), 3, a, true))
        // The number of a frame is used again after the screen was made anew.
        assertFalse("the picture is gone", VScreenOcr.reusable(VScreenOcr.Result(emptyList(), 3, 7L, 0L, null), 3, a, false))
        assertFalse(VScreenOcr.reusable(null, 3, a, false))
    }

    @Test fun whatPlaysByItselfMayDifferButNotUnderWords() {
        val video = listOf(Rect(0, 300, w, 500))
        val a = page(line); val b = page(line, Rect(40, 350, 90, 380))
        assertTrue(Change.identicalBut(a, b, video))
        assertFalse("no moving area known", Change.identicalBut(a, b, emptyList()))
        assertFalse("and a change beside it", Change.identicalBut(a, page(line, Rect(40, 350, 90, 380), Rect(5, 650, 6, 651)), video))
        assertFalse("words that reach into it", Change.identicalBut(a, b, video, keep = listOf(Rect(30, 290, 120, 360))))
        assertFalse("another size", Change.identicalBut(a, Bitmap.createBitmap(w, h - 1, Bitmap.Config.ARGB_8888), video))
    }
}
