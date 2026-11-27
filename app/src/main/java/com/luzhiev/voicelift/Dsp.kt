package com.luzhiev.voicelift

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** RBJ cookbook biquad, transposed direct form II. */
class Biquad {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    private fun set(c0: Double, c1: Double, c2: Double, d0: Double, d1: Double, d2: Double) {
        b0 = c0 / d0
        b1 = c1 / d0
        b2 = c2 / d0
        a1 = d1 / d0
        a2 = d2 / d0
    }

    fun highPass(f: Double, q: Double, sr: Double) {
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val al = sin(w) / (2.0 * q)
        set((1 + cs) / 2, -(1 + cs), (1 + cs) / 2, 1 + al, -2 * cs, 1 - al)
    }

    fun peak(f: Double, gainDb: Double, q: Double, sr: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val al = sin(w) / (2.0 * q)
        set(1 + al * a, -2 * cs, 1 - al * a, 1 + al / a, -2 * cs, 1 - al / a)
    }

    fun lowShelf(f: Double, gainDb: Double, sr: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val sq = 2.0 * sqrt(a) * (sin(w) / 2.0 * sqrt(2.0))
        set(
            a * ((a + 1) - (a - 1) * cs + sq),
            2 * a * ((a - 1) - (a + 1) * cs),
            a * ((a + 1) - (a - 1) * cs - sq),
            (a + 1) + (a - 1) * cs + sq,
            -2 * ((a - 1) + (a + 1) * cs),
            (a + 1) + (a - 1) * cs - sq,
        )
    }

    fun highShelf(f: Double, gainDb: Double, sr: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val sq = 2.0 * sqrt(a) * (sin(w) / 2.0 * sqrt(2.0))
        set(
            a * ((a + 1) + (a - 1) * cs + sq),
            -2 * a * ((a - 1) + (a + 1) * cs),
            a * ((a + 1) + (a - 1) * cs - sq),
            (a + 1) - (a - 1) * cs + sq,
            2 * ((a - 1) - (a + 1) * cs),
            (a + 1) - (a - 1) * cs - sq,
        )
    }
}

/**
 * Voice chain tuned for a deep, breathy voice:
 * rumble cut -> low shelf "depth" -> presence peak "clarity" -> high shelf "air"
 * -> compressor with makeup ("lift" brings kisses/breaths up) -> soft clip.
 * A soft downward expander ("background cut") turns down anything much quieter
 * than a close voice (PC music, room), applied after the compressor so the
 * compressor's makeup gain can't undo it.
 *
 * Params: [0] input dB, [1] depth dB, [2] clarity dB, [3] air dB, [4] lift 0..100,
 *         [5] output dB, [6] background cut 0..100 (optional)
 */
class Dsp(private val sr: Double) {
    private val hp = Biquad()
    private val low = Biquad()
    private val presence = Biquad()
    private val air = Biquad()
    private val mud = Biquad()

    private var inGain = 1.0
    private var outGain = 1.0
    private var thrDb = -30.0
    private var slope = 0.0      // 1 - 1/ratio
    private var makeupDb = 0.0
    private var env = 0.0
    private val atk = exp(-1.0 / (0.004 * sr))
    private val rel = exp(-1.0 / (0.160 * sr))

    // Background cut (downward expander with hold)
    private var gateOn = false
    private var gateMarginDb = 13.0   // how far above the background floor counts as "you"
    private var gateRangeDb = 0.0
    // Adaptive background floor (minimum statistics): the quietest 100 ms block
    // of the last 2 s. Speech always has gaps, PC sound doesn't, so this tracks the background.
    private var floorDb = -60.0
    private var floorTarget = -60.0
    private val floorSmooth = exp(-1.0 / (0.25 * sr))
    private val blockLen = (0.1 * sr).toInt()
    private var blockSum = 0.0
    private var blockCount = 0
    private val ring = DoubleArray(20) { Double.NaN }
    private var ringPos = 0
    private var gateEnv = 0.0
    private var holdLeft = 0
    private var gateGainDb = 0.0
    private val gateAtk = exp(-1.0 / (0.001 * sr))
    private val gateRel = exp(-1.0 / (0.120 * sr))
    private val holdSamples = (0.120 * sr).toInt()
    private val openCoef = exp(-1.0 / (0.003 * sr))
    private val closeCoef = exp(-1.0 / (0.080 * sr))

    init {
        set(DEFAULTS)
    }

