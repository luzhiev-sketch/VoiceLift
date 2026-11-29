package com.luzhiev.voicelift

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Runs inside Shizuku's process (adb shell uid 2000), which holds
 * MODIFY_AUDIO_ROUTING. It registers an AudioPolicy "injection" mix: every app
 * that records with the VOICE_COMMUNICATION preset (Messenger, Discord,
 * WhatsApp...) gets its "mic" from our track instead of the hardware mic.
 * We capture the real mic raw, run the voice DSP, and write it into that track.
 */
class VoiceService : IVoiceService.Stub {

    private val baseCtx: Context?

    constructor() : super() {
        baseCtx = null
    }

    constructor(context: Context) : super() {
        baseCtx = context
        Thread({ autoStartIfWanted() }, "VoiceLift-auto").start()
    }

    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile private var running = false
    private var worker: Thread? = null
    private var policy: Any? = null
    private var mix: Any? = null
    private var track: AudioTrack? = null
    private var record: AudioRecord? = null
    private var audio: AudioManager? = null
    @Volatile private var pipeIn: InputStream? = null

    @Volatile private var params = FloatArray(6)
    @Volatile private var paramsVersion = 0
    @Volatile private var flags = 0
    @Volatile private var inDb = -120f
    @Volatile private var outDb = -120f
    @Volatile private var blocks = 0L
    @Volatile private var silentBlocks = 0L
    @Volatile private var errors = 0L
    @Volatile private var bypass: FilterBypass? = null
    @Volatile private var gap: GapCut? = null

    // Echo canceller: her voice as the call plays it (a copy), lined up with the mic blocks.
    @Volatile private var aec: Aec? = null
    private var refPolicy: Any? = null
    private var refRecord: AudioRecord? = null
    private val refFifo = FloatArray(SR)
    private var refRd = 0
    private var refWr = 0
    private var refFill = 0
    private var refDebt = 0
    private val refShorts = ShortArray(SR / 5 * 2)
    @Volatile private var aecNote = ""
    @Volatile private var refDb = -120f
    @Volatile private var aecUsed = false

    // Deep mic (UNPROCESSED): on this phone it's ~11 dB quieter and has the mics the other way round
    @Volatile private var capSrc = MediaRecorder.AudioSource.MIC
    private var swapCh = false
    private var inGain = 1f

    // Depth test: the engine's own mic pauses while it runs
    @Volatile private var testing = false
    @Volatile private var depthNote = ""
    @Volatile private var gold: Gold? = null
    @Volatile private var checkFeedback = false
    @Volatile private var feedbackFail = false
    private var fbBlocks = 0
    private var fbSame = 0
    @Volatile private var monitorThread: Thread? = null

    // Auto-sleep: mic + processing off while no app is listening, back on by itself when one is.
    @Volatile private var sleepable = false
    @Volatile private var wantAwake = true
    @Volatile private var asleep = false
    @Volatile private var whoListens = ""
    private val sleepLock = Object()
    private val monitorLock = Object()
    private var monitorKick = false
    private var lastListenAt = 0L
    private var lastMonitorErr = ""
    private var recCb: AudioManager.AudioRecordingCallback? = null
    private var cbThread: HandlerThread? = null
    private val startLock = Object()
    @Volatile private var autoErr = false
    @Volatile private var stereo = false
    @Volatile private var near: NearField? = null

    // Last 15 s of the raw mic input (interleaved stereo PCM16) for "Save raw mics".
    private val rawRing = ShortArray(SR * 15 * 3)   // top mic, mouth mic, her copy
    @Volatile private var rawPos = 0
    @Volatile private var rawFilled = false

    private fun log(msg: String) {
        synchronized(logLines) {
            logLines.addLast("${timeFmt.format(Date())} $msg")
            while (logLines.size > 40) logLines.removeFirst()
        }
    }

    private fun Throwable.msg(): String {
        var t: Throwable = this
        while (true) {
            val next = if (t is InvocationTargetException) t.targetException else t.cause
            if (next == null || next === t) break
            t = next
        }
        return "${t.javaClass.simpleName}: ${t.message}"
    }

    // ── AIDL ────────────────────────────────────────────────────────────────

    override fun destroy() {
        stopInternal()
        System.exit(0)
    }

    override fun exit() {
        destroy()
    }

    override fun start(p: FloatArray?, f: Int): String = synchronized(startLock) { startLocked(p, f) }

    private fun startLocked(p: FloatArray?, f: Int): String {
        feedbackFail = false
        checkFeedback = false
        stopInternal()
        if (p != null && p.size >= 6) params = p.copyOf()
        paramsVersion++
        flags = f
        blocks = 0; silentBlocks = 0; errors = 0
        log("start uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} flags=$f")

        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (t: Throwable) {
            log("hidden api bypass: ${t.msg()}")
        }

        val base = baseCtx
        if (base == null) {
            log("ERROR: Shizuku gave no Context (Shizuku too old?)")
            return status()
        }
        val ctx = try {
            base.createPackageContext("com.android.shell", 0)
        } catch (t: Throwable) {
            log("shell context failed: ${t.msg()}")
            base
        }
        log("context pkg=${ctx.opPackageName}")
        val am = ctx.getSystemService(AudioManager::class.java)
        if (am == null) {
            log("ERROR: no AudioManager")
            return status()
        }
        audio = am

        try {
            registerPolicy(ctx, am)
        } catch (t: Throwable) {
            log("POLICY FAILED: ${t.msg()}")
            cleanupPolicy()
            return status()
        }

        try {
            openTrack()
        } catch (t: Throwable) {
            log("INJECT TRACK FAILED: ${t.msg()}")
            stopInternal()
            return status()
        }

        if ((f and Flags.TONE) != 0) {
            log("test tone mode: injecting beeps, mic not used")
        } else if ((f and Flags.APP_CAPTURE) != 0) {
            if (pipeIn == null) {
                log("MIC CAPTURE FAILED: app mic pipe not attached")
                stopInternal()
                return status()
            }
            log("mic: captured by the VoiceLift app (pipe)")
        } else {
            try {
                shellPrep()
                openRecord(ShellContext(ctx), am)
            } catch (t: Throwable) {
                log("MIC CAPTURE FAILED: ${t.msg()}")
                stopInternal()
                return status()
            }
        }

        aecNote = ""
        aecUsed = false
        if ((f and Flags.HER_AEC) != 0 && (f and Flags.PASSTHROUGH) != 0 && stereo && record != null) {
            openHerVoice(ctx, am)
        }

        sleepable = (f and Flags.AUTOSLEEP) != 0 &&
            (f and (Flags.TONE or Flags.APP_CAPTURE or Flags.VOICENOTES)) == 0
        wantAwake = true
        asleep = false
        whoListens = ""
        lastListenAt = SystemClock.uptimeMillis()
        running = true
        worker = Thread({ loop() }, "VoiceLift-DSP").also { it.start() }
        if ((f and Flags.BYPASS_FILTER) != 0) {
            bypass = FilterBypass(am) { log(it) }
            log("phone filter bypass: on (watching call recordings)")
        }
        if (sleepable) log("auto-sleep: on (mic off while no app uses it, wakes by itself)")
        if (bypass != null || sleepable) startMonitor(am)
        if ((f and Flags.PASSTHROUGH) != 0) {
            log("pure path: your mouth mic (no build-10 processing)")
            if ((f and Flags.GAPCUT) != 0) {
                gap = GapCut(SR.toDouble(), echoCut = (f and Flags.ECHO_CUT) != 0)
                log("light background cut: only between your words (-10 dB)")
                if ((f and Flags.ECHO_CUT) != 0) log("earpiece echo cut: on (her voice from the top of the phone)")
            }
            if ((f and Flags.GOLD) != 0) {
                gold = Gold(SR.toDouble()).also { setGold(it, params) }
                log("gold voice: less nasal ${goldP(params, 9)} dB, depth ${goldP(params, 10)} dB, layers ${goldP(params, 11).toInt()}%")
            } else {
                log("gold voice off: bare voice")
            }
        }
        log("RUNNING. Call apps now hear VoiceLift.")
        saveAuto(params, flags)
        return status()
    }

