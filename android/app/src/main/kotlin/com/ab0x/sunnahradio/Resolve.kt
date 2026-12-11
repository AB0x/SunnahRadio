package com.ab0x.sunnahradio

import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import java.net.URLEncoder

class NotLive(msg: String = "") : Exception(msg)
class ResolveError(msg: String) : Exception(msg)

data class Stream(
    val url: String,
    val title: String,
    val platform: String,
    val mode: String,
    val expires: Long?,
    val pageUrl: String?,
)

object Resolve {
    @Volatile var testUrl: String? = null   // set only by the automated test (adb intent extra)

    fun stream(p: Prefs, only: String? = null): Stream {
        testUrl?.let { return Stream(it, "Test stream", Logic.YOUTUBE, "test", null, null) }
        val custom = p.sourceUrl.trim()
        val order = if (only != null) listOf(only) else
            Logic.platformOrder(p.platform, p.autoFallback, if (custom.isNotEmpty()) Logic.platformOf(custom) else null)
        val results = mutableListOf<String>()
        var anyNotLive = false
        for (plat in order) {
            val name = Logic.NAMES[plat]
            try {
                return if (plat == Logic.X) XSource.resolve(p) else YouTube.resolve(p)
            } catch (e: NotLive) {
                anyNotLive = true
                results += "$name: ${e.message?.takeIf { it.isNotBlank() } ?: "not live"}"
            } catch (e: Exception) {
                L.w("$name resolve failed: $e")
                results += "$name: ${(e.message ?: e.javaClass.simpleName).take(60)}"
            }
        }
        val summary = results.joinToString(" · ")
        if (anyNotLive) throw NotLive(summary) else throw ResolveError(summary)
    }

    /** Try each source; remember the one that works; forget a remembered one that ended. */
    fun trySources(sources: List<String>, remembered: String, remember: (String) -> Unit,
                   one: (String) -> Stream): Stream {
        var last: Exception = NotLive()
        for (src in sources.distinct()) {
            try {
                val s = one(src)
                if (s.pageUrl != null && s.pageUrl != remembered) remember(s.pageUrl)
                return s
            } catch (e: Exception) {
                L.i("Source $src: ${e.javaClass.simpleName} ${e.message ?: ""}")
                last = e
                if (src == remembered) remember("")
            }
        }
        throw last
    }

    fun fromPlaylist(url: String, dataSaver: Boolean, headers: Map<String, String> = emptyMap()): Hls.Pick {
        val r = Net.get(url, headers)
        if (r.code != 200) throw ResolveError("playlist HTTP ${r.code}")
        return if (Hls.isMaster(r.body)) Hls.pick(r.body, url, dataSaver) else Hls.Pick(url, "single stream")
    }
}

object YouTube {
    const val CHANNEL_LIVE = "https://www.youtube.com/@SaudiSunnahTv/live"
    private var inited = false

    @Synchronized private fun init() {
        if (!inited) { NewPipe.init(NpDownloader()); inited = true }
    }

    fun resolve(p: Prefs): Stream {
        init()
        val custom = p.sourceUrl.trim().takeIf { it.isNotEmpty() && Logic.platformOf(it) == Logic.YOUTUBE }
        val sources = listOfNotNull(custom, p.lastVideoUrl.takeIf { it.isNotBlank() }, CHANNEL_LIVE)
        return Resolve.trySources(sources, p.lastVideoUrl, { p.lastVideoUrl = it }) { one(it, p.dataSaver) }
    }

    private fun one(url: String, dataSaver: Boolean): Stream {
        val watch = if ("watch?v=" in url || "youtu.be/" in url) url else {
            val page = Net.get(url, mapOf("Cookie" to "SOCS=CAI", "Accept-Language" to "en"))
            val id = Logic.liveVideoIdFromChannelPage(page.body) ?: throw NotLive()
            "https://www.youtube.com/watch?v=$id"
        }
        val info = try {
            StreamInfo.getInfo(watch)
        } catch (e: ContentNotAvailableException) {
            throw NotLive()
        }
        if (info.streamType != StreamType.LIVE_STREAM && info.streamType != StreamType.AUDIO_LIVE_STREAM) throw NotLive()
        val hls = info.hlsUrl?.takeIf { it.isNotBlank() } ?: throw ResolveError("no live playlist")
        val pick = Resolve.fromPlaylist(hls, dataSaver)
        L.i("YouTube '${info.name}' → ${pick.mode}")
        return Stream(pick.url, info.name ?: "Live", Logic.YOUTUBE, pick.mode,
            Logic.expiresOf(pick.url) ?: Logic.expiresOf(hls), watch)
    }
}

