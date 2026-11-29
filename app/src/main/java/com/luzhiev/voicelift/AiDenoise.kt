package com.luzhiev.voicelift

import android.content.Context
import com.kaleyra.noise_filter.dispatcher.DispatcherProvider
import com.rikorose.deepfilternet.NativeDeepFilterNet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Optional AI background removal (DeepFilterNet3, open source, runs on the phone).
 *
 * Build 15 tried it on top of the phone's call filter, which had already removed most of the
 * background, so it had nothing to do. Now (build 35) it runs on the pure path, after the
 * between-words cut and before the gold voice. "Strength" is DeepFilterNet's attenuation limit:
 * it never turns anything down by more than that many dB, which protects breaths.
 *
 * 48 kHz mono PCM16, frame length from the model (bytes), in-place processing.
 */
class AiDenoise(ctx: Context, strengthDb: Float, private val log: (String) -> Unit) {

    // The library defaults to Dispatchers.Main, which needs an app main looper; the
    // Shizuku engine process may not have one, so load everything on background threads.
    private object Bg : DispatcherProvider {
        override val main: CoroutineDispatcher get() = Dispatchers.Default
        override val mainImmediate: CoroutineDispatcher get() = Dispatchers.Default
        override val io: CoroutineDispatcher get() = Dispatchers.IO
        override val default: CoroutineDispatcher get() = Dispatchers.Default
    }

    private val dfn = NativeDeepFilterNet(ctx, strengthDb, Bg)
    @Volatile var ready = false
        private set

    /** Samples between input and output: one frame of buffering + the model's 2-frame lookahead. */
    val latency: Int get() = if (ready) frameSamples * 3 else 0
    private var frameSamples = 0
    private lateinit var bb: ByteBuffer
    private var strength = strengthDb

    // Input accumulates until a full model frame; output plays back one frame later.
    private val inBuf = FloatArray(8192)
    private var inCount = 0
    private val outBuf = FloatArray(16384)
    private var outRd = 0
    private var outWr = 0
    private var outCount = 0

    private fun tryInit(): Boolean {
        val len = dfn.frameLength
        if (len <= 0) return false
        val bytes = len.toInt()
        frameSamples = bytes / 2
        bb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        dfn.setAttenuationLimit(strength)
        // Prime one frame of silence so output never runs dry (adds ~10 ms).
        for (i in 0 until frameSamples) push(0f)
        ready = true
        log("AI removal ready: frame $frameSamples samples, limit ${strength.toInt()} dB")
        return true
    }

    fun setStrength(db: Float) {
        strength = db
        if (ready) dfn.setAttenuationLimit(db)
    }

    private fun push(v: Float) {
        outBuf[outWr] = v
        outWr = (outWr + 1) and (outBuf.size - 1)
        outCount++
    }

    /** In place, n samples. Passes audio through untouched until the model has loaded. */
    fun process(buf: FloatArray, n: Int) {
        if (!ready && !tryInit()) return
        for (i in 0 until n) {
            inBuf[inCount++] = buf[i]
            if (inCount == frameSamples) {
                bb.clear()
                for (j in 0 until frameSamples) {
                    bb.putShort((inBuf[j].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                }
                bb.flip()
                dfn.processFrame(bb)
                bb.rewind()
                for (j in 0 until frameSamples) push(bb.getShort() / 32768f)
                inCount = 0
            }
            if (outCount > 0) {
                buf[i] = outBuf[outRd]
                outRd = (outRd + 1) and (outBuf.size - 1)
                outCount--
            } else {
                buf[i] = 0f
            }
        }
    }

    fun release() {
        try {
            dfn.release()
        } catch (_: Throwable) {
        }
    }
}