    // ── Start on boot ───────────────────────────────────────────────────────
    // While VoiceLift is on, its settings sit in a small file only the engine (shell) uses. Stop
    // deletes it. When the engine is created again (phone restarted, Shizuku restarted, app
    // updated) and the file is there, it starts itself with those settings.

    private fun persistable(f: Int) = (f and Flags.BOOT_START) != 0 &&
        (f and (Flags.TONE or Flags.APP_CAPTURE or Flags.VOICENOTES)) == 0

    private fun saveAuto(p: FloatArray, f: Int) {
        try {
            val file = java.io.File(AUTO_FILE)
            if (!persistable(f)) {
                file.delete()
                return
            }
            val tmp = java.io.File("$AUTO_FILE.tmp")
            tmp.writeText("$f\n" + p.joinToString(",") + "\nv32\n")
            if (!tmp.renameTo(file)) throw java.io.IOException("rename failed")
            autoErr = false
        } catch (t: Throwable) {
            if (!autoErr) log("start on boot: can't save settings (${t.msg()})")
            autoErr = true
        }
    }

    private fun deleteAuto() {
        runCatching { java.io.File(AUTO_FILE).delete() }
    }

    private fun autoStartIfWanted() {
        SystemClock.sleep(300)
        val file = java.io.File(AUTO_FILE)
        if (!file.exists()) return
        val lines = try {
            file.readLines()
        } catch (t: Throwable) {
            log("start on boot: can't read settings (${t.msg()})")
            return
        }
        var f = lines.getOrNull(0)?.trim()?.toIntOrNull() ?: return
        // Saved by build 30 (no version line): turn on what's new since, like a fresh Start would.
        if (lines.size < 3) f = f or Flags.ECHO_CUT
        val ver = lines.getOrNull(2)?.trim()?.removePrefix("v")?.toIntOrNull() ?: 30
        if (ver < 32) f = f or Flags.HER_AEC
        val p = lines.getOrNull(1)?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.toFloatArray() ?: return
        if (!persistable(f) || p.size < 6) return
        synchronized(startLock) {
            if (running) return
            log("starting by itself (VoiceLift was on before)")
            startLocked(p, f)
        }
    }

    override fun setAutoStart(on: Boolean) {
        synchronized(startLock) {
            flags = if (on) flags or Flags.BOOT_START else flags and Flags.BOOT_START.inv()
            if (on && running) saveAuto(params, flags) else if (!on) deleteAuto()
            log(if (on) "start on boot: on" else "start on boot: off")
        }
    }

    override fun stop() {
        synchronized(startLock) {
            deleteAuto()
            stopInternal()
            closePipe()
        }
        log("stopped, normal mic restored")
    }

    override fun attachPipe(pfd: ParcelFileDescriptor?) {
        closePipe()
        if (pfd != null) {
            pipeIn = ParcelFileDescriptor.AutoCloseInputStream(pfd)
            log("app mic pipe attached")
        }
    }

    private fun closePipe() {
        try {
            pipeIn?.close()
        } catch (_: Throwable) {
        }
        pipeIn = null
    }

