@file:OptIn(UnstableApi::class)

package com.ab0x.sunnahradio

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class UiState(
    val status: String = "● Ready — press PLAY",
    val title: String = "",
    val platform: String = "",
    val mode: String = "",
    val want: Boolean = false,
    val live: Boolean = false,
    val muted: Boolean = false,
    val recording: Boolean = false,
    val recSeconds: Double = 0.0,
    val recBytes: Long = 0,
    val recName: String = "",
    val listenSeconds: Long = 0,
    val reconnects: Int = 0,
)

/** Plays the live stream in the background, watches it and reconnects; owns the recorder. */
class RadioService : MediaSessionService() {
    companion object {
        @Volatile var instance: RadioService? = null
        @Volatile var state = UiState()
        private const val NOT_LIVE_MS = 60_000L
        private const val STALL_MS = 25_000L
        private const val FIRST_AUDIO_MS = 40_000L
        private const val PREF_RECHECK_MS = 600_000L
    }

    private lateinit var prefs: Prefs
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    lateinit var recorder: Recorder
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var problem: CompletableDeferred<String>? = null

    @Volatile var want = false; private set
    var muted = false; private set
    private var status = "● Ready — press PLAY"
    private var title = ""
    private var platform = ""
    private var mode = ""
    private var live = false
    private var listenMs = 0L
    private var reconnects = 0

