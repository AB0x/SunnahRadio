package com.ab0x.sunnahradio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class LogicTest {
    // Shape of a YouTube live master playlist: separate audio renditions (itag 233/234) + video-only variants.
    private val ytMaster = """
        #EXTM3U
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/1796900000/id/x/itag/234/playlist/index.m3u8",TYPE=AUDIO,GROUP-ID="234",NAME="Default",DEFAULT=YES,AUTOSELECT=YES
        #EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/1796900000/id/x/itag/233/playlist/index.m3u8",TYPE=AUDIO,GROUP-ID="233",NAME="Default",DEFAULT=YES,AUTOSELECT=YES
        #EXT-X-STREAM-INF:BANDWIDTH=269034,CODECS="avc1.42C00B",RESOLUTION=256x144,AUDIO="233"
        https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/269/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=2447970,CODECS="avc1.4D401F",RESOLUTION=1280x720,AUDIO="234"
        https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/232/index.m3u8
    """.trimIndent()

    // Shape of an X/Periscope master: muxed variants only, relative URIs.
    private val xMaster = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
        transcode/720.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=350000,RESOLUTION=480x270
        transcode/270.m3u8
    """.trimIndent()

    @Test fun youtubeDataSaverPicksAudioOnly233() {
        val p = Hls.pick(ytMaster, "https://manifest.googlevideo.com/master.m3u8", dataSaver = true)
        assertTrue(p.url.contains("/itag/233/"))
        assertEquals("audio-only", p.mode)
    }

    @Test fun youtubeNoDataSaverPicks234() {
        val p = Hls.pick(ytMaster, "https://manifest.googlevideo.com/master.m3u8", dataSaver = false)
        assertTrue(p.url.contains("/itag/234/"))
    }

    @Test fun xPicksSmallestVariantAndResolvesRelativeUri() {
        val p = Hls.pick(xMaster, "https://prod-fastly.video.pscp.tv/Transcoding/v1/hls/abc/master.m3u8", true)
        assertEquals("https://prod-fastly.video.pscp.tv/Transcoding/v1/hls/abc/transcode/270.m3u8", p.url)
        assertEquals("270p, picture discarded", p.mode)
    }

    @Test fun expiry() {
        assertEquals(1796900000L, Logic.expiresOf("https://x/hls_playlist/expire/1796900000/id/1"))
        assertEquals(42L, Logic.expiresOf("https://x/a.m3u8?expire=42&b=1"))
        assertNull(Logic.expiresOf("https://x/a.m3u8"))
    }

    @Test fun broadcastIdsFromEscapedJson() {
        val page = """{"expanded_url":"https:\/\/x.com\/i\/broadcasts\/1yNGaZrQaBXKj"} twitter.com/i/broadcasts/1OwxWzABCDEfG x.com/i/broadcasts/1yNGaZrQaBXKj"""
        assertEquals(listOf("1yNGaZrQaBXKj", "1OwxWzABCDEfG"), Logic.broadcastIds(page))
    }

    @Test fun channelPageCanonical() {
        val html = """<head><link rel="canonical" href="https://www.youtube.com/watch?v=10aUPlTW8wQ"></head>"""
        assertEquals("10aUPlTW8wQ", Logic.liveVideoIdFromChannelPage(html))
        assertNull(Logic.liveVideoIdFromChannelPage("""<link rel="canonical" href="https://www.youtube.com/channel/UC123">"""))
    }

    @Test fun platformOrder() {
        assertEquals(listOf("youtube", "x"), Logic.platformOrder("youtube", true, null))
        assertEquals(listOf("x"), Logic.platformOrder("x", false, null))
        assertEquals(listOf("x", "youtube"), Logic.platformOrder("youtube", true, "x"))
        assertEquals("x", Logic.platformOf("https://x.com/i/broadcasts/abc"))
        assertEquals("youtube", Logic.platformOf("https://www.youtube.com/watch?v=1"))
    }

    @Test fun resampler44kStereoTo48kMono() {
        val r = MonoResampler(48000)
        r.configure(44100, 2)
        var total = 0
        // 1 second of 440 Hz stereo, fed in 10 chunks
        for (chunk in 0 until 10) {
            val frames = 4410
            val buf = ShortArray(frames * 2)
            for (i in 0 until frames) {
                val v = (sin(2 * PI * 440 * (chunk * frames + i) / 44100.0) * 10000).toInt().toShort()
                buf[2 * i] = v; buf[2 * i + 1] = v
            }
            total += r.process(buf).size
        }
        assertTrue("got $total samples", total in 47990..48010)
    }

    @Test fun adtsHeaderLength() {
        val h = Adts.header(100, 48000, 1)
        assertEquals(7, h.size)
        assertEquals(0xFF.toByte(), h[0])
        val len = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) shr 5)
        assertEquals(107, len)
    }
}
