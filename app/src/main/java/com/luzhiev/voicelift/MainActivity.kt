package com.luzhiev.voicelift

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import rikka.shizuku.Shizuku
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private data class Knob(
        val key: String,
        val label: String,
        val min: Float,
        val max: Float,
        val def: Float,
        val unit: String,
    )

    private val knobs = listOf(
        Knob("in", "Input gain", -12f, 12f, Dsp.DEFAULTS[0], " dB"),
        Knob("depth", "Depth (your low pitch, ~72 Hz)", 0f, 40f, Dsp.DEFAULTS[1], " dB"),
        Knob("clarity", "Clarity / crisp", 0f, 10f, Dsp.DEFAULTS[2], " dB"),
        Knob("air", "Top air (7 kHz+)", 0f, 10f, Dsp.DEFAULTS[3], " dB"),
        Knob("lift", "Lift quiet words", 0f, 100f, Dsp.DEFAULTS[4], " %"),
        Knob("out", "Output gain", -12f, 12f, Dsp.DEFAULTS[5], " dB"),
        Knob("cut", "Background cut (PC sound, room)", 0f, 100f, Dsp.DEFAULTS[6], " %"),
        Knob("breath", "Breath (keeps your breaths, not birds)", 0f, 12f, Dsp.DEFAULTS[7], " dB"),
        Knob("focus", "Close-voice focus (2 mics: cuts PC/birds while you talk)", 0f, 100f, Dsp.DEFAULTS[8], " %"),
        Knob("gNasal", "PURE gold: less nasal (1.1 kHz)", 0f, 10f, Dsp.DEFAULTS[9], " dB"),
        Knob("gDepth", "PURE gold: depth (80 Hz)", 0f, 12f, Dsp.DEFAULTS[10], " dB"),
        Knob("gLayers", "PURE gold: layers + sparkle", 0f, 100f, Dsp.DEFAULTS[11], " %"),
        Knob("gAiDb", "AI background removal: max (lower = safer for breaths)", 0f, 30f, Dsp.DEFAULTS[12], " dB"),
    )
    private val values = FloatArray(knobs.size)

    private var service: IVoiceService? = null
    private lateinit var shizukuText: TextView
    private lateinit var statusText: TextView
    private lateinit var toneBox: CheckBox
    private lateinit var rawBox: CheckBox
    private lateinit var bottomBox: CheckBox
    private lateinit var alsoMicBox: CheckBox
    private lateinit var bypassBox: CheckBox
    private lateinit var rawBox2: CheckBox
    private lateinit var gapBox: CheckBox
    private lateinit var sleepBox: CheckBox
    private lateinit var echoBox: CheckBox
    private lateinit var aecBox: CheckBox
    private lateinit var deepBox: CheckBox
    private lateinit var aiBox: CheckBox
    private lateinit var goldBox: CheckBox
    private lateinit var notesBox: CheckBox
    private lateinit var bootBox: CheckBox
    private lateinit var testInfo: TextView
    @Volatile private var testBusy = false
    private var testClip: ShortArray? = null
    private var testWasProcessed = false
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("voicelift", MODE_PRIVATE) }
    private var bindRequested = false
    private var bindAt = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                service = IVoiceService.Stub.asInterface(binder)
                runOnUiThread {
                    refreshShizuku()
                    refreshStatus()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bindRequested = false
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { refreshShizuku() } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            service = null
            bindRequested = false
            refreshShizuku()
        }
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { refreshShizuku() }
    }

    private val poller = object : Runnable {
        override fun run() {
            refreshStatus()
            if (service == null && bindRequested) {
                // Shizuku sometimes drops a bind request (e.g. it restarted): ask again.
                if (android.os.SystemClock.uptimeMillis() - bindAt > 12_000) bindRequested = false
                refreshShizuku()
            }
            handler.postDelayed(this, 700)
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // New tuned preset: replace old saved slider values once.
        if (prefs.getInt("preset", 0) < PRESET_VERSION) {
            val e = prefs.edit()
            for (k in knobs) e.remove(k.key)
            e.putInt("preset", PRESET_VERSION).apply()
        }
        for (i in knobs.indices) values[i] = prefs.getFloat(knobs[i].key, knobs[i].def)
        setContentView(buildUi())
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
    }

    override fun onResume() {
        super.onResume()
        refreshShizuku()
        handler.post(poller)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poller)
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        super.onDestroy()
    }

    // ── Shizuku ─────────────────────────────────────────────────────────────

    private fun shizukuReady(): Boolean = try {
        Shizuku.pingBinder() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun refreshShizuku() {
        val text = try {
            when {
                !Shizuku.pingBinder() -> "Shizuku: not running. Open Shizuku and start it."
                Shizuku.isPreV11() -> "Shizuku: too old, update it."
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> "Shizuku: tap 'Grant Shizuku'."
                else -> {
                    val uid = Shizuku.getUid()
                    "Shizuku: ready (" + (if (uid == 0) "root" else if (uid == 2000) "adb shell" else "uid $uid") + ")" +
                        (if (service != null) " · engine connected" else " · starting engine… " +
                            ((android.os.SystemClock.uptimeMillis() - bindAt) / 1000).coerceAtLeast(0) + " s" +
                            " (first start after an update takes longer)")
                }
            }
        } catch (t: Throwable) {
            "Shizuku error: ${t.message}"
        }
        shizukuText.text = text
        if (shizukuReady() && service == null) bindEngine()
    }

    private fun bindEngine() {
        if (bindRequested) return
        bindRequested = true
        bindAt = android.os.SystemClock.uptimeMillis()
        try {
            Shizuku.bindUserService(AutoStart.args(this), connection)
        } catch (t: Throwable) {
            bindRequested = false
            statusText.text = "Could not start engine: $t"
        }
    }

    private fun grant() {
        try {
            if (!Shizuku.pingBinder()) {
                statusText.text = "Shizuku isn't running yet."
                return
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(1)
            } else {
                refreshShizuku()
            }
        } catch (t: Throwable) {
            statusText.text = "Grant failed: $t"
        }
    }

    // ── Engine control ──────────────────────────────────────────────────────

    private fun flags(): Int {
        var f = 0
        if (toneBox.isChecked) f = f or Flags.TONE
        if (rawBox.isChecked) f = f or Flags.RAW
        if (bottomBox.isChecked) f = f or Flags.BOTTOM_MIC
        if (alsoMicBox.isChecked) f = f or Flags.ALSO_MIC
        if (bypassBox.isChecked) f = f or Flags.BYPASS_FILTER
        if (rawBox2.isChecked) f = f or Flags.PASSTHROUGH
        if (gapBox.isChecked) f = f or Flags.GAPCUT
        if (goldBox.isChecked) f = f or Flags.GOLD
        if (notesBox.isChecked) f = f or Flags.VOICENOTES
        if (sleepBox.isChecked) f = f or Flags.AUTOSLEEP
        if (echoBox.isChecked) f = f or Flags.ECHO_CUT
        if (aecBox.isChecked) f = f or Flags.HER_AEC
        if (deepBox.isChecked) f = f or Flags.DEEP_MIC
        if (aiBox.isChecked) f = f or Flags.AI_DENOISE
        if (bootBox.isChecked) f = f or Flags.BOOT_START
        return f
    }

    private fun startEngine() {
        val s = service
        if (s == null) {
            statusText.text = "Engine not connected yet. Make sure Shizuku is running and granted."
            refreshShizuku()
            return
        }
        val p = values.copyOf()
        val f = flags()
        val tone = (f and Flags.TONE) != 0
        val appCapture = prefs.getBoolean("appCapture", false)
        if (!tone && appCapture && !hasMicPermission()) {
            requestMic()
            statusText.text = "Allow the mic permission, then tap Start again."
            return
        }
        statusText.text = "Starting…"
        Thread {
            var r: String
            try {
                if (!tone && appCapture) {
                    r = startWithAppCapture(s, p, f)
                } else {
                    stopService(Intent(this, CaptureService::class.java))
                    r = s.start(p, f)
                    if (!tone && r.contains("MIC CAPTURE FAILED")) {
                        // Shell couldn't record: switch to recording in the app from now on.
                        prefs.edit().putBoolean("appCapture", true).apply()
                        if (hasMicPermission()) {
                            r = startWithAppCapture(s, p, f)
                        } else {
                            runOnUiThread { requestMic() }
                            r += "\n>> Switching to app mic mode. Allow the mic permission, then tap Start again."
                        }
                    }
                }
            } catch (t: Throwable) {
                r = "Start error: $t"
            }
            runOnUiThread { statusText.text = r }
        }.start()
    }

    private fun startWithAppCapture(s: IVoiceService, p: FloatArray, f: Int): String {
        val pipe = ParcelFileDescriptor.createPipe()
        CapturePipe.out = pipe[1]
        CapturePipe.flags = f
        s.attachPipe(pipe[0])
        pipe[0].close()
        val r = s.start(p, f or Flags.APP_CAPTURE)
        if (r.contains("RUNNING")) {
            startForegroundService(Intent(this, CaptureService::class.java))
        }
        return r
    }

    /** HyperOS/MIUI keeps its own Autostart list; other phones: the app's settings page. */
    private fun openAutostart() {
        val tries = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent("miui.intent.action.APP_PERM_EDITOR").setPackage("com.miui.securitycenter").putExtra("extra_pkgname", packageName),
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
        statusText.text = "Couldn't open it: Settings > Apps > VoiceLift > Autostart."
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMic() {
        requestPermissions(
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
            7,
        )
    }

    private fun stopEngine() {
        stopService(Intent(this, CaptureService::class.java))
        val s = service ?: return
        Thread {
            try {
                s.stop()
            } catch (_: Throwable) {
            }
            runOnUiThread { refreshStatus() }
        }.start()
    }

    private fun pushParams() {
        val s = service ?: return
        try {
            s.setParams(values.copyOf())
        } catch (_: Throwable) {
        }
    }

    private fun refreshStatus() {
        val s = service ?: return
        try {
            statusText.text = s.status()
        } catch (t: Throwable) {
            statusText.text = "Engine disconnected: $t"
            service = null
            bindRequested = false
        }
    }

    // ── Self test ───────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun recordTest() {
        if (!hasMicPermission()) {
            requestMic()
            testInfo.text = "Allow the mic permission, then tap again."
            return
        }
        if (testBusy) return
        testBusy = true
        testInfo.text = "Recording 15 s… talk, kiss, breathe like you would on a call."
        testWasProcessed = try { service?.status()?.startsWith("● RUNNING") == true } catch (_: Throwable) { false }
        Thread {
            var msg: String
            try {
                val sr = 48000
                val total = sr * 15
                val clip = ShortArray(total)
                val min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(min, sr))
                    .build()
                r.startRecording()
                var off = 0
                while (off < total) {
                    val n = r.read(clip, off, minOf(4800, total - off))
                    if (n <= 0) break
                    off += n
                }
                r.stop()
                r.release()
                val c = clip.copyOf(off)
                testClip = c
                runOnUiThread { testInfo.text = "Playing back…" }
                playClip(c)
                msg = "Done. That's roughly what call apps receive. Tap Play again to replay."
            } catch (t: Throwable) {
                msg = "Test failed: $t"
            }
            runOnUiThread {
                testInfo.text = msg
                testBusy = false
            }
        }.start()
    }

    private fun replayTest() {
        val c = testClip ?: run {
            testInfo.text = "Record a test first."
            return
        }
        if (testBusy) return
        testBusy = true
        Thread {
            try {
                playClip(c)
            } catch (_: Throwable) {
            }
            testBusy = false
        }.start()
    }

    private fun saveTest() {
        val c = testClip ?: run {
            testInfo.text = "Record a test first."
            return
        }
        val tag = if (testWasProcessed) "voicelift-ON" else "voicelift-OFF"
        val name = "test_${java.text.SimpleDateFormat("MMdd_HHmmss", java.util.Locale.US).format(java.util.Date())}_$tag.wav"
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/VoiceLift")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("could not create file")
            contentResolver.openOutputStream(uri)?.use { it.write(wav(c, 48000)) }
                ?: throw IllegalStateException("could not open file")
            testInfo.text = "Saved Download/VoiceLift/$name"
        } catch (t: Throwable) {
            testInfo.text = "Save failed: $t"
        }
    }

    private fun wav(c: ShortArray, sr: Int): ByteArray {
        val dataLen = c.size * 2
        val b = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sr).putInt(sr * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataLen)
        for (v in c) b.putShort(v)
        return b.array()
    }

    private fun playClip(c: ShortArray) {
        if (c.isEmpty()) return
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(48000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(c.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(c, 0, c.size)
        t.play()
        Thread.sleep(c.size * 1000L / 48000 + 300)
        t.stop()
        t.release()
    }

    // ── UI ──────────────────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "VoiceLift"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Your voice on every call: your bare mouth mic with your gold tone, the phone's call " +
                "filter switched off, and room/PC sound lowered only in your pauses. Tap Start."
            textSize = 14f
            setPadding(0, dp(6), 0, dp(12))
        })

        shizukuText = TextView(this).apply { textSize = 14f }
        root.addView(shizukuText)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        buttons.addView(Button(this).apply {
            text = "Start"
            textSize = 18f
            setOnClickListener { startEngine() }
        })
        buttons.addView(Button(this).apply {
            text = "Stop"
            textSize = 18f
            setOnClickListener { stopEngine() }
        })
        buttons.addView(Button(this).apply {
            text = "Grant Shizuku"
            setOnClickListener { grant() }
        })
        root.addView(buttons)

        goldBox = CheckBox(this).apply {
            text = "Gold voice (your pick: less nasal, deeper, light layers). Off = bare voice."
            isChecked = prefs.getBoolean("gold", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("gold", c).apply() }
        }
        deepBox = CheckBox(this).apply {
            text = "Deep mic (unprocessed): keeps your lowest notes and more crispness. Tap Start after changing."
            isChecked = prefs.getBoolean("deepMic", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("deepMic", c).apply() }
        }
        aiBox = CheckBox(this).apply {
            text = "AI background removal (DeepFilterNet): also during your words. Tap Start after changing."
            isChecked = prefs.getBoolean("aiDenoise", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("aiDenoise", c).apply() }
        }
        alsoMicBox = CheckBox(this).apply {
            text = "Everywhere: also camera/video apps (TikTok etc.) and voice typing"
            isChecked = prefs.getBoolean("alsoMic", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("alsoMic", c).apply() }
        }
        notesBox = CheckBox(this).apply {
            text = "Voice messages & recorders too (experimental: Messenger voice messages)"
            isChecked = prefs.getBoolean("voiceNotes", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("voiceNotes", c).apply() }
        }
        bootBox = CheckBox(this).apply {
            text = "Start by itself after the phone restarts (if it was on). Needs Autostart allowed for VoiceLift:"
            isChecked = prefs.getBoolean(AutoStart.PREF, true)
            setOnCheckedChangeListener { _, c ->
                prefs.edit().putBoolean(AutoStart.PREF, c).apply()
                val s = service
                if (s != null) Thread { runCatching { s.setAutoStart(c) } }.start()
            }
        }
        root.addView(goldBox)
        root.addView(deepBox)
        root.addView(aiBox)
        root.addView(alsoMicBox)
        root.addView(notesBox)
        root.addView(bootBox)
        root.addView(Button(this).apply {
            text = "Open Autostart settings"
            setOnClickListener { openAutostart() }
        })
        root.addView(TextView(this).apply {
            text = "Switch changes apply on the next Start."
            textSize = 12f
        })

        statusText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, dp(6))
            text = "Status will show here."
        }
        root.addView(statusText)

        root.addView(TextView(this).apply {
            text = "Self test"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "Records 15 s the way call apps do, then plays it back. Save puts it in Download/VoiceLift."
            textSize = 13f
        })
        val testRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        testRow.addView(Button(this).apply {
            text = "Record 15 s"
            setOnClickListener { recordTest() }
        })
        testRow.addView(Button(this).apply {
            text = "Play"
            setOnClickListener { replayTest() }
        })
        testRow.addView(Button(this).apply {
            text = "Save"
            setOnClickListener { saveTest() }
        })
        root.addView(testRow)
        testInfo = TextView(this).apply {
            textSize = 13f
            text = ""
        }
        root.addView(testInfo)

        // Everything else lives in a closed "Advanced" section so nothing gets bumped by accident.
        val adv = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (prefs.getBoolean("advOpen", false)) View.VISIBLE else View.GONE
        }
        root.addView(Button(this).apply {
            fun label() { text = if (adv.visibility == View.VISIBLE) "Advanced ▾" else "Advanced ▸" }
            label()
            setOnClickListener {
                adv.visibility = if (adv.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                prefs.edit().putBoolean("advOpen", adv.visibility == View.VISIBLE).apply()
                label()
            }
        })
        root.addView(adv)

        bypassBox = CheckBox(this).apply {
            text = "Phone call filter OFF (recommended)"
            isChecked = prefs.getBoolean("bypass", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("bypass", c).apply() }
        }
        rawBox2 = CheckBox(this).apply {
            text = "PURE path: bare mouth mic (untick = old build 10 processing)"
            isChecked = prefs.getBoolean("passthrough", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("passthrough", c).apply() }
        }
        gapBox = CheckBox(this).apply {
            text = "Background cut in your pauses only (pure path)"
            isChecked = prefs.getBoolean("gapcut", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("gapcut", c).apply() }
        }
        echoBox = CheckBox(this).apply {
            text = "Earpiece echo cut: she won't hear herself when the phone is at your ear (part of the background cut)"
            isChecked = prefs.getBoolean("echoCut", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("echoCut", c).apply() }
        }
        aecBox = CheckBox(this).apply {
            text = "Echo canceller: uses her voice from the call to remove her echo, also while you both talk"
            isChecked = prefs.getBoolean("aec", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("aec", c).apply() }
        }
        sleepBox = CheckBox(this).apply {
            text = "Auto-sleep when no app uses the mic (saves battery)"
            isChecked = prefs.getBoolean("autoSleep", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("autoSleep", c).apply() }
        }
        toneBox = CheckBox(this).apply {
            text = "Test tone (check routing, no mic)"
            isChecked = prefs.getBoolean("tone", false)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("tone", c).apply() }
        }
        rawBox = CheckBox(this).apply {
            text = "Raw mic"
            isChecked = prefs.getBoolean("raw", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("raw", c).apply() }
        }
        bottomBox = CheckBox(this).apply {
            text = "Bottom mic"
            isChecked = prefs.getBoolean("bottom", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("bottom", c).apply() }
        }
        for (v in listOf(bypassBox, sleepBox, rawBox2, gapBox, echoBox, aecBox, toneBox, rawBox, bottomBox)) adv.addView(v)
        adv.addView(TextView(this).apply {
            text = "Gold sliders apply live. The other sliders only matter with the PURE path unticked."
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        })
        val goldFirst = knobs.indices.filter { knobs[it].key.startsWith("g") } + knobs.indices.filter { !knobs[it].key.startsWith("g") }
        for (i in goldFirst) addSlider(adv, i)

        adv.addView(Button(this).apply {
            text = "Depth test: tap, then talk non-stop ~30 s"
            setOnClickListener {
                val s = service
                if (s == null) {
                    testInfo.text = "Engine not connected yet"
                } else {
                    testInfo.text = "Depth test running: talk non-stop in your normal voice for ~30 s…"
                    Thread {
                        val r = try { s.depthTest() } catch (t: Throwable) { "Depth test failed: ${t.message}" }
                        runOnUiThread { testInfo.text = r }
                    }.start()
                }
            }
        })
        adv.addView(Button(this).apply {
            text = "Save raw mics (last 15 s, for tuning)"
            setOnClickListener {
                val msg = try { service?.saveRaw() ?: "Start VoiceLift first" } catch (t: Throwable) { "Save failed: ${t.message}" }
                testInfo.text = msg
            }
        })
        adv.addView(Button(this).apply {
            text = "Reset sliders"
            setOnClickListener {
                for (i in knobs.indices) values[i] = knobs[i].def
                saveValues()
                pushParams()
                setContentView(buildUi())
                refreshShizuku()
            }
        })

        return ScrollView(this).apply {
            addView(
                root,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun addSlider(root: LinearLayout, i: Int) {
        val k = knobs[i]
        val steps = ((k.max - k.min) * 2).roundToInt() // 0.5 steps
        val label = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(6), 0, 0)
        }
        fun show() {
            label.text = "${k.label}: ${fmt(values[i])}${k.unit}"
        }
        show()
        val bar = SeekBar(this).apply {
            max = steps
            progress = ((values[i] - k.min) * 2).roundToInt().coerceIn(0, steps)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    values[i] = k.min + p / 2f
                    show()
                    if (fromUser) pushParams()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    saveValues()
                }
            })
        }
        root.addView(label)
        root.addView(bar)
    }

    private fun fmt(v: Float): String =
        if (v == v.roundToInt().toFloat()) v.roundToInt().toString() else String.format("%.1f", v)

    private fun saveValues() {
        val e = prefs.edit()
        for (i in knobs.indices) e.putFloat(knobs[i].key, values[i])
        e.apply()
    }

    companion object {
        private const val PRESET_VERSION = 8
    }
}