    override fun onCreate() {
        super.onCreate()
        L.init(this)
        L.i("=== Sunnah Radio ${BuildConfig.VERSION_NAME} service start ===")
        prefs = Prefs(this)
        recorder = Recorder(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(TeeAudioProcessor(recorder)))   // recording tap (before volume)
                .build()
        }
        val http = DefaultHttpDataSource.Factory().setUserAgent(Net.UA)
            .setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(20_000).setReadTimeoutMs(30_000)
        player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        applyAudioPolicy()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                L.w("Player error: ${error.errorCodeName} ${error.message}")
                problem?.complete("player error ${error.errorCodeName}")
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) problem?.complete("stream ended")
                if (playbackState == Player.STATE_READY && want && problem != null) {
                    live = true
                    setStatus("● Live on ${Logic.NAMES[platform] ?: "?"}")
                }
            }
        })
        session = MediaSession.Builder(this, player).build()
        instance = this
        scope.launch {
            while (true) {
                delay(1000)
                if (want && player.isPlaying && !muted) listenMs += 1000
                publish()
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!want) pauseAllPlayersAndStopSelf()   // keep playing/recording in the background otherwise
    }

    override fun onDestroy() {
        L.i("Service destroyed")
        want = false
        job?.cancel()
        recorder.stop()
        session?.run { player.release(); release() }
        session = null
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    // ---------------- controls (main thread) ----------------
    fun startRadio() {
        if (want) return
        want = true
        reconnects = 0
        job = scope.launch { supervise() }
        L.i("Radio started")
        publish()
    }

    fun stopRadio() {
        want = false
        job?.cancel(); job = null
        problem?.complete("stopped")
        player.stop(); player.clearMediaItems()
        live = false; title = ""; platform = ""; mode = ""
        scope.launch(Dispatchers.IO) { recorder.stop(); withContext(Dispatchers.Main) { applyAudioPolicy(); publish() } }
        setStatus("■ Stopped")
        L.i("Radio stopped")
    }

    fun reconnect() {
        if (!want) return
        problem?.complete("manual reconnect")
        wake.trySend(Unit)
    }

    fun setMute(m: Boolean) {
        muted = m
        player.volume = if (m) 0f else 1f
        applyAudioPolicy()
        publish()
    }

    fun startRecording() {
        if (!want) startRadio()
        recorder.start()
        applyAudioPolicy()
        publish()
    }

    fun stopRecording() {
        scope.launch(Dispatchers.IO) { recorder.stop(); withContext(Dispatchers.Main) { applyAudioPolicy(); publish() } }
    }

    /** While recording or muted, don't let other apps/headphone unplug pause us (that would cut the recording). */
    private fun applyAudioPolicy() {
        val listening = !muted && !recorder.active
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            listening)
        player.setHandleAudioBecomingNoisy(listening)
    }

    // ---------------- supervisor ----------------
    private suspend fun supervise() {
        var fails = 0
        while (want) {
            live = false
            setStatus("⟳ Finding the live stream…")
            val s = try {
                withContext(Dispatchers.IO) { Resolve.stream(prefs) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotLive) {
                L.i("Not live: ${e.message}")
                setStatus("○ ${e.message?.ifBlank { null } ?: "Not live"} — checking again in 60 s")
                pause(NOT_LIVE_MS)
                continue
            } catch (e: Exception) {
                fails++
                val d = minOf(60, 5 shl minOf(fails - 1, 4))
                L.w("Resolve failed ($fails): $e")
                setStatus("⚠ ${(e.message ?: e.javaClass.simpleName).take(80)} — retrying in $d s")
                pause(d * 1000L)
                continue
            }
            val started = SystemClock.elapsedRealtime()
            val reason = play(s)
            if (!want) break
            val healthy = SystemClock.elapsedRealtime() - started > 60_000
            fails = if (healthy) 0 else fails + 1
            reconnects++
            live = false
            L.w("Stream interrupted: $reason (reconnect #$reconnects)")
            setStatus("⟳ Reconnecting ($reason)…")
            pause(if (healthy || reason == "manual reconnect") 1000L else minOf(30, 2 * fails) * 1000L)
        }
    }

    private suspend fun pause(ms: Long) {
        withTimeoutOrNull(ms) { wake.receive() }
    }

    private suspend fun play(s: Stream): String {
        title = s.title; platform = s.platform; mode = s.mode
        L.i("Playing ${Logic.NAMES[s.platform]} (${s.mode}): ${s.title}")
        val item = MediaItem.Builder().setUri(s.url).setMimeType(MimeTypes.APPLICATION_M3U8)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(s.title)
                .setArtist("Sunnah Radio · ${Logic.NAMES[s.platform]}").build())
            .build()
        val p = CompletableDeferred<String>()
        problem = p
        player.setMediaItem(item)
        player.prepare()
        player.play()
        setStatus("⟳ Connecting to ${Logic.NAMES[s.platform]}…")

        val pref = prefs.platform
        val onBackup = s.platform != pref && prefs.autoFallback && prefs.sourceUrl.isBlank() && Resolve.testUrl == null
        val t0 = SystemClock.elapsedRealtime()
        var nextPrefCheck = t0 + PREF_RECHECK_MS
        var bufferingSince = 0L
        var everReady = false
        try {
            while (want) {
                if (p.isCompleted) return p.await()
                val now = SystemClock.elapsedRealtime()
                when (player.playbackState) {
                    Player.STATE_READY -> { everReady = true; bufferingSince = 0 }
                    Player.STATE_BUFFERING -> if (player.playWhenReady) {
                        if (bufferingSince == 0L) bufferingSince = now
                        else if (everReady && now - bufferingSince > STALL_MS)
                            return "no audio for ${(now - bufferingSince) / 1000} s"
                    }
                }
                if (!everReady && now - t0 > FIRST_AUDIO_MS) return "no audio after connecting"
                if (s.expires != null && System.currentTimeMillis() / 1000 > s.expires - 300) return "refreshing stream link"
                if (onBackup && now >= nextPrefCheck) {
                    nextPrefCheck = now + PREF_RECHECK_MS
                    val back = withContext(Dispatchers.IO) {
                        try { Resolve.stream(prefs, only = pref); true } catch (e: Exception) {
                            L.i("Preferred ${Logic.NAMES[pref]} still not available: ${e.message}"); false
                        }
                    }
                    if (back) return "${Logic.NAMES[pref]} is live again — switching back"
                }
                withTimeoutOrNull(1000) { p.await() }
            }
            return "stopped"
        } finally {
            problem = null
        }
    }

    private fun setStatus(s: String) {
        status = s
        publish()
    }

    private fun publish() {
        state = UiState(
            status = status, title = title, platform = platform, mode = mode, want = want, live = live,
            muted = muted, recording = recorder.active, recSeconds = recorder.recordedSeconds,
            recBytes = recorder.totalBytes, recName = recorder.currentName,
            listenSeconds = listenMs / 1000, reconnects = reconnects,
        )
    }
}
