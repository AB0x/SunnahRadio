package com.ab0x.sunnahradio

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Receives the decoded audio from the player (works while muted), converts it to mono 48 kHz and
 * encodes Opus 24 kbps into .opus (Ogg) files in Music/SunnahRadio, one file per hour.
 * Phones without an Opus encoder (or Android < 10) get AAC 32 kbps mono .aac files instead.
 * Both formats are written as a stream, so a crash never ruins what was already saved.
 */
class Recorder(private val ctx: Context) : TeeAudioProcessor.AudioBufferSink {
    companion object {
        const val OUT_RATE = 48000
        const val SPLIT_MS = 3600_000L
        const val FOLDER = "SunnahRadio"
    }

    @Volatile var active = false; private set
    @Volatile var recordedSeconds = 0.0; private set
    @Volatile var totalBytes = 0L; private set
    @Volatile var currentName = ""; private set

    private sealed class Msg {
        class Pcm(val data: ShortArray, val rate: Int, val ch: Int) : Msg()
        object Stop : Msg()
    }

    private val queue = LinkedBlockingQueue<Msg>(400)
    private var thread: Thread? = null
    @Volatile private var srcRate = 44100
    @Volatile private var srcCh = 2
    @Volatile private var encoding = C.ENCODING_PCM_16BIT

    // ---- called on the player's audio thread ----
    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        srcRate = sampleRateHz; srcCh = channelCount; this.encoding = encoding
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!active || encoding != C.ENCODING_PCM_16BIT) return
        val sb = buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        val arr = ShortArray(sb.remaining()); sb.get(arr)
        if (!queue.offer(Msg.Pcm(arr, srcRate, srcCh))) L.w("Recorder queue full — dropping audio")
    }

    // ---- control ----
    @Synchronized fun start() {
        if (active) return
        recordedSeconds = 0.0; totalBytes = 0; currentName = ""; retryAt = 0L
        queue.clear()
        active = true
        thread = Thread({ loop() }, "recorder").apply { start() }
    }

    @Synchronized fun stop() {
        if (!active) return
        active = false
        queue.offer(Msg.Stop)
        thread?.join(15_000)
        thread = null
    }

    // ---- encoder thread ----
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxStarted = false
    private var pfd: ParcelFileDescriptor? = null
    private var aacOut: OutputStream? = null
    private var isOpus = true
    private var samplesIn = 0L
    private var fileStart = 0L
    private val resampler = MonoResampler(OUT_RATE)
    private var lastRate = -1
    private var lastCh = -1
    private var retryAt = 0L

    private fun loop() {
        try {
            while (true) {
                val m = queue.poll(1, TimeUnit.SECONDS) ?: continue
                if (m is Msg.Stop) break
                m as Msg.Pcm
                if (codec == null && System.currentTimeMillis() >= retryAt) {
                    open()
                    if (codec == null) retryAt = System.currentTimeMillis() + 10_000
                }
                if (codec == null) continue
                if (System.currentTimeMillis() - fileStart >= SPLIT_MS) { close(); open() }
                if (m.rate != lastRate || m.ch != lastCh) {
                    resampler.configure(m.rate, m.ch); lastRate = m.rate; lastCh = m.ch
                }
                val mono = resampler.process(m.data)
                feed(mono)
                recordedSeconds += m.data.size.toDouble() / m.ch / m.rate
            }
        } catch (e: Exception) {
            L.e("Recorder error", e)
        } finally {
            close()
        }
    }

    private fun open() {
        val name = SimpleDateFormat("'SunnahRadio_'yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        isOpus = Build.VERSION.SDK_INT >= 29 && tryCreate("audio/opus", 24000)
        if (!isOpus && !tryCreate(MediaFormat.MIMETYPE_AUDIO_AAC, 32000)) {
            L.e("No audio encoder available — cannot record"); return
        }
        val ext = if (isOpus) "opus" else "aac"
        val mime = if (isOpus) "audio/ogg" else "audio/aac"
        currentName = "$name.$ext"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, currentName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/" + FOLDER)
                }
                val uri: Uri = ctx.contentResolver.insert(
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                    ?: throw IllegalStateException("MediaStore refused the file")
                if (isOpus) {
                    pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
                    muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                } else {
                    aacOut = ctx.contentResolver.openOutputStream(uri)
                }
            } else {
                val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), FOLDER).apply { mkdirs() }
                aacOut = FileOutputStream(File(dir, currentName))
            }
            codec!!.start()
            track = -1; muxStarted = false; samplesIn = 0
            fileStart = System.currentTimeMillis()
            L.i("Recording → Music/$FOLDER/$currentName")
        } catch (e: Exception) {
            L.e("Could not create recording file", e)
            release()
        }
    }

    private fun tryCreate(mime: String, bitrate: Int): Boolean = try {
        val f = MediaFormat.createAudioFormat(mime, OUT_RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        codec = MediaCodec.createEncoderByType(mime).apply { configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        true
    } catch (e: Exception) {
        L.w("Encoder $mime unavailable: $e")
        codec?.release(); codec = null
        false
    }

    private fun feed(pcm: ShortArray, eos: Boolean = false) {
        val c = codec ?: return
        var off = 0
        while (off < pcm.size || eos) {
            val idx = c.dequeueInputBuffer(10_000)
            if (idx < 0) { drain(false); continue }
            val buf = c.getInputBuffer(idx)!!
            buf.clear()
            val n = minOf(pcm.size - off, buf.capacity() / 2, 1920)
            buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, off, n)
            val pts = samplesIn * 1_000_000L / OUT_RATE
            off += n; samplesIn += n
            val last = eos && off >= pcm.size
            c.queueInputBuffer(idx, 0, n * 2, pts, if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            drain(false)
            if (last) break
        }
        if (eos) drain(true)
    }

    private val info = MediaCodec.BufferInfo()

    private fun drain(untilEos: Boolean) {
        val c = codec ?: return
        val deadline = System.currentTimeMillis() + 5000
        while (true) {
            val idx = c.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEos || System.currentTimeMillis() > deadline) return
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> muxer?.let {
                    track = it.addTrack(c.outputFormat); it.start(); muxStarted = true
                }
                idx >= 0 -> {
                    val out = c.getOutputBuffer(idx)!!
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !config) {
                        out.position(info.offset); out.limit(info.offset + info.size)
                        if (isOpus) {
                            if (muxStarted) muxer!!.writeSampleData(track, out, info)
                        } else aacOut?.let { o ->
                            val bytes = ByteArray(info.size); out.get(bytes)
                            o.write(Adts.header(info.size, OUT_RATE, 1)); o.write(bytes)
                        }
                        totalBytes += info.size
                    }
                    c.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun close() {
        if (codec == null) return
        try { feed(ShortArray(0), eos = true) } catch (e: Exception) { L.w("Recorder EOS: $e") }
        L.i("Recording file closed: $currentName")
        release()
    }

    private fun release() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { if (muxStarted) muxer?.stop() } catch (e: Exception) { L.w("muxer stop: $e") }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null; muxStarted = false
        try { aacOut?.close() } catch (_: Exception) {}
        aacOut = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
    }
}
