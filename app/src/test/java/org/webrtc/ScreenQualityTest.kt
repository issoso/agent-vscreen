package org.webrtc

import android.media.MediaFormat
import com.kilon.agentvscreen.live.rtc.LineLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/** An encoder of this very WebRTC version is reached and told where to stop; and what the log says of the line. */
@RunWith(RobolectricTestRunner::class)
class ScreenQualityTest {
    @Test fun theEncoderIsToldWhereToStop() {
        val seen = ArrayList<MediaFormat>()
        val codec = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MediaCodecWrapper::class.java)) { _, m, a -> if (m.name == "configure") seen += a[0] as MediaFormat; null } as MediaCodecWrapper
        val e = HardwareVideoEncoder({ codec }, "test", VideoCodecMimeType.H264, null, 19, emptyMap(), 10, 0, BaseBitrateAdjuster(), null)
        assertSame(e, ScreenQuality.limit(e))
        val made = HardwareVideoEncoder::class.java.getDeclaredField(ScreenQuality.FIELD).apply { isAccessible = true }.get(e) as MediaCodecWrapperFactory
        made.createByCodecName("test").configure(MediaFormat.createVideoFormat("video/avc", 544, 1200), null, null, 1)
        assertEquals(ScreenQuality.MIN_QP, seen.single().getInteger(MediaFormat.KEY_VIDEO_QP_MIN))
        assertEquals(544, seen.single().getInteger(MediaFormat.KEY_WIDTH))
    }

    @Test fun anotherEncoderStaysAsItIs() {
        val e = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(VideoEncoder::class.java)) { _, _, _ -> null } as VideoEncoder
        assertSame(e, ScreenQuality.limit(e))
    }

    @Test fun theLineIsToldApartFromThePhone() {
        val l = LineLog()
        assertEquals("line not measured", l.toString())
        fun at(s: Int, rtt: Int, waited: Double) = LineLog.Reading(rtt, 2_000_000L - s * 100_000, 0.01, 10_000L * s, 100L * s, waited, 10L * s, 280L * s, 0.13 * s)
        l.add(at(1, 100, 1.0)); l.add(at(2, 120, 3.0)); l.add(at(3, 400, 23.0))
        assertEquals("rtt 120/400 ms, line 1800/1700 kbit/s, pictures waited 200/200 ms for it, 1.0% lost, 1000 bytes each, qp 28, encoded in 13 ms", l.toString())
    }
}
