package com.kilon.agentvscreen.core

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #161: a reply waited for a background reading of a picture that was long gone, then read the screen itself. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class OcrGivesWayTest {
    private fun picture(mark: Int) = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { setPixel(9, 9, mark) }
    private val old = picture(0xff112233.toInt())

    @Test fun onlyAReadingNobodyAskedForEndsForAnotherPicture() {
        val now = picture(0xff332211.toInt())
        val asked = VScreenPaddleOcr.Job(old, givesWay = false)
        assertFalse(asked.giveWay(now)); asked.goOn()
        val idle = VScreenPaddleOcr.Job(old, givesWay = true)
        assertFalse("the same pixels: its words are shared", idle.giveWay(picture(0xff112233.toInt()))); idle.goOn()
        assertTrue(idle.giveWay(now))
        assertThrows(VScreenPaddleOcr.GaveWay::class.java) { idle.goOn() }
    }

    @Test fun itEndsBeforeTheNextBatch() {
        val job = VScreenPaddleOcr.Job(old, givesWay = true)
        var batches = 0
        assertThrows(VScreenPaddleOcr.GaveWay::class.java) {
            PaddleRecognitionInput.forEachBatch(IntArray(20) { 48 }, { job.goOn(); IntArray(48 * PaddleRecognitionInput.HEIGHT) }) { _, _, _ ->
                batches++; job.giveWay(picture(1))
            }
        }
        assertEquals("the one that was running, and no more", 1, batches)
    }
}