    fun set(p: FloatArray) {
        if (p.size < 6) return
        inGain = dbToLin(p[0].toDouble())
        // Tuned from the owner's voice profile: fundamental ~72-100 Hz (median 76),
        // energy centroid ~440 Hz, 1-4 kHz sits ~23 dB under the lows, background
        // music/PC sound peaks at 250-300 Hz and hiss dominates above ~6.5 kHz.
        hp.highPass(45.0, 0.707, sr)                       // rumble only, keeps the 72 Hz fundamental
        low.lowShelf(120.0, p[1].toDouble(), sr)           // depth: fundamental + first harmonics
        mud.peak(300.0, -2.5, 1.0, sr)                     // de-box, also where PC sound sits
        presence.peak(2800.0, p[2].toDouble(), 0.7, sr)    // crisp consonants and kisses
        air.highShelf(7000.0, p[3].toDouble(), sr)         // breath; keep low, hiss lives up here
        val lift = (p[4] / 100f).toDouble().coerceIn(0.0, 1.0)
        thrDb = -18.0 - 22.0 * lift
        val ratio = 1.0 + 3.0 * lift
        slope = 1.0 - 1.0 / ratio
        makeupDb = min(12.0, -thrDb * slope * 0.7)
        outGain = dbToLin(p[5].toDouble())
        val cut = if (p.size > 6) (p[6] / 100f).toDouble().coerceIn(0.0, 1.0) else 0.0
        gateOn = cut > 0.001
        // Tuned on the owner's recording: margins above ~15 dB start eating soft speech.
        gateMarginDb = 12.0 + 4.0 * cut  // 50% -> you must be 14 dB above the background
        gateRangeDb = 6.0 + 30.0 * cut   // how far the background is pushed down: 50% -> 21 dB
    }

    fun process(buf: FloatArray, n: Int) {
        for (i in 0 until n) {
            var x = buf[i] * inGain
            x = hp.process(x)
            x = low.process(x)
            x = mud.process(x)
            x = presence.process(x)
            x = air.process(x)

            // Background cut detection on the shaped voice, before the compressor.
            var gateMul = 1.0
            if (gateOn) {
                val ga = abs(x)
                if (ga > gateEnv) {
                    gateEnv = gateAtk * gateEnv + (1 - gateAtk) * ga
                    holdLeft = holdSamples
                } else if (holdLeft > 0) {
                    holdLeft--
                } else {
                    gateEnv = gateRel * gateEnv + (1 - gateRel) * ga
                }
                val gDbEnv = LN_TO_DB * ln(gateEnv + 1e-9)
                blockSum += gDbEnv
                blockCount++
                if (blockCount >= blockLen) {
                    ring[ringPos] = blockSum / blockCount
                    ringPos = (ringPos + 1) % ring.size
                    blockSum = 0.0
                    blockCount = 0
                    var m = Double.MAX_VALUE
                    for (v in ring) if (!v.isNaN() && v < m) m = v
                    floorTarget = m.coerceIn(-90.0, -15.0)
                }
                floorDb = floorSmooth * floorDb + (1 - floorSmooth) * floorTarget
                val thr = floorDb + gateMarginDb
                val target = if (gDbEnv >= thr) 0.0 else -min(gateRangeDb, (thr - gDbEnv) * 1.5)
                val c = if (target > gateGainDb) openCoef else closeCoef
                gateGainDb = c * gateGainDb + (1 - c) * target
                gateMul = dbToLin(gateGainDb)
            }

            val a = abs(x)
            env = if (a > env) atk * env + (1 - atk) * a else rel * env + (1 - rel) * a
            val envDb = LN_TO_DB * ln(env + 1e-9)
            var gDb = makeupDb
            if (envDb > thrDb) gDb -= (envDb - thrDb) * slope

            x *= dbToLin(gDb) * outGain * gateMul
            buf[i] = softClip(x).toFloat()
        }
    }

    private fun softClip(x: Double): Double {
        val ax = abs(x)
        if (ax <= 0.8) return x
        return sign(x) * (0.8 + 0.2 * tanh((ax - 0.8) / 0.2))
    }

    companion object {
        /** in, depth, clarity, air, lift, out, cut: tuned from the owner's voice profile. */
        val DEFAULTS = floatArrayOf(0f, 3f, 5f, 1f, 45f, 0f, 50f)
        private const val LN_TO_DB = 8.685889638065035 // 20 / ln(10)
        fun dbToLin(db: Double): Double = exp(db * 0.11512925464970229) // ln(10)/20
    }
}
