package com.ab0x.sunnahradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.Locale

class MainActivity : Activity() {
    private val BG = Color.parseColor("#0d1117")
    private val PANEL = Color.parseColor("#1e2a24")
    private val GREEN = Color.parseColor("#1a8a5a")
    private val GOLD = Color.parseColor("#c8a84b")
    private val TEXT = Color.parseColor("#e8dcc8")
    private val MUTED = Color.parseColor("#7a9e8e")
    private val DIM = Color.parseColor("#3a5a4a")
    private val RED = Color.parseColor("#e0524c")

    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var pendingIntent: Intent? = null

    private lateinit var statusTv: TextView
    private lateinit var titleTv: TextView
    private lateinit var timerTv: TextView
    private lateinit var recTv: TextView
    private lateinit var healthTv: TextView
    private lateinit var playBtn: Button
    private lateinit var muteBtn: Button
    private lateinit var recBtn: Button

    private val svc get() = RadioService.instance

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L.init(this)
        prefs = Prefs(this)
        setContentView(buildUi())
        pendingIntent = intent
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingIntent = intent
        handleExtras()
    }

    override fun onStart() {
        super.onStart()
        // Connecting a controller starts/binds the playback service.
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync().also {
            it.addListener({ handleExtras() }, MoreExecutors.directExecutor())
        }
        handler.post(tick)
    }

    override fun onStop() {
        handler.removeCallbacks(tick)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    /** Extras used only by the automated build test (adb): test_url, test_record, test_mute, test_stop. */
    private fun handleExtras() {
        val i = pendingIntent ?: return
        val s = svc ?: return
        pendingIntent = null
        i.getStringExtra("test_url")?.let { Resolve.testUrl = it; L.i("Test stream: $it"); s.startRadio() }
        if (i.getBooleanExtra("test_record", false)) s.startRecording()
        if (i.getBooleanExtra("test_mute", false)) s.setMute(true)
        if (i.getBooleanExtra("test_stop", false)) s.stopRadio()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (pendingIntent != null) handleExtras()
            render(RadioService.state)
            handler.postDelayed(this, 500)
        }
    }

    private fun render(st: UiState) {
        statusTv.text = if (svc == null) "Starting…" else st.status
        titleTv.text = st.title
        timerTv.text = hms(st.listenSeconds.toDouble())
        playBtn.text = if (st.want) "■  STOP" else "▶  PLAY"
        muteBtn.text = if (st.muted) "UNMUTE" else "MUTE"
        muteBtn.setTextColor(if (st.muted) GOLD else TEXT)
        if (st.recording) {
            val blink = if ((System.currentTimeMillis() / 500) % 2 == 0L) "●" else "○"
            recTv.text = String.format(Locale.US, "%s REC  %s  •  %.1f MB", blink, hms(st.recSeconds), st.recBytes / 1e6)
            recTv.setTextColor(RED)
            recBtn.text = "■ SAVE"
        } else {
            recTv.text = "Recording off"
            recTv.setTextColor(DIM)
            recBtn.text = "●  REC"
        }
        val parts = mutableListOf<String>()
        if (st.want) {
            if (st.live) {
                parts += Logic.NAMES[st.platform] ?: ""
                parts += st.mode
            }
            if (st.reconnects > 0) parts += "Reconnects ${st.reconnects}"
            if (st.muted) parts += "MUTED"
        }
        healthTv.text = parts.filter { it.isNotBlank() }.joinToString("  •  ")
    }

    private fun hms(sec: Double): String {
        val s = sec.toLong()
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    // ---------------- UI ----------------
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun tv(text: String, sp: Float, color: Int, bold: Boolean = false, mono: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = sp
            setTextColor(color)
            gravity = Gravity.CENTER
            typeface = Typeface.create(if (mono) Typeface.MONOSPACE else Typeface.SERIF,
                if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun btn(text: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(fg)
        setBackgroundColor(bg)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        views.forEach { v ->
            addView(v, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(5), dp(4), dp(5), dp(4)) })
        }
    }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(28), dp(18), dp(24))
        }
        fun add(v: View, top: Int = 0) =
            col.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })

        // Fixed 4 dp height: a plain View set to WRAP_CONTENT would grow to fill the whole screen on tall phones.
        col.addView(View(this).apply { setBackgroundColor(GREEN) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
        add(tv("☽", 36f, GOLD), 10)
        add(tv("SUNNAH RADIO", 26f, TEXT, bold = true))
        add(tv("YouTube @SaudiSunnahTv  •  X @sunnatvsa  •  Audio only", 12f, MUTED))

        statusTv = tv("", 13f, MUTED, mono = true); add(statusTv, 18)
        titleTv = tv("", 12f, Color.parseColor("#5a7a6a")); add(titleTv, 4)
        timerTv = tv("00:00:00", 38f, GOLD, bold = true, mono = true); add(timerTv, 12)
        add(tv("LISTENING TIME", 11f, DIM, mono = true))
        recTv = tv("Recording off", 14f, DIM, bold = true, mono = true); add(recTv, 10)

        playBtn = btn("▶  PLAY", GREEN, BG) { onPlay() }
        muteBtn = btn("MUTE", PANEL, TEXT) { svc?.let { it.setMute(!it.muted) } }
        recBtn = btn("●  REC", PANEL, RED) { onRec() }
        playBtn.textSize = 16f
        val mainRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(playBtn, muteBtn, recBtn).forEach { b ->
                b.isSingleLine = true
                addView(b, LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
        }
        add(mainRow, 18)
        add(row(btn("⟳ Reconnect", PANEL, TEXT) { svc?.reconnect() }), 2)

        // Source choice
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL; gravity = Gravity.CENTER }
        val rbYt = RadioButton(this).apply { id = View.generateViewId(); text = "YouTube"; setTextColor(TEXT) }
        val rbX = RadioButton(this).apply { id = View.generateViewId(); text = "X (@sunnatvsa)"; setTextColor(TEXT) }
        rg.addView(rbYt); rg.addView(rbX)
        (if (prefs.platform == Logic.X) rbX else rbYt).isChecked = true
        rg.setOnCheckedChangeListener { _, id ->
            prefs.platform = if (id == rbX.id) Logic.X else Logic.YOUTUBE
            svc?.reconnect()
        }
        add(tv("SOURCE", 11f, DIM, mono = true), 16)
        add(rg)
        val auto = CheckBox(this).apply {
            text = "Auto-switch if not live"; setTextColor(TEXT); isChecked = prefs.autoFallback
            setOnCheckedChangeListener { _, c -> prefs.autoFallback = c; svc?.reconnect() }
        }
        val saver = CheckBox(this).apply {
            text = "Data saver"; setTextColor(TEXT); isChecked = prefs.dataSaver
            setOnCheckedChangeListener { _, c -> prefs.dataSaver = c; svc?.reconnect() }
        }
        add(row(auto, saver))

        // Optional link
        val link = EditText(this).apply {
            setText(prefs.sourceUrl)
            hint = "Optional: YouTube or X broadcast link"
            setHintTextColor(DIM); setTextColor(TEXT); textSize = 13f
            setBackgroundColor(PANEL); setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val use = btn("Use", PANEL, TEXT) {
            val u = link.text.toString().trim()
            if (u.isNotEmpty() && listOf("youtu", "x.com/", "twitter.com/", "pscp.tv/").none { it in u.lowercase() }) {
                statusTv.text = "⚠ Paste a YouTube or X link"
            } else {
                prefs.sourceUrl = u
                statusTv.text = if (u.isEmpty()) "Link cleared — finding the live stream automatically" else "Link saved"
                svc?.reconnect()
            }
        }
        val linkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(link, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(use, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
        }
        add(linkRow, 10)
        add(tv("Leave empty to find the live stream automatically", 11f, DIM), 2)

        healthTv = tv("", 11f, DIM, mono = true); add(healthTv, 14)
        add(tv("Recordings: Music/SunnahRadio  •  Opus 24 kbps mono", 11f, DIM, mono = true), 6)
        add(tv("v${BuildConfig.VERSION_NAME}", 10f, Color.parseColor("#2a4a3a"), mono = true), 6)

        return ScrollView(this).apply {
            setBackgroundColor(BG); isFillViewport = true; addView(col)
            setOnApplyWindowInsetsListener { v, insets ->
                val (top, bottom) = if (Build.VERSION.SDK_INT >= 30) {
                    val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                    b.top to b.bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop to insets.systemWindowInsetBottom
                }
                col.setPadding(dp(18), top + dp(16), dp(18), bottom + dp(20))
                insets
            }
        }
    }

    private fun onPlay() {
        val s = svc ?: return
        if (!s.want) { s.startRadio(); return }
        if (s.recorder.active) {
            AlertDialog.Builder(this).setMessage("Stop playback and recording?")
                .setPositiveButton("Stop") { _, _ -> s.stopRadio() }
                .setNegativeButton("Cancel", null).show()
        } else s.stopRadio()
    }

    private fun onRec() {
        val s = svc ?: return
        if (s.recorder.active) s.stopRecording() else s.startRecording()
    }
}
