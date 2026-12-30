package org.webrtc

import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import com.kilon.agentvscreen.host.AppLogger

/**
 * Keeps a hardware encoder from polishing a still screen. At a constant bitrate it spends all of it on a page that does
 * not change, until nothing can be told from the original, and then encodes the next page just as finely: a picture so
 * large that it waits for the line. Measured on a phone (Qualcomm), over loopback, from one page to the next: about 470 ms
 * at 3 Mbit/s and 750 to 980 at 1 Mbit/s; with [MIN_QP] 75 and 200 to 260, at 40 dB.
 *
 * In WebRTC's package because the codec's settings can only be reached from there.
 */
internal object ScreenQuality {
    /** Of 0 (untouched) to 51: small text in the 544 pixel picture is clean, at about 40 dB. */
    const val MIN_QP = 28
    internal const val FIELD = "mediaCodecWrapperFactory"

    /** [e] with the limit; as it is when this version of WebRTC is built differently. */
    fun limit(e: VideoEncoder): VideoEncoder = e.also {
        try {
            val f = HardwareVideoEncoder::class.java.getDeclaredField(FIELD).apply { isAccessible = true }
            val real = f.get(e) as MediaCodecWrapperFactory
            f.set(e, MediaCodecWrapperFactory { name -> Limited(real.createByCodecName(name)) })
        } catch (x: ReflectiveOperationException) { AppLogger.warning("Live", "encoder without a quality limit: ${x.message}") }
        catch (x: RuntimeException) { AppLogger.warning("Live", "encoder without a quality limit: ${x.message}") }
    }

    private class Limited(private val codec: MediaCodecWrapper) : MediaCodecWrapper by codec {
        // Asked for in any case: Qualcomm's encoder says it knows no such bounds, and keeps to them. One that does not know the key ignores it.
        override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
            format.setInteger(MediaFormat.KEY_VIDEO_QP_MIN, MIN_QP)
            codec.configure(format, surface, crypto, flags)
        }
    }
}
