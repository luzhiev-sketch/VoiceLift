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

    fun lowPass(f: Double, q: Double, sr: Double) {
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val al = sin(w) / (2.0 * q)
        set((1 - cs) / 2, 1 - cs, (1 - cs) / 2, 1 + al, -2 * cs, 1 - al)
    }

    fun peak(f: Double, gainDb: Double, q: Double, sr: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * f / sr
        val cs = cos(w)
        val al = sin(w) / (2.0 * q)
        set(1 + al * a, -2 * cs, 1 - al * a, 1 + al / a, -2 * cs, 1 - al / a)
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
 * Voice chain, tuned on the owner's recordings (Samsung = target, Poco = source):
 *
 *  - Poco -> Samsung match: the Poco loses 20-26 dB at 62-79 Hz, right on his
 *    fundamental (~73 Hz), and runs ~5 dB hot at 1.25 kHz, ~3 dB at 2.5 kHz and
 *    ~4 dB at 6.3 kHz. "Depth" restores the fundamental; the rest is fixed.
 *    After correction the Poco clip matches the Samsung within ~±4 dB from
 *    100 Hz to 8 kHz.
 *  - Lift: compressor + makeup, but the whole stage is scaled by how much the
 *    voice band (80 Hz-1 kHz) is active, so birds and PC sound between words
 *    are never boosted.
 *  - Background cut: soft expander keyed only from the voice band (bird chirps
 *    at 2-8 kHz can't open it), against an adaptive floor (quietest 100 ms
 *    block of the last 2 s).
 *
 * Params: [0] input dB, [1] depth dB, [2] clarity dB, [3] air dB, [4] lift 0..100,
 *         [5] output dB, [6] background cut 0..100 (optional)
 *
 * Mirrored in tools/voicelift_sim.py for offline testing on recordings.
 */
class Dsp(private val sr: Double) {
    // EQ
    private val hp = Biquad()
    private val fundamental = Biquad()
    private val boom = Biquad()
    private val nasal = Biquad()
    private val harsh = Biquad()
    private val sizzle = Biquad()
    private val clarity = Biquad()
    private val air = Biquad()

    // Voice-band sidechain
    private val sideHp = Biquad()
    private val sideLp = Biquad()

    private var inGain = 1.0
    private var outGain = 1.0

    // Lift (compressor)
    private var thrDb = -30.0
    private var slope = 0.0
    private var makeupDb = 0.0
    private var env = 0.0
    private val atk = exp(-1.0 / (0.004 * sr))
    private val rel = exp(-1.0 / (0.160 * sr))

    // Voice activity for the lift stage (fast, no hold)
    private var voiceEnv = 0.0
    private val voiceAtk = exp(-1.0 / (0.002 * sr))
    private val voiceRel = exp(-1.0 / (0.030 * sr))

    // Background cut
    private var gateOn = false
    private var gateMarginDb = 11.0
    private var gateRangeDb = 0.0
    private var gateEnv = 0.0
    private var holdLeft = 0
    private var gateGainDb = 0.0
    private val gateAtk = exp(-1.0 / (0.001 * sr))
    private val gateRel = exp(-1.0 / (0.120 * sr))
    private val holdSamples = (0.120 * sr).toInt()
    private val openCoef = exp(-1.0 / (0.003 * sr))
    private val closeCoef = exp(-1.0 / (0.080 * sr))

    // Adaptive floor (minimum statistics)
    private var floorDb = -60.0
    private var floorTarget = -60.0
    private val floorSmooth = exp(-1.0 / (0.25 * sr))
    private val blockLen = (0.1 * sr).toInt()
    private var blockSum = 0.0
    private var blockCount = 0
    private val ring = DoubleArray(20) { Double.NaN }
    private var ringPos = 0

    init {
        sideHp.highPass(80.0, 0.707, sr)
        sideLp.lowPass(1000.0, 0.707, sr)
        set(DEFAULTS)
    }

    fun set(p: FloatArray) {
        if (p.size < 6) return
        inGain = dbToLin(p[0].toDouble())
        hp.highPass(35.0, 0.707, sr)
        fundamental.peak(72.0, p[1].toDouble(), 1.8, sr)
        boom.peak(125.0, -4.0, 1.4, sr)
        nasal.peak(1250.0, -4.0, 1.4, sr)
        harsh.highShelf(3000.0, -3.0, sr)
        sizzle.peak(6300.0, -3.0, 1.4, sr)
        clarity.peak(2800.0, p[2].toDouble(), 0.7, sr)
        air.highShelf(7000.0, p[3].toDouble(), sr)

        val lift = (p[4] / 100f).toDouble().coerceIn(0.0, 1.0)
        thrDb = -18.0 - 22.0 * lift
        val ratio = 1.0 + 3.0 * lift
        slope = 1.0 - 1.0 / ratio
        makeupDb = min(12.0, -thrDb * slope * 0.7)
        outGain = dbToLin(p[5].toDouble())

        val cut = if (p.size > 6) (p[6] / 100f).toDouble().coerceIn(0.0, 1.0) else 0.0
        gateOn = cut > 0.001
        gateMarginDb = 9.0 + 4.0 * cut
        gateRangeDb = 6.0 + 30.0 * cut
    }

    fun process(buf: FloatArray, n: Int) {
        for (i in 0 until n) {
            var x = buf[i] * inGain
            x = hp.process(x)
            x = fundamental.process(x)
            x = boom.process(x)
            x = nasal.process(x)
            x = harsh.process(x)
            x = sizzle.process(x)
            x = clarity.process(x)
            x = air.process(x)

            val side = sideLp.process(sideHp.process(x))

            // Background cut, keyed from the voice band only.
            var gateMul = 1.0
            if (gateOn) {
                val ga = abs(side)
                if (ga > gateEnv) {
                    gateEnv = gateAtk * gateEnv + (1 - gateAtk) * ga
                    holdLeft = holdSamples
                } else if (holdLeft > 0) {
                    holdLeft--
                } else {
                    gateEnv = gateRel * gateEnv + (1 - gateRel) * ga
                }
                val gDb = LN_TO_DB * ln(gateEnv + 1e-9)
                blockSum += gDb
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
                val target = if (gDb >= thr) 0.0 else -min(gateRangeDb, (thr - gDb) * 1.5)
                val c = if (target > gateGainDb) openCoef else closeCoef
                gateGainDb = c * gateGainDb + (1 - c) * target
                gateMul = dbToLin(gateGainDb)
            }

            // How much "you" is present right now (voice band above the floor).
            val sa = abs(side)
            voiceEnv = if (sa > voiceEnv) voiceAtk * voiceEnv + (1 - voiceAtk) * sa else voiceRel * voiceEnv + (1 - voiceRel) * sa
            val vDb = LN_TO_DB * ln(voiceEnv + 1e-9)
            val voiceAmt = ((vDb - floorDb - 4.0) / 8.0).coerceIn(0.0, 1.0)

            // Lift: compressor + makeup, only on your voice.
            val a = abs(x)
            env = if (a > env) atk * env + (1 - atk) * a else rel * env + (1 - rel) * a
            val envDb = LN_TO_DB * ln(env + 1e-9)
            var liftDb = makeupDb
            if (envDb > thrDb) liftDb -= (envDb - thrDb) * slope
            liftDb *= voiceAmt

            x *= dbToLin(liftDb) * outGain * gateMul
            buf[i] = softClip(x).toFloat()
        }
    }

    private fun softClip(x: Double): Double {
        val ax = abs(x)
        if (ax <= 0.8) return x
        return sign(x) * (0.8 + 0.2 * tanh((ax - 0.8) / 0.2))
    }

    companion object {
        /** in, depth, clarity, air, lift, out, cut: tuned from the owner's recordings. */
        val DEFAULTS = floatArrayOf(0f, 14f, 0f, 0f, 45f, 0f, 50f)
        private const val LN_TO_DB = 8.685889638065035 // 20 / ln(10)
        fun dbToLin(db: Double): Double = exp(db * 0.11512925464970229) // ln(10)/20
    }
}