    /** Make sure the shell identity is allowed to record. Harmless if already allowed. */
    private fun shellPrep() {
        for (cmd in listOf(
            "pm grant com.android.shell android.permission.RECORD_AUDIO",
            "appops set com.android.shell RECORD_AUDIO allow",
        )) {
            try {
                val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "$cmd 2>&1"))
                val out = p.inputStream.bufferedReader().readText().trim()
                p.waitFor()
                if (out.isNotEmpty()) log("${cmd.substringBefore(' ')}: ${out.take(90)}")
            } catch (t: Throwable) {
                log("$cmd failed: ${t.msg()}")
            }
        }
    }

    /** Context that tells the audio system we are com.android.shell (uid 2000), which we really are. */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        private val attribution = AttributionSource.Builder(Process.myUid())
            .setPackageName("com.android.shell")
            .build()

        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionSource(): AttributionSource = attribution
    }

    override fun setParams(p: FloatArray?) {
        if (p != null && p.size >= 6) {
            params = p.copyOf()
            paramsVersion++
            if (running && persistable(flags)) saveAuto(params, flags)
        }
    }

    override fun status(): String {
        val sb = StringBuilder()
        if (depthNote.isNotEmpty()) sb.append("DEPTH TEST: $depthNote\n")
        if (running) {
            sb.append("● RUNNING").append(if ((flags and Flags.TONE) != 0) "  (test tone)" else "").append('\n')
            if (asleep) {
                sb.append("asleep (saving battery): no app is using your mic.\n")
                sb.append("Wakes by itself when a call or voice room starts.\n")
            } else {
                sb.append(String.format(Locale.US, "in %.0f dB   out %.0f dB\n", inDb, outDb))
                if (sleepable) {
                    val w = whoListens
                    sb.append(if (w.isEmpty()) "awake: no app using the mic, sleeping in a few seconds\n" else "awake: $w is using the mic\n")
                }
            }
            sb.append("blocks $blocks   silent $silentBlocks   errors $errors\n")
            bypass?.let { sb.append(it.summary).append('\n') }
            if ((flags and Flags.HER_AEC) != 0 && (flags and Flags.PASSTHROUGH) != 0) {
                val ae = aec
                sb.append(
                    when {
                        ae == null -> "echo canceller: off (${aecNote.ifEmpty { "needs both mics" }})\n"
                        ae.delayMs() < 0 -> String.format(Locale.US, "echo canceller: ready, waiting for her to talk (her voice %.0f dB)\n", refDb)
                        !ae.active() -> String.format(Locale.US, "echo canceller: her voice ok (%.0f dB), no echo found to remove\n", refDb)
                        else -> String.format(Locale.US, "echo canceller: removing her echo, about %.0f dB (delay %d ms)\n", ae.erleDb(), ae.delayMs())
                    },
                )
            }
            gap?.let {
                sb.append(if (it.cutting) "background cut: cutting (you're quiet)\n" else "background cut: open (you're talking)\n")
                if ((flags and Flags.ECHO_CUT) != 0) {
                    sb.append(String.format(Locale.US, "earpiece echo cut: %s, her voice cut %.0f s so far\n",
                        if (it.echoCutting) "cutting now" else "ready", it.echoSeconds))
                }
            }
            val nf = near
            if (feedbackFail) sb.append("VOICE MESSAGES MODE FAILED on this phone: untick it and Start again\n")
            if ((flags and Flags.PASSTHROUGH) == 0) {
                sb.append(if (stereo && nf != null) nf.describe() else "1 mic (no close-voice focus)").append('\n')
            } else if (stereo && nf != null) {
                sb.append("mouth mic: ch1, your voice ${nf.voiceDiffDb()} dB louder there\n")
            }
        } else {
            sb.append("○ stopped\n")
        }
        sb.append("──────────\n")
        synchronized(logLines) {
            for (l in logLines) sb.append(l).append('\n')
        }
        return sb.toString()
    }

    // ── Setup ───────────────────────────────────────────────────────────────

    private fun registerPolicy(ctx: Context, am: AudioManager) {
        // Rule: match every recorder using the VOICE_COMMUNICATION preset.
        val attrB = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getMethod("setCapturePreset", Int::class.javaPrimitiveType)
            .invoke(attrB, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        val attr = attrB.build()

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleB = ruleBCls.getConstructor().newInstance()
        val addRule = ruleBCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        addRule.invoke(ruleB, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET, attr)
        if ((flags and Flags.ALSO_MIC) != 0) {
            // Everywhere: plain mic (voice notes, recorders, Discord on some phones), camera/video
            // (TikTok, Instagram, Snapchat), voice typing. Never the preset VoiceLift itself records with.
            // Not MIC: VoiceLift records with MIC itself (see Flags.captureSource).
            val presets = mutableListOf(
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )
            // with the deep mic VoiceLift itself records UNPROCESSED, so it can't feed it to others
            if ((flags and Flags.DEEP_MIC) == 0) presets += MediaRecorder.AudioSource.UNPROCESSED
            for (pr in presets) {
                val b = AudioAttributes.Builder()
                AudioAttributes.Builder::class.java
                    .getMethod("setCapturePreset", Int::class.javaPrimitiveType)
                    .invoke(b, pr)
                addRule.invoke(ruleB, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET, b.build())
            }
            log("everywhere: also feeding camera/video, voice typing, unprocessed")
        }
        if ((flags and Flags.VOICENOTES) != 0) {
            // Plain-mic apps (voice messages, recorders) use MIC, which VoiceLift itself records with.
            // Only safe if VoiceLift's own uid is excluded from the mix; otherwise skip it entirely.
            try {
                ruleBCls.getMethod("excludeMixRule", Int::class.javaPrimitiveType, Any::class.java)
                    .invoke(ruleB, RULE_MATCH_UID, Process.myUid())
                val b = AudioAttributes.Builder()
                AudioAttributes.Builder::class.java
                    .getMethod("setCapturePreset", Int::class.javaPrimitiveType)
                    .invoke(b, MediaRecorder.AudioSource.MIC)
                addRule.invoke(ruleB, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET, b.build())
                log("voice messages: also feeding plain-mic apps (VoiceLift itself excluded)")
                checkFeedback = true
            } catch (t: Throwable) {
                log("voice messages: not possible on this phone (${t.msg()})")
            }
        }
        val rule = ruleBCls.getMethod("build").invoke(ruleB)

        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixB = mixBCls.getConstructor(ruleCls).newInstance(rule)
        mixBCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixB, mixFormat())
        mixBCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixB, ROUTE_FLAG_LOOP_BACK)
        val m = mixBCls.getMethod("build").invoke(mixB)

        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val polB = polBCls.getConstructor(Context::class.java).newInstance(ctx)
        polBCls.getMethod("addMix", mixCls).invoke(polB, m)
        val pol = polBCls.getMethod("build").invoke(polB)

        val res = AudioManager::class.java.getMethod("registerAudioPolicy", polCls).invoke(am, pol) as Int
        log("registerAudioPolicy -> $res")
        if (res != 0) throw IllegalStateException("registerAudioPolicy returned $res (no MODIFY_AUDIO_ROUTING?)")
        policy = pol
        mix = m
        try {
            log("mix address=${mixCls.getMethod("getRegistration").invoke(m)}")
        } catch (_: Throwable) {
        }
    }

    private fun mixFormat(): AudioFormat = AudioFormat.Builder()
        .setSampleRate(SR)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        // 0xC is valid both as an output (FL|FR) and input (L|R) mask.
        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
        .build()

    private fun openTrack() {
        val pol = policy ?: throw IllegalStateException("no policy")
        val m = mix ?: throw IllegalStateException("no mix")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val t = try {
            pol.javaClass.getMethod("createAudioTrackSource", mixCls).invoke(pol, m) as AudioTrack
        } catch (e: Throwable) {
            log("createAudioTrackSource failed: ${e.msg()}, trying manual track")
            manualTrack(m)
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            throw IllegalStateException("inject track not initialized")
        }
        t.play()
        track = t
        log("inject track ok ${t.sampleRate} Hz, ${t.channelCount} ch")
    }

    private fun manualTrack(m: Any): AudioTrack {
        val reg = m.javaClass.getMethod("getRegistration").invoke(m) as String
        val ab = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java.getMethod("setUsage", Int::class.javaPrimitiveType)
            .invoke(ab, USAGE_VIRTUAL_SOURCE)
        val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
        addTag.invoke(ab, "addr=$reg")
        addTag.invoke(ab, "fixedVolume")
        val fmt = mixFormat()
        val min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(ab.build())
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(max(min, SR / 10 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun buildRecord(ctx: Context, src: Int, mask: Int): AudioRecord? {
        return try {
            val fmt = AudioFormat.Builder()
                .setSampleRate(SR)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(mask)
                .build()
            val min = AudioRecord.getMinBufferSize(SR, mask, AudioFormat.ENCODING_PCM_FLOAT)
            val r = AudioRecord.Builder()
                .setContext(ctx)
                .setAudioSource(src)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(min, SR / 5 * 8))
                .build()
            if (r.state == AudioRecord.STATE_INITIALIZED) r else {
                r.release(); null
            }
        } catch (t: Throwable) {
            log("record ${if (mask == AudioFormat.CHANNEL_IN_STEREO) "stereo" else "mono"}: ${t.msg()}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecord(ctx: Context, am: AudioManager) {
        val unprocessedOk = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val src = Flags.captureSource(flags, unprocessedOk)
        capSrc = src
        val deep = src == MediaRecorder.AudioSource.UNPROCESSED
        // +5 dB, not +11: unprocessed has bigger peaks (no phone limiter), and +11 pushed his loud
        // words up to ~9 dB past full scale into gold's limiter (squashed 7% of the time)
        inGain = if (deep) 10f.pow(5f / 20f) else 1f
        swapCh = false
        // Both mics if the phone allows it: lets VoiceLift tell your close voice from far sound.
        var r = buildRecord(ctx, src, AudioFormat.CHANNEL_IN_STEREO)
        stereo = r != null && r.channelCount == 2
        if (stereo) {
            near = NearField().also { it.setFocus(focusOf(params)) }
            r!!.startRecording()
            if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record = r
                swapCh = deep   // unprocessed: mouth mic comes in on ch0, put it back on ch1
                log("mic ok, 2 mics, source=${Flags.sourceName(src)}" + if (deep) " (deep mic: +5 dB, mics swapped back, depth boost 9 dB less)" else "")
                return
            }
            log("stereo mic did not start, trying 1 mic")
            r.release()
            stereo = false
            near = null
        }
        r = buildRecord(ctx, src, AudioFormat.CHANNEL_IN_MONO)
            ?: throw IllegalStateException("AudioRecord not initialized (mic permission for shell?)")
        if ((flags and Flags.BOTTOM_MIC) != 0) {
            val bottom = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == "bottom"
            }
            if (bottom != null) {
                r.setPreferredDevice(bottom)
                log("using bottom mic")
            } else {
                log("bottom mic not found, using default")
            }
        }
        r.startRecording()
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            r.release()
            throw IllegalStateException("mic did not start recording (as ${ctx.opPackageName})")
        }
        record = r
        log("mic ok, source=${Flags.sourceName(src)} (unprocessed supported=$unprocessedOk)")
    }

    private fun goldP(p: FloatArray, i: Int): Double = (if (p.size > i) p[i] else Dsp.DEFAULTS[i]).toDouble()
    // The depth slider made up for the normal mic cutting your low notes; the deep mic keeps them,
    // so 9 dB less boost (slider 9 = natural, anything above adds extra).
    private fun setGold(g: Gold, p: FloatArray) = g.set(
        goldP(p, 9),
        if (capSrc == MediaRecorder.AudioSource.UNPROCESSED) (goldP(p, 10) - 9.0).coerceAtLeast(0.0) else goldP(p, 10),
        goldP(p, 11) / 100.0,
    )

    private fun focusOf(p: FloatArray): Double =
        if (p.size > 8) (p[8] / 100f).toDouble() else (Dsp.DEFAULTS[8] / 100f).toDouble()

    private fun keepRaw(a: Float, b: Float, c: Float = 0f) {
        val pos = rawPos
        rawRing[pos] = (a.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        rawRing[pos + 1] = (b.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        rawRing[pos + 2] = (c.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        val np = pos + 3
        if (np >= rawRing.size) {
            rawPos = 0; rawFilled = true
        } else rawPos = np
    }

    override fun saveRaw(): String {
        return try {
            val end = rawPos
            val total = if (rawFilled) rawRing.size else end
            if (total < SR * 3 * 2) return if (running && asleep) "VoiceLift is asleep (no app is using the mic). Start the self test or a call, talk ~15 s, then tap this" else if (running) "Talk a few more seconds, then tap again" else "VoiceLift is stopped: tap Start, talk ~15 s, then tap this while it is still running"
            val all = ShortArray(total)
            if (rawFilled) {
                System.arraycopy(rawRing, end, all, 0, rawRing.size - end)
                System.arraycopy(rawRing, 0, all, rawRing.size - end, end)
            } else System.arraycopy(rawRing, 0, all, 0, end)
            // 3 channels (top mic, mouth mic, her copy) when the echo canceller had her voice
            val ch = if (aecUsed) 3 else 2
            val frames = total / 3
            val pcm = ShortArray(frames * ch)
            for (i in 0 until frames) for (c in 0 until ch) pcm[i * ch + c] = all[i * 3 + c]
            val dir = java.io.File("/sdcard/Download/VoiceLift")
            dir.mkdirs()
            val name = "raw_" + SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date()) +
                (if (stereo) "_2mic" else "_1mic") + (if (aecUsed) "_her" else "") + ".wav"
            val f = java.io.File(dir, name)
            val bb = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val dataLen = pcm.size * 2
            bb.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
            bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort()).putInt(SR).putInt(SR * 2 * ch)
                .putShort((2 * ch).toShort()).putShort(16)
            bb.put("data".toByteArray()).putInt(dataLen)
            for (v in pcm) bb.putShort(v)
            f.writeBytes(bb.array())
            log("saved ${f.path}")
            "Saved Download/VoiceLift/$name"
        } catch (t: Throwable) {
            log("save raw failed: ${t.msg()}")
            "Save failed: ${t.msg()}"
        }
    }

    // ── Auto-sleep + filter bypass watcher ─────────────────────────────────

    /** Presets VoiceLift feeds (see registerPolicy). An app recording with one of them hears VoiceLift. */
    private fun fedPresets(f: Int): Set<Int> {
        val s = mutableSetOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        if ((f and Flags.ALSO_MIC) != 0) {
            s += MediaRecorder.AudioSource.CAMCORDER
            s += MediaRecorder.AudioSource.VOICE_RECOGNITION
            if ((f and Flags.DEEP_MIC) == 0) s += MediaRecorder.AudioSource.UNPROCESSED
        }
        return s
    }

    private fun kickMonitor() {
        synchronized(monitorLock) {
            monitorKick = true
            monitorLock.notifyAll()
        }
    }

    /**
     * One watcher for both jobs. Android tells us the moment any app starts or stops recording
     * (recording callback); a check every 0.7 s is the backup in case that message never comes.
     */
    private fun startMonitor(am: AudioManager) {
        val fed = fedPresets(flags)
        try {
            val ht = HandlerThread("VoiceLift-rec-cb").also { it.start() }
            cbThread = ht
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    kickMonitor()
                }
            }
            am.registerAudioRecordingCallback(cb, Handler(ht.looper))
            recCb = cb
        } catch (t: Throwable) {
            log("recording watch: ${t.msg()} (checking every 0.7 s instead)")
        }
        lastMonitorErr = ""
        monitorThread = Thread({
            while (running) {
                try {
                    val configs = am.activeRecordingConfigurations
                    bypass?.update(configs)
                    if (sleepable) decideSleep(configs, fed)
                } catch (t: Throwable) {
                    val m = t.msg()
                    if (m != lastMonitorErr) log("watcher: $m")
                    lastMonitorErr = m
                    // Can't see who records: stay awake rather than risk a silent call.
                    if (sleepable && !wantAwake) setAwake(true)
                    lastListenAt = SystemClock.uptimeMillis()
                }
                synchronized(monitorLock) {
                    if (running && !monitorKick) {
                        try {
                            monitorLock.wait(700)
                        } catch (_: InterruptedException) {
                        }
                    }
                    monitorKick = false
                }
            }
            bypass?.releaseAll()
        }, "VoiceLift-monitor").also { it.start() }
    }

    private fun decideSleep(configs: List<AudioRecordingConfiguration>, fed: Set<Int>) {
        val now = SystemClock.uptimeMillis()
        val users = configs.filter { it.clientAudioSource in fed }
        if (users.isNotEmpty()) {
            lastListenAt = now
            whoListens = users.map { presetLabel(it.clientAudioSource) }.distinct().joinToString(" + ")
            if (!wantAwake) {
                log("waking up: $whoListens started")
                setAwake(true)
            }
        } else {
            whoListens = ""
            if (wantAwake && now - lastListenAt >= SLEEP_AFTER_MS) {
                log("asleep: no app is using the mic (wakes by itself)")
                setAwake(false)
            }
        }
    }

    private fun presetLabel(src: Int): String = when (src) {
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "a call / voice chat"
        MediaRecorder.AudioSource.CAMCORDER -> "camera / video"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice typing"
        MediaRecorder.AudioSource.UNPROCESSED -> "a recorder"
        else -> "an app"
    }

    private fun setAwake(v: Boolean) {
        wantAwake = v
        synchronized(sleepLock) { sleepLock.notifyAll() }
    }

    /** Mic off, inject track paused. Processing state is kept, so waking is instant. */
    private fun pauseHw() {
        try {
            record?.stop()
        } catch (t: Throwable) {
            log("mic stop: ${t.msg()}")
        }
        try {
            track?.pause()
            track?.flush()
        } catch (t: Throwable) {
            log("track pause: ${t.msg()}")
        }
        try {
            refRecord?.stop()
        } catch (_: Throwable) {
        }
        asleep = true
        inDb = -120f
        outDb = -120f
    }

    private fun resumeHw(): Boolean {
        try {
            track?.play()
        } catch (t: Throwable) {
            log("track play: ${t.msg()}")
        }
        val r = record
        if (r == null) {
            asleep = false
            return true
        }
        return try {
            r.startRecording()
            val ok = r.recordingState == AudioRecord.RECORDSTATE_RECORDING
            if (ok) {
                gap?.clearDelay()
                refRecord?.let { rr ->
                    // both streams restart, so their timing changes: the canceller starts fresh
                    try {
                        rr.startRecording()
                    } catch (_: Throwable) {
                    }
                    refRd = 0
                    refWr = 0
                    refFill = 0
                    refDebt = 0
                    aec = Aec()
                }
                asleep = false
            } else {
                errors++
                if (errors % 20 == 1L) log("mic didn't restart yet, retrying")
            }
            ok
        } catch (t: Throwable) {
            errors++
            if (errors % 20 == 1L) log("mic restart: ${t.msg()}")
            false
        }
    }

    // ── Depth test ──────────────────────────────────────────────────────────

    /**
     * Your base note is ~76 Hz, and the Poco's normal mic mode cuts everything under ~90 Hz by
     * ~26 dB. This records ~5 s from each mic mode and measures how much of 60-90 Hz each keeps
     * compared with 150-300 Hz (Samsung recording: about 0 dB; Poco normal mic: about -28 dB).
     */
    @SuppressLint("MissingPermission")
    override fun depthTest(): String {
        val base = baseCtx ?: return "Engine has no context (Shizuku too old?)"
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (_: Throwable) {
        }
        val ctx = try {
            base.createPackageContext("com.android.shell", 0)
        } catch (_: Throwable) {
            base
        }
        try {
            shellPrep()
        } catch (_: Throwable) {
        }
        val sctx = ShellContext(ctx)
        val modes = listOf(
            MediaRecorder.AudioSource.MIC to "normal mic",
            MediaRecorder.AudioSource.UNPROCESSED to "unprocessed",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "voice typing",
            MediaRecorder.AudioSource.CAMCORDER to "camera",
            MediaRecorder.AudioSource.VOICE_PERFORMANCE to "performance",
        )
        val dir = java.io.File("/sdcard/Download/VoiceLift")
        dir.mkdirs()
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        val sb = StringBuilder("Depth test (your lowest notes, 60-90 Hz):\n")
        testing = true
        synchronized(sleepLock) { sleepLock.notifyAll() }
        SystemClock.sleep(400)
        try {
            for ((src, name) in modes) {
                depthNote = "recording '$name', keep talking"
                var ch = 2
                var r = buildRecord(sctx, src, AudioFormat.CHANNEL_IN_STEREO)
                if (r == null || r.channelCount != 2) {
                    r?.release()
                    r = buildRecord(sctx, src, AudioFormat.CHANNEL_IN_MONO)
                    ch = 1
                }
                if (r == null) {
                    sb.append("• $name: can't open on this phone\n")
                    continue
                }
                val data = FloatArray(SR * 5 * ch)
                var got = 0
                try {
                    r.startRecording()
                    if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val t0 = SystemClock.uptimeMillis()
                        while (got < data.size && SystemClock.uptimeMillis() - t0 < 8000) {
                            val n = r.read(data, got, minOf(4800 * ch, data.size - got), AudioRecord.READ_BLOCKING)
                            if (n <= 0) break
                            got += n
                        }
                    }
                    r.stop()
                } catch (_: Throwable) {
                }
                r.release()
                if (got < SR * ch) {
                    sb.append("• $name: no sound came in\n")
                    continue
                }
                val frames = got / ch
                val mouth = FloatArray(frames) { i -> if (ch == 2) data[2 * i + 1] else data[i] }
                val (low, lvl) = lowEnd(mouth)
                val verdict = when {
                    lvl < -60 -> "too quiet to judge"
                    low > -10 -> "your low notes are THERE"
                    low > -20 -> "partly there"
                    else -> "cut off"
                }
                sb.append(String.format(Locale.US, "• %s: %s (%.0f dB, level %.0f dB, %d mic%s)\n",
                    name, verdict, low, lvl, ch, if (ch == 2) "s" else ""))
                saveWav(java.io.File(dir, "depth_${stamp}_${name.replace(' ', '_')}.wav"), data, got, ch)
            }
            sb.append("Saved in Download/VoiceLift (depth_$stamp...)")
        } finally {
            depthNote = ""
            testing = false
            synchronized(sleepLock) { sleepLock.notifyAll() }
        }
        log(sb.toString().replace("\n", " | "))
        return sb.toString()
    }

    /** dB of 60-90 Hz vs 150-300 Hz over the louder half of the 10 ms frames; and level. */
    private fun lowEnd(x: FloatArray): Pair<Double, Double> {
        val s = SR.toDouble()
        val a = listOf(
            Biquad().apply { highPass(55.0, 0.707, s) }, Biquad().apply { highPass(55.0, 0.707, s) },
            Biquad().apply { lowPass(90.0, 0.707, s) }, Biquad().apply { lowPass(90.0, 0.707, s) },
        )
        val b = listOf(Biquad().apply { highPass(150.0, 0.707, s) }, Biquad().apply { lowPass(300.0, 0.707, s) })
        val n = x.size / 480
        val ea = DoubleArray(n)
        val eb = DoubleArray(n)
        var tot = 0.0
        for (f in 0 until n) {
            for (i in f * 480 until (f + 1) * 480) {
                var va = x[i].toDouble()
                for (q in a) va = q.process(va)
                var vb = x[i].toDouble()
                for (q in b) vb = q.process(vb)
                ea[f] += va * va
                eb[f] += vb * vb
                tot += x[i].toDouble() * x[i]
            }
        }
        val order = (0 until n).sortedByDescending { eb[it] }.take(maxOf(1, n / 2))
        var sa = 0.0
        var sbb = 0.0
        for (f in order) {
            sa += ea[f]
            sbb += eb[f]
        }
        return Pair(10 * log10((sa + 1e-20) / (sbb + 1e-20)), 10 * log10(tot / x.size + 1e-20))
    }

    private fun saveWav(f: java.io.File, data: FloatArray, n: Int, ch: Int) {
        try {
            val bb = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray())
            bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort()).putInt(SR).putInt(SR * 2 * ch)
                .putShort((2 * ch).toShort()).putShort(16)
            bb.put("data".toByteArray()).putInt(n * 2)
            for (i in 0 until n) bb.putShort((data[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            f.writeBytes(bb.array())
        } catch (t: Throwable) {
            log("depth test save: ${t.msg()}")
        }
    }

    // ── Her voice (for the echo canceller) ─────────────────────────────────

    /**
     * A second, separate audio policy that gets a copy of what call apps play (usage
     * VOICE_COMMUNICATION) while it still plays normally (loop back + render). Needs
     * CAPTURE_VOICE_COMMUNICATION_OUTPUT, which the shell has. If anything fails, VoiceLift just
     * runs without the echo canceller.
     */
    private fun openHerVoice(ctx: Context, am: AudioManager) {
        try {
            val attr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleB = ruleBCls.getConstructor().newInstance()
            ruleBCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                .invoke(ruleB, RULE_MATCH_ATTRIBUTE_USAGE, attr)
            val rule = ruleBCls.getMethod("build").invoke(ruleB)
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixB = mixBCls.getConstructor(ruleCls).newInstance(rule)
            mixBCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixB, mixFormat())
            mixBCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixB, ROUTE_FLAG_LOOP_BACK_RENDER)
            val m = mixBCls.getMethod("build").invoke(mixB)
            val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            val polBCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val polB = polBCls.getConstructor(Context::class.java).newInstance(ctx)
            polBCls.getMethod("addMix", mixCls).invoke(polB, m)
            val pol = polBCls.getMethod("build").invoke(polB)
            val res = AudioManager::class.java.getMethod("registerAudioPolicy", polCls).invoke(am, pol) as Int
            if (res != 0) {
                aecNote = "Android didn't allow her voice copy ($res)"
                log("echo canceller: $aecNote")
                return
            }
            refPolicy = pol
            // createAudioRecordSink checks MODIFY_AUDIO_ROUTING for the *calling* app: start() runs
            // inside a call from the VoiceLift app (no such permission), so it returned null. Check
            // as the engine itself (shell) instead; if it still fails, build the recorder by hand.
            val sink = try {
                val token = Binder.clearCallingIdentity()
                try {
                    pol.javaClass.getMethod("createAudioRecordSink", mixCls).invoke(pol, m) as AudioRecord?
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            } catch (t: Throwable) {
                log("echo canceller: record sink: ${t.msg()}")
                null
            }
            val rec = sink ?: manualRecordSink(ShellContext(ctx), m).also { log("echo canceller: built her-voice recorder by hand") }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw IllegalStateException("her voice recorder didn't open")
            }
            rec.startRecording()
            refRecord = rec
            refRd = 0
            refWr = 0
            refFill = 0
            refDebt = 0
            aec = Aec()
            aecUsed = true
            log("echo canceller: on (gets her voice from the call, ${rec.channelCount} ch)")
        } catch (t: Throwable) {
            aecNote = "can't get her voice: ${t.msg()}"
            log("echo canceller: $aecNote")
            closeHerVoice()
        }
    }

    /** Same recorder createAudioRecordSink would make: remote submix of this mix's address. */
    @SuppressLint("MissingPermission")
    private fun manualRecordSink(ctx: Context, m: Any): AudioRecord {
        val reg = m.javaClass.getMethod("getRegistration").invoke(m) as String
        val ab = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(ab, MediaRecorder.AudioSource.REMOTE_SUBMIX)
        val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
        addTag.invoke(ab, "addr=$reg")
        addTag.invoke(ab, "fixedVolume")
        val fmt = mixFormat()
        val min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val b = AudioRecord.Builder().setContext(ctx)
        AudioRecord.Builder::class.java.getMethod("setAudioAttributes", AudioAttributes::class.java).invoke(b, ab.build())
        return b.setAudioFormat(fmt).setBufferSizeInBytes(max(min, SR / 10 * 4) * 2).build()
    }

    /** Her copy for this mic block: everything that arrived goes in, exactly [n] samples come out. */
    private fun readHer(dst: FloatArray, n: Int) {
        val rr = refRecord
        if (rr != null) {
            val got = try {
                rr.read(refShorts, 0, refShorts.size, AudioRecord.READ_NON_BLOCKING)
            } catch (_: Throwable) {
                -1
            }
            val ch = rr.channelCount.coerceAtLeast(1)
            var e = 0.0
            var i = 0
            while (i + ch <= got) {
                var v = 0f
                for (c in 0 until ch) v += refShorts[i + c]
                v /= (32768f * ch)
                e += v * v
                refFifo[refWr] = v
                refWr = (refWr + 1) % refFifo.size
                if (refFill < refFifo.size) refFill++ else refRd = (refRd + 1) % refFifo.size
                i += ch
            }
            if (got > 0) refDb = (10 * log10(e / (got / ch) + 1e-12)).toFloat()
        }
        // Her copy must stay in step with the mic sample for sample, or the canceller loses its
        // lock. If it ran short (zeros were used), skip the same number of samples once more has
        // arrived; never keep more than 0.2 s waiting.
        while (refDebt > 0 && refFill > n + REF_CUSHION) {
            refRd = (refRd + 1) % refFifo.size
            refFill--
            refDebt--
        }
        while (refFill > SR / 5) {
            refRd = (refRd + 1) % refFifo.size
            refFill--
        }
        for (k in 0 until n) {
            if (refFill > 0) {
                dst[k] = refFifo[refRd]
                refRd = (refRd + 1) % refFifo.size
                refFill--
            } else {
                dst[k] = 0f
                refDebt++
            }
        }
    }

    private fun closeHerVoice() {
        refRecord?.let {
            try {
                it.stop()
            } catch (_: Throwable) {
            }
            it.release()
        }
        refRecord = null
        aec = null
        val pol = refPolicy ?: return
        try {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", pol.javaClass).invoke(audio, pol)
        } catch (_: Throwable) {
            try {
                AudioManager::class.java.getMethod("unregisterAudioPolicyAsync", pol.javaClass).invoke(audio, pol)
            } catch (_: Throwable) {
            }
        }
        refPolicy = null
    }

    // ── Audio loop ──────────────────────────────────────────────────────────

    private fun loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val dsp = Dsp(SR.toDouble())
        var ver = -1
        val n = 480 // 10 ms
        val buf = FloatArray(n)
        val sbuf = FloatArray(n * 2)
        val vbuf = FloatArray(n)
        val topIn = FloatArray(n)
        val mouthIn = FloatArray(n)
        val mouthOut = FloatArray(n)
        val refBlk = FloatArray(n)
        fbBlocks = 0
        fbSame = 0
        rawPos = 0; rawFilled = false
        val out = ShortArray(n * 2)
        val tone = (flags and Flags.TONE) != 0
        val fromPipe = !tone && (flags and Flags.APP_CAPTURE) != 0
        val pipeBytes = ByteArray(n * 4)
        val pipeFloats = ByteBuffer.wrap(pipeBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        var phase = 0.0
        var toneSample = 0L
        val step = 2.0 * PI * 440.0 / SR
        var hwOn = true

        while (running) {
            try {
                if ((sleepable && !wantAwake) || testing) {
                    if (hwOn) {
                        pauseHw()
                        hwOn = false
                    }
                    synchronized(sleepLock) {
                        while (running && ((sleepable && !wantAwake) || testing)) sleepLock.wait(1000)
                    }
                    continue
                }
                if (!hwOn) {
                    if (!resumeHw()) {
                        SystemClock.sleep(300)
                        continue
                    }
                    hwOn = true
                }
                if (ver != paramsVersion) {
                    ver = paramsVersion
                    dsp.set(params)
                    gold?.let { setGold(it, params) }
                    near?.setFocus(focusOf(params))
                }
                val got: Int
                if (tone) {
                    // Beep 0.25 s on / 0.35 s off: noise filters remove steady hums, not beeps.
                    for (i in 0 until n) {
                        val pos = toneSample % (SR * 6 / 10)
                        val on = pos < SR / 4
                        buf[i] = if (on) (0.35 * sin(phase) + 0.15 * sin(2 * phase) + 0.08 * sin(3 * phase)).toFloat() else 0f
                        phase += step
                        if (phase > 2 * PI) phase -= 2 * PI
                        toneSample++
                    }
                    got = n
                } else if (fromPipe) {
                    val input = pipeIn
                    var off = 0
                    while (input != null && off < pipeBytes.size) {
                        val r = input.read(pipeBytes, off, pipeBytes.size - off)
                        if (r < 0) break
                        off += r
                    }
                    if (off < pipeBytes.size) {
                        errors++
                        if (errors % 50 == 1L) log("app mic pipe closed (open VoiceLift and tap Start)")
                        SystemClock.sleep(50)
                        continue
                    }
                    pipeFloats.rewind()
                    pipeFloats.get(buf, 0, n)
                    got = n
                } else if (stereo) {
                    val r = record?.read(sbuf, 0, n * 2, AudioRecord.READ_BLOCKING) ?: -1
                    if (r <= 1) {
                        errors++
                        if (errors % 50 == 1L) log("mic read error $r")
                        SystemClock.sleep(10)
                        continue
                    }
                    got = r / 2
                    if (swapCh || inGain != 1f) {
                        for (i in 0 until got) {
                            val a0 = sbuf[2 * i]
                            val b0 = sbuf[2 * i + 1]
                            sbuf[2 * i] = (if (swapCh) b0 else a0) * inGain
                            sbuf[2 * i + 1] = (if (swapCh) a0 else b0) * inGain
                        }
                    }
                    val ae = aec
                    if (ae != null) readHer(refBlk, got)
                    for (i in 0 until got) keepRaw(sbuf[2 * i], sbuf[2 * i + 1], if (ae != null) refBlk[i] else 0f)
                    if (checkFeedback) {
                        // If VoiceLift is fed its own output, both channels become identical copies.
                        var sab = 0.0; var saa = 0.0; var sbb = 0.0
                        for (i in 0 until got) {
                            val x = sbuf[2 * i].toDouble(); val y = sbuf[2 * i + 1].toDouble()
                            sab += x * y; saa += x * x; sbb += y * y
                        }
                        if (saa > 1e-6 * got) {
                            fbBlocks++
                            if (sab / Math.sqrt(saa * sbb + 1e-20) > 0.999) fbSame++
                        }
                        if (fbBlocks >= 100) {
                            checkFeedback = false
                            if (fbSame > 80) {
                                feedbackFail = true
                                log("VOICE MESSAGES MODE FAILED: VoiceLift was hearing itself. Stopping; untick it.")
                                running = false
                                Thread { stopInternal() }.start()
                            } else {
                                log("voice messages mode ok (VoiceLift hears the real mics)")
                            }
                        }
                    }
                    if ((flags and Flags.PASSTHROUGH) != 0) {
                        if (ae != null) {
                            // take her echo out of the mouth mic first (untouched if there's none)
                            for (i in 0 until got) {
                                topIn[i] = sbuf[2 * i]
                                mouthIn[i] = sbuf[2 * i + 1]
                            }
                            ae.process(mouthIn, topIn, refBlk, got, mouthOut)
                            for (i in 0 until got) sbuf[2 * i + 1] = mouthOut[i]
                        }
                        val gc = gap
                        if (gc != null) gc.process(sbuf, got, buf, vbuf)
                        else for (i in 0 until got) {
                            buf[i] = sbuf[2 * i + 1] // mouth mic (ch1), untouched
                            vbuf[i] = 1f
                        }
                        gold?.process(buf, got, vbuf)
                    } else {
                        near?.process(sbuf, got, buf)
                    }
                } else {
                    got = record?.read(buf, 0, n, AudioRecord.READ_BLOCKING) ?: -1
                    if (got <= 0) {
                        errors++
                        if (errors % 50 == 1L) log("mic read error $got")
                        SystemClock.sleep(10)
                        continue
                    }
                    if (inGain != 1f) for (i in 0 until got) buf[i] *= inGain
                    for (i in 0 until got) keepRaw(buf[i], buf[i])
                }

                inDb = levelDb(buf, got)
                if (inDb < -90f) silentBlocks++
                if (!tone && (flags and Flags.PASSTHROUGH) == 0) dsp.process(buf, got)
                outDb = levelDb(buf, got)

                for (i in 0 until got) {
                    val v = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    out[2 * i] = v
                    out[2 * i + 1] = v
                }
                val w = track?.write(out, 0, got * 2) ?: -1
                if (w < 0) {
                    errors++
                    if (errors % 50 == 1L) log("inject write error $w")
                    SystemClock.sleep(10)
                }
                blocks++
            } catch (t: Throwable) {
                errors++
                if (errors % 50 == 1L) log("loop error: ${t.msg()}")
                SystemClock.sleep(20)
            }
        }
    }

    private fun levelDb(b: FloatArray, n: Int): Float {
        var s = 0.0
        for (i in 0 until n) s += b[i] * b[i]
        val rms = sqrt(s / max(1, n))
        return if (rms <= 1e-6) -120f else (20.0 * log10(rms)).toFloat()
    }

    // ── Teardown ────────────────────────────────────────────────────────────

    private fun stopInternal() {
        running = false
        synchronized(sleepLock) { sleepLock.notifyAll() }
        kickMonitor()
        worker?.let {
            try {
                it.join(500)
            } catch (_: Throwable) {
            }
        }
        worker = null
        record?.let {
            try { it.stop() } catch (_: Throwable) {}
            it.release()
        }
        record = null
        monitorThread?.let { runCatching { it.join(1500) } }
        monitorThread = null
        recCb?.let { cb -> runCatching { audio?.unregisterAudioRecordingCallback(cb) } }
        recCb = null
        cbThread?.quitSafely()
        cbThread = null
        asleep = false
        whoListens = ""
        bypass?.releaseAll()
        bypass = null
        closeHerVoice()
        gap = null
        gold = null
        stereo = false
        near = null
        track?.let {
            try { it.stop() } catch (_: Throwable) {}
            it.release()
        }
        track = null
        cleanupPolicy()
    }

    private fun cleanupPolicy() {
        val pol = policy ?: return
        val am = audio
        val polCls = pol.javaClass
        try {
            AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(am, pol)
            log("policy removed")
        } catch (t: Throwable) {
            try {
                AudioManager::class.java.getMethod("unregisterAudioPolicyAsync", polCls).invoke(am, pol)
                log("policy removed (async)")
            } catch (t2: Throwable) {
                log("unregister failed: ${t2.msg()}")
            }
        }
        policy = null
        mix = null
    }

    companion object {
        private const val SR = 48000
        private const val SLEEP_AFTER_MS = 3000L
        private const val AUTO_FILE = "/data/local/tmp/voicelift_autostart"
        private const val RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 2 // 0x1 shl 1
        private const val RULE_MATCH_UID = 4 // 0x1 shl 2
        private const val ROUTE_FLAG_LOOP_BACK = 2 // 0x1 shl 1
        private const val ROUTE_FLAG_LOOP_BACK_RENDER = 3 // loop back + render: a copy, still plays
        private const val RULE_MATCH_ATTRIBUTE_USAGE = 1
        private const val REF_CUSHION = 240
        private const val USAGE_VIRTUAL_SOURCE = 15
    }
}
