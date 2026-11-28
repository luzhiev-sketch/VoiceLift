package com.luzhiev.voicelift

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Pure-mode background cut: turns the sound down ONLY between your words.
 *
 * Your voice is found with the two mics: it is 7-12 dB louder in the mouth mic (ch1), while room
 * and PC sound reach both mics about equally. Output is the bare mouth mic, delayed 10 ms so the
 * cut is already open when a word starts, and it stays open 300 ms after you stop, so soft words,
 * word endings and breaths are never touched. Mirrored by tools/gapcut.py.
 *
 * Tested on all four raw saves: your sound (incl. soft words and breaths) changes 0.0 dB, worst 5%
 * 0.0 dB; room/PC sound between words -6 to -10 dB.
 */
class GapCut(private val sr: Double, rangeDb: Double = 10.0, private val echoCut: Boolean = true) {
    private val hpA = Biquad().apply { highPass(100.0, 0.707, sr) }
    private val lpA = Biquad().apply { lowPass(4000.0, 0.707, sr) }
    private val hpB = Biquad().apply { highPass(100.0, 0.707, sr) }
    private val lpB = Biquad().apply { lowPass(4000.0, 0.707, sr) }
    private val att = c(0.002)
    private val rel = c(0.05)
    private val openC = c(0.001)
    private val closeC = c(0.20)
    private var ea = 1e-6
    private var eb = 1e-6

    private val blk = (0.05 * sr).toInt()
    private val ring = DoubleArray(40) { Double.NaN }
    private var ringPos = 0
    private var bcnt = 0
    private var floor = -60.0
    // Battery: the 50 ms block's average dB is the log of the product of the levels, so one log
    // per block instead of two per sample; the talking test compares levels directly.
    private var prod = 1.0
    private var prodExp = 0
    private var floorThr = 10.0.pow((floor + 4.0) / 20.0)

    private val look = (0.010 * sr).toInt()
    private val dl = FloatArray(look)
    private var dpos = 0
    private val holdN = (0.30 * sr).toInt()
    private var hold = 0
    private var g = 1.0
    private val floorLin = 10.0.pow(-rangeDb / 20.0)

    @Volatile var cutting = false
        private set

    // Earpiece echo (phone at your ear): her voice comes out at the top of the phone, right next to
    // the top mic (ch0), so it's clearly louder there. Your voice is always louder in the mouth mic.
    // While a sound is clearly top-mic-loud, it's turned down to about the room's level (never more
    // than -30 dB); the moment the mouth mic is louder again it lets go. Tested on his four raw
    // saves: his sounds change at most 0.65 dB (one instant), simulated earpiece echo between his
    // words goes from about -9 dB to -17..-26 dB.
    private var ge = 1.0
    private var eh = 0
    private val ehN = (0.25 * sr).toInt()
    private val eMin = 10.0.pow(-30.0 / 20.0)
    private val eDown = c(0.010)
    private val eUp = c(0.08)
    private var floorAmp = 10.0.pow((floor + 3.0) / 20.0)
    private var echoN = 0L

    @Volatile var echoCutting = false
        private set

    /** Seconds her echo has been cut since start (for the status line). */
    @Volatile var echoSeconds = 0.0
        private set

    private fun c(t: Double) = exp(-1.0 / (t * sr))

    /** Interleaved stereo in (ch1 = mouth mic), mono out; voice[i] = 0..1 how open (you talking). */
    fun process(stereo: FloatArray, frames: Int, out: FloatArray, voice: FloatArray? = null) {
        for (i in 0 until frames) {
            val a = stereo[2 * i].toDouble()
            val b = stereo[2 * i + 1]
            val xa = abs(lpA.process(hpA.process(a)))
            val xb = abs(lpB.process(hpB.process(b.toDouble())))
            ea = if (xa > ea) att * ea + (1 - att) * xa else rel * ea + (1 - rel) * xa
            eb = if (xb > eb) att * eb + (1 - att) * xb else rel * eb + (1 - rel) * xb
            val lb = eb + 1e-9
            val la = ea + 1e-9
            prod *= lb
            if ((++bcnt and 15) == 0) {
                val e = Math.getExponent(prod)
                prod = Math.scalb(prod, -e)
                prodExp += e
            }
            if (bcnt == blk) {
                ring[ringPos] = 20.0 * (log10(prod) + prodExp * LOG10_2) / bcnt
                ringPos = (ringPos + 1) % ring.size
                prod = 1.0
                prodExp = 0
                bcnt = 0
                var m = Double.MAX_VALUE
                for (v in ring) if (!v.isNaN() && v < m) m = v
                floor = m
                floorThr = 10.0.pow((floor + 4.0) / 20.0)
                floorAmp = 10.0.pow((floor + 3.0) / 20.0)
            }
            // ild > 4.5 dB and level > floor + 4 dB, without the logs
            val talking = lb > la * ILD_LIN && lb > floorThr
            if (talking) hold = holdN else if (hold > 0) hold--
            val target = if (hold > 0) 1.0 else floorLin
            val k = if (target > g) openC else closeC
            g = k * g + (1 - k) * target
            if (echoCut) {
                if (lb > la * MOUTH_LIN) eh = 0
                else if (la > lb * ECHO_LIN && la > floorThr) eh = ehN
                else if (eh > 0) eh--
                val et = if (eh > 0) (floorAmp / lb).coerceIn(eMin, 1.0) else 1.0
                val ce = if (et < ge) eDown else if (talking) openC else eUp
                ge = ce * ge + (1 - ce) * et
                if (ge < 0.7) echoN++
            }
            val gg = g * ge
            val delayed = dl[dpos]
            dl[dpos] = b
            if (++dpos == look) dpos = 0
            out[i] = (delayed * gg).toFloat()
            if (voice != null) voice[i] = ((gg - floorLin) / (1.0 - floorLin)).coerceIn(0.0, 1.0).toFloat()
        }
        cutting = g < 0.5
        echoCutting = ge < 0.7
        echoSeconds = echoN / sr
    }

    /** After a sleep: don't play the 10 ms from before it. */
    fun clearDelay() = dl.fill(0f)

    companion object {
        private val ILD_LIN = 10.0.pow(4.5 / 20.0)
        private val ECHO_LIN = 10.0.pow(4.0 / 20.0)    // top mic louder by 4 dB+: earpiece
        private val MOUTH_LIN = 10.0.pow(2.0 / 20.0)   // mouth mic louder by 2 dB+: you
        private val LOG10_2 = log10(2.0)
    }
}
