package com.ab0x.sunnahradio

import java.net.URI
import kotlin.math.floor

/** Pure logic (no Android classes) so it can be unit-tested on the JVM. */
object Logic {
    const val YOUTUBE = "youtube"
    const val X = "x"
    val NAMES = mapOf(YOUTUBE to "YouTube", X to "X")

    fun platformOf(url: String?): String {
        val u = (url ?: "").lowercase()
        return if ("x.com/" in u || "twitter.com/" in u || "pscp.tv/" in u || "periscope.tv/" in u) X else YOUTUBE
    }

    /** Preferred platform first, then (if enabled) the other one. A pasted link's platform goes first. */
    fun platformOrder(preferred: String, autoFallback: Boolean, customLinkPlatform: String?): List<String> {
        val pref = if (preferred == X) X else YOUTUBE
        val other = if (pref == YOUTUBE) X else YOUTUBE
        val order = mutableListOf(pref)
        if (autoFallback) order += other
        if (customLinkPlatform != null && customLinkPlatform in order) {
            order.remove(customLinkPlatform)
            order.add(0, customLinkPlatform)
        }
        return order
    }

    private val EXPIRE = Regex("[/?&]expire[/=](\\d+)")
    fun expiresOf(url: String): Long? = EXPIRE.find(url)?.groupValues?.get(1)?.toLongOrNull()

    private val BCAST = Regex("(?:x|twitter)\\.com\\\\?/i\\\\?/broadcasts\\\\?/([A-Za-z0-9]{8,20})")
    private val PSCP = Regex("(?:pscp|periscope)\\.tv\\\\?/w\\\\?/([A-Za-z0-9]{8,20})")

    /** Broadcast IDs found in a page (newest first = order of appearance), without duplicates. */
    fun broadcastIds(page: String): List<String> {
        val ids = LinkedHashSet<String>()
        BCAST.findAll(page).forEach { ids += it.groupValues[1] }
        PSCP.findAll(page).forEach { ids += it.groupValues[1] }
        return ids.toList()
    }

    private val CANONICAL = Regex("<link rel=\"canonical\" href=\"https://www\\.youtube\\.com/watch\\?v=([\\w-]{11})\"")
    fun liveVideoIdFromChannelPage(html: String): String? = CANONICAL.find(html)?.groupValues?.get(1)
}

/** Minimal HLS master-playlist reader: separate audio renditions and video variants. */
object Hls {
    data class Audio(val uri: String, val itag: Int?)
    data class Variant(val uri: String, val bandwidth: Long, val height: Int?)
    data class Pick(val url: String, val mode: String)

    private val ATTR = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
    private val ITAG = Regex("(?:/itag/|[?&]itag=)(\\d+)")

    private fun attrs(line: String): Map<String, String> =
        ATTR.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    fun resolve(base: String, ref: String): String =
        if (ref.startsWith("http://") || ref.startsWith("https://")) ref else URI(base).resolve(ref).toString()

    fun isMaster(text: String) = "#EXT-X-STREAM-INF" in text || "#EXT-X-MEDIA:" in text

    fun audioRenditions(master: String, base: String): List<Audio> =
        master.lineSequence().filter { it.startsWith("#EXT-X-MEDIA:") }.map { attrs(it) }
            .filter { it["TYPE"] == "AUDIO" && !it["URI"].isNullOrBlank() }
            .map { val u = resolve(base, it["URI"]!!); Audio(u, ITAG.find(u)?.groupValues?.get(1)?.toIntOrNull()) }
            .toList()

    fun variants(master: String, base: String): List<Variant> {
        val out = mutableListOf<Variant>()
        val lines = master.lines()
        for (i in lines.indices) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF:")) continue
            val a = attrs(lines[i])
            val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
            val h = a["RESOLUTION"]?.substringAfter('x')?.toIntOrNull()
            out += Variant(resolve(base, uri.trim()), a["BANDWIDTH"]?.toLongOrNull() ?: Long.MAX_VALUE, h)
        }
        return out
    }

    /**
     * Choose what to play from a master playlist:
     *  1. an audio-only rendition (YouTube live: itag 233 = low, 234 = higher) — no video at all;
     *  2. otherwise the smallest video variant (picture is discarded by the player).
     */
    fun pick(master: String, base: String, dataSaver: Boolean): Pick {
        val audio = audioRenditions(master, base)
        if (audio.isNotEmpty()) {
            val sorted = audio.sortedBy { it.itag ?: Int.MAX_VALUE }
            val a = if (dataSaver) sorted.first() else sorted.last()
            return Pick(a.uri, "audio-only")
        }
        val vs = variants(master, base).sortedBy { it.bandwidth }
        require(vs.isNotEmpty()) { "no playable stream in playlist" }
        val v = if (dataSaver) vs.first() else (vs.firstOrNull { (it.height ?: 0) >= 360 } ?: vs.first())
        return Pick(v.uri, "${v.height ?: "?"}p, picture discarded")
    }
}

/** Streaming linear resampler: interleaved 16-bit PCM (any rate/channels) -> mono at [dstRate]. */
class MonoResampler(private val dstRate: Int) {
    private var srcRate = dstRate
    private var channels = 1
    private var pos = 0.0
    private var prev = 0f

    fun configure(srcRate: Int, channels: Int) {
        this.srcRate = srcRate
        this.channels = maxOf(1, channels)
        pos = 0.0
        prev = 0f
    }

    fun process(input: ShortArray, sampleCount: Int = input.size): ShortArray {
        val frames = sampleCount / channels
        if (frames == 0) return ShortArray(0)
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var s = 0f
            for (c in 0 until channels) s += input[f * channels + c]
            mono[f] = s / channels
        }
        val step = srcRate.toDouble() / dstRate
        val out = ShortArray(((frames + 2) / step).toInt() + 2)
        var n = 0
        while (pos <= frames - 1 && n < out.size) {
            val i0 = floor(pos).toInt()
            val frac = (pos - i0).toFloat()
            val a = if (i0 < 0) prev else mono[i0]
            val b = if (i0 + 1 >= frames) a else mono[i0 + 1]
            out[n++] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
            pos += step
        }
        pos -= frames
        prev = mono[frames - 1]
        return out.copyOf(n)
    }
}

object Adts {
    /** 7-byte ADTS header for AAC-LC (used only when the phone has no Opus encoder). */
    fun header(frameLen: Int, sampleRate: Int, channels: Int): ByteArray {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
        val fi = rates.indexOf(sampleRate).let { if (it < 0) 3 else it }
        val len = frameLen + 7
        return byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            (((2 - 1) shl 6) or (fi shl 2) or (channels shr 2)).toByte(),
            (((channels and 3) shl 6) or (len shr 11)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }
}
