package com.luzhiev.voicelift

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/** Holds the write end of the pipe between MainActivity and CaptureService (same process). */
object CapturePipe {
    @Volatile var out: ParcelFileDescriptor? = null
    @Volatile var flags: Int = 0
}

/**
 * Fallback mic capture: records the mic as the VoiceLift app (which has the
 * normal RECORD_AUDIO permission) and streams raw float PCM to the engine.
 */
class CaptureService : Service() {

    @Volatile private var running = false
    @Volatile private var generation = 0
    private var thread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "VoiceLift mic", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("VoiceLift is on")
            .setContentText("Call apps hear your processed voice")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        stopCapture()
        val pfd = CapturePipe.out
        if (pfd == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        val gen = generation
        thread = Thread({ capture(pfd, CapturePipe.flags, gen) }, "VoiceLift-AppMic").also { it.start() }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun capture(pfd: ParcelFileDescriptor, f: Int, gen: Int) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val am = getSystemService(AudioManager::class.java)
        val unprocessedOk = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val src = if ((f and Flags.RAW) != 0 && unprocessedOk) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
        val min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        var rec: AudioRecord? = null
        val out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        try {
            val r = AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SR)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(max(min, SR / 5 * 4))
                .build()
            rec = r
            if ((f and Flags.BOTTOM_MIC) != 0) {
                am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == "bottom"
                }?.let { r.setPreferredDevice(it) }
            }
            r.startRecording()
            val n = 480
            val buf = FloatArray(n)
            val bytes = ByteArray(n * 4)
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            while (running && gen == generation) {
                val got = r.read(buf, 0, n, AudioRecord.READ_BLOCKING)
                if (got <= 0) {
                    Thread.sleep(10)
                    continue
                }
                if (got < n) java.util.Arrays.fill(buf, got, n, 0f)
                fb.rewind()
                fb.put(buf, 0, n)
                out.write(bytes) // engine always reads whole 480-frame blocks
            }
        } catch (_: Throwable) {
            // Pipe closed (engine stopped) or mic error: just end.
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            rec?.release()
            try { out.close() } catch (_: Throwable) {}
            if (gen == generation) {
                running = false
                stopSelf()
            }
        }
    }

    private fun stopCapture() {
        generation++
        running = false
        thread?.let { try { it.join(300) } catch (_: Throwable) {} }
        thread = null
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.luzhiev.voicelift.STOP_CAPTURE"
        private const val CHANNEL = "voicelift_mic"
        private const val SR = 48000
    }
}