/** X (@sunnatvsa) live broadcasts — same public endpoints yt-dlp uses. */
object XSource {
    const val HANDLE = "sunnatvsa"
    private const val TIMELINE = "https://syndication.twitter.com/srv/timeline-profile/screen-name/$HANDLE"
    private const val BEARER =
        "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
    private const val BROADCAST_QUERY = "https://x.com/i/api/graphql/0THBwNgta8LrS-cno61adw/BroadcastQuery"
    private const val CHECK_EVERY_MS = 180_000L

    private var cacheAt = 0L
    private var cacheIds = emptyList<String>()
    private var cacheNote = ""

    @Synchronized fun broadcasts(): List<String> {
        if (System.currentTimeMillis() - cacheAt < CHECK_EVERY_MS) return cacheIds
        try {
            val r = Net.get(TIMELINE, mapOf("Accept-Language" to "en,ar;q=0.8"))
            cacheIds = Logic.broadcastIds(r.body)
            cacheNote = "HTTP ${r.code}, ${r.body.length} bytes, ${cacheIds.size} broadcast link(s)"
        } catch (e: Exception) {
            cacheIds = emptyList()
            cacheNote = "could not read X profile: $e"
        }
        cacheAt = System.currentTimeMillis()
        L.i("X @$HANDLE: $cacheNote ${cacheIds.take(5)}")
        return cacheIds
    }

    fun resolve(p: Prefs): Stream {
        val sources = mutableListOf<String>()
        val custom = p.sourceUrl.trim()
        if (Logic.platformOf(custom) == Logic.X && "/broadcasts/" in custom) sources += custom
        if (p.lastXUrl.isNotBlank()) sources += p.lastXUrl
        broadcasts().take(3).forEach { sources += "https://x.com/i/broadcasts/$it" }
        if (sources.isEmpty()) throw NotLive(if (cacheNote.startsWith("could not")) "couldn't check" else "")
        return Resolve.trySources(sources, p.lastXUrl, { p.lastXUrl = it }) { one(it, p.dataSaver) }
    }

    private fun guestToken(): String {
        val r = Net.post("https://api.x.com/1.1/guest/activate.json", mapOf("Authorization" to "Bearer $BEARER"))
        return JSONObject(r.body).optString("guest_token").takeIf { it.isNotBlank() }
            ?: throw ResolveError("X guest token refused (HTTP ${r.code})")
    }

    private fun one(url: String, dataSaver: Boolean): Stream {
        val id = url.substringAfter("/broadcasts/").substringBefore('?').substringBefore('/')
        val h = mapOf("Authorization" to "Bearer $BEARER", "x-guest-token" to guestToken())
        val vars = URLEncoder.encode("{\"id\":\"$id\"}", "UTF-8")
        val g = Net.get("$BROADCAST_QUERY?variables=$vars", h)
        val b = JSONObject(g.body).optJSONObject("data")?.optJSONObject("broadcast")
            ?: throw ResolveError("X broadcast info HTTP ${g.code}")
        val state = b.optString("state").lowercase()
        if (state != "running") throw NotLive()
        val key = b.optString("media_key").takeIf { it.isNotBlank() } ?: throw ResolveError("X: no media key")
        val s = Net.get("https://api.x.com/1.1/live_video_stream/status/$key", h)
        val src = JSONObject(s.body).optJSONObject("source") ?: throw ResolveError("X stream status HTTP ${s.code}")
        val m3u8 = src.optString("noRedirectPlaybackUrl").ifBlank { src.optString("location") }
        if (m3u8.isBlank()) throw ResolveError("X: no stream link")
        if ("/live_video_stream/geoblocked/" in m3u8) throw ResolveError("X: geo-blocked")
        val pick = Resolve.fromPlaylist(m3u8, dataSaver)
        val title = b.optString("status").ifBlank { "X live" }
        L.i("X broadcast $id '$title' → ${pick.mode}")
        return Stream(pick.url, title, Logic.X, pick.mode, null, "https://x.com/i/broadcasts/$id")
    }
}
