package com.luzhiev.voicelift

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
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
 * Voice chain, tuned on the owner's recordings (Samsung = target).
 *
 *  - EQ: closed-loop match of the Poco call path (self-test with VoiceLift ON)
 *    to the Samsung, averaged over two build-7 takes: within ~±4.5 dB from
 *    62 Hz to 12.7 kHz. Depth = his ~72 Hz fundamental.
 *  - Breath: 512-sample FFT blocks; a block whose 2-9 kHz band is noise-like
 *    (spectral flatness > 0.12, birds/tones are < 0.08), 8 dB over its own
 *    floor, while the voice band is quiet, counts as a breath. Breaths keep
 *    the background cut open and get a lift so the phone's noise filter
 *    doesn't erase them.
 *  - Lift: compressor + makeup, scaled by voice-band activity so birds and
 *    PC sound between words are never boosted.
 *  - Background cut: soft expander keyed from the voice band, against an
 *    adaptive floor (quietest 100 ms block of the last 2 s).
 *
 * Params: [0] input dB, [1] depth dB, [2] clarity dB, [3] air dB, [4] lift 0..100,
 *         [5] output dB, [6] background cut 0..100, [7] breath dB, [8] two-mic focus
 *         (NearField), [9] sexy / intimate 0..100
 *
 * Mirrored in tools/voicelift_sim.py for offline testing on recordings.
 */
class Dsp(private val sr: Double) {
    // EQ
    private val hp = Biquad()
    private val fundamental = Biquad()
    private val fundamental2 = Biquad()
    private val boom = Biquad()
    private val warmth = Biquad()
    private val nasal = Biquad()
    private val presence = Biquad()
    private val sizzle = Biquad()
    private val clarity = Biquad()
    // Two-mic capture sounds boomier/darker than the 1-mic one (measured on build 10 vs 8).
    private val tmBoom = Biquad()
    private val tmMid = Biquad()
    private val tmHarsh = Biquad()
    private val tmAir = Biquad()
    // "Sexy / intimate": silkier 2.8 kHz, breathy sheen at 8 kHz, more breath, closer feel.
    private val silk = Biquad()
    private val sheen = Biquad()
    private var twoMic = false
    private var lastParams: FloatArray? = null
    private val air = Biquad()

    // Breath detector: spectral flatness of 2-9 kHz on 512-sample blocks.
    // Breath = flat noise, birds = tonal, so only breaths count.
    private val fftN = 512
    private val blk = DoubleArray(fftN)
    private var blkPos = 0
    private val re = DoubleArray(fftN)
    private val im = DoubleArray(fftN)
    private val window = DoubleArray(fftN) { 0.5 - 0.5 * cos(2.0 * PI * it / (fftN - 1)) }
    private val binLo = (2000.0 * fftN / sr).toInt()
    private val binHi = (9000.0 * fftN / sr).toInt()
    private val airRing = DoubleArray(190) { Double.NaN } // ~2 s of blocks
    private var airRingPos = 0
    private var breathAmt = 0.0
    private var breathTarget = 0.0
    private var breathBoostDb = 8.0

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
    private var closeCoef = exp(-1.0 / (0.080 * sr))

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

    /** Two-mic mode: NearField already removes far sound, so the gate can be gentler. */
    fun setTwoMic(on: Boolean) {
        twoMic = on
        lastParams?.let { set(it) }
    }

    fun set(p: FloatArray) {
        if (p.size < 6) return
        lastParams = p.copyOf()
        val sexy = if (p.size > 9) (p[9] / 100f).toDouble().coerceIn(0.0, 1.0) else 0.6
        inGain = dbToLin(p[0].toDouble())
        // Closed-loop match from the Poco call-path test (VoiceLift ON) vs the Samsung.
        hp.highPass(35.0, 0.707, sr)
        fundamental.peak(70.0, p[1].toDouble(), 1.8, sr)
        fundamental2.peak(80.0, p[1].toDouble() * 5.0 / 28.0, 3.0, sr)
        boom.peak(120.0, -12.0, 1.2, sr)
        warmth.peak(500.0, 3.0, 1.4, sr)
        nasal.peak(1150.0, -9.0, 1.4, sr)
        presence.peak(2600.0, 4.0, 0.9, sr)   // breathy air the call path loses (2-3 kHz)
        sizzle.peak(6500.0, -10.0, 1.4, sr)    // the call path adds hiss here
        clarity.peak(2800.0, p[2].toDouble(), 0.7, sr)
        air.highShelf(7000.0, p[3].toDouble(), sr)
        tmBoom.peak(110.0, if (twoMic) -5.0 else 0.0, 1.2, sr)
        tmMid.peak(900.0, if (twoMic) 4.0 else 0.0, 1.2, sr)
        tmHarsh.peak(2000.0, if (twoMic) -5.0 else 0.0, 1.6, sr)
        tmAir.peak(6500.0, if (twoMic) 5.0 else 0.0, 0.9, sr)
        silk.peak(2800.0, -2.0 * sexy / 0.6, 1.2, sr)
        sheen.peak(8000.0, 3.0 * sexy / 0.6, 1.0, sr)
        breathBoostDb = (if (p.size > 7) p[7].toDouble() else 9.0) + 3.0 * sexy
        closeCoef = exp(-1.0 / ((if (twoMic) 0.150 else 0.080) * sr))

        val lift = ((p[4] + 25f * sexy.toFloat()) / 100f).toDouble().coerceIn(0.0, 1.0)
        thrDb = -18.0 - 22.0 * lift
        val ratio = 1.0 + 3.0 * lift
        slope = 1.0 - 1.0 / ratio
        makeupDb = min(12.0, -thrDb * slope * 0.7)
        outGain = dbToLin(p[5].toDouble())

        val cut = if (p.size > 6) (p[6] / 100f).toDouble().coerceIn(0.0, 1.0) else 0.0
        gateOn = cut > 0.001
        gateMarginDb = 9.0 + 4.0 * cut
        gateRangeDb = (6.0 + 30.0 * cut) * (if (twoMic) 0.6 else 1.0)
    }

    fun process(buf: FloatArray, n: Int) {
        for (i in 0 until n) {
            var x = buf[i] * inGain
            x = hp.process(x)
            x = fundamental.process(x)
            x = fundamental2.process(x)
            x = boom.process(x)
            x = warmth.process(x)
            x = nasal.process(x)
            x = presence.process(x)
            x = sizzle.process(x)
            x = clarity.process(x)
            x = air.process(x)
            if (twoMic) {
                x = tmBoom.process(x)
                x = tmMid.process(x)
                x = tmHarsh.process(x)
                x = tmAir.process(x)
            }
            x = silk.process(x)
            x = sheen.process(x)
            x *= TRIM

            val side = sideLp.process(sideHp.process(x))

            blk[blkPos++] = x
            if (blkPos == fftN) {
                blkPos = 0
                analyzeBreath()
            }
            breathAmt += (breathTarget - breathAmt) * (if (breathTarget > breathAmt) 0.02 else 0.0003)

            // Background cut, keyed from the voice band only.
            // Voice-band envelope + adaptive floor (always tracked: lift and breath use it too).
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

            var gateMul = 1.0
            if (gateOn) {
                val thr = floorDb + gateMarginDb
                var target = if (gDb >= thr) 0.0 else -min(gateRangeDb, (thr - gDb) * 1.5)
                target *= (1.0 - breathAmt) // breaths keep the gate open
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
            // Breath lift: raise breaths between words so the call filter doesn't erase them.
            liftDb += breathBoostDb * breathAmt * (1.0 - voiceAmt)

            x *= dbToLin(liftDb) * outGain * gateMul
            buf[i] = softClip(x).toFloat()
        }
    }

    /** Flatness of 2-9 kHz (noise-like = breath) and level vs its own 2 s floor. */
    private fun analyzeBreath() {
        for (i in 0 until fftN) {
            re[i] = blk[i] * window[i]
            im[i] = 0.0
        }
        fft(re, im)
        var logSum = 0.0
        var sum = 0.0
        val cnt = binHi - binLo + 1
        for (k in binLo..binHi) {
            val pw = re[k] * re[k] + im[k] * im[k] + 1e-20
            logSum += ln(pw)
            sum += pw
        }
        val mean = sum / cnt
        val flatness = exp(logSum / cnt) / mean
        val airDb = 10.0 * log10(mean)
        airRing[airRingPos] = airDb
        airRingPos = (airRingPos + 1) % airRing.size
        var floor = Double.MAX_VALUE
        for (v in airRing) if (!v.isNaN() && v < floor) floor = v
        val bodyQuiet = (LN_TO_DB * ln(voiceEnv + 1e-9)) < floorDb + 8.0
        breathTarget = if (flatness > 0.12 && airDb > floor + 8.0 && bodyQuiet) 1.0 else 0.0
    }

    /** In-place radix-2 FFT. */
    private fun fft(r: DoubleArray, i: DoubleArray) {
        val n = r.size
        var j = 0
        for (k in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (k < j) {
                var t = r[k]; r[k] = r[j]; r[j] = t
                t = i[k]; i[k] = i[j]; i[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var st = 0
            while (st < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = r[st + k + len / 2] * cr - i[st + k + len / 2] * ci
                    val ai = r[st + k + len / 2] * ci + i[st + k + len / 2] * cr
                    r[st + k + len / 2] = r[st + k] - ar
                    i[st + k + len / 2] = i[st + k] - ai
                    r[st + k] += ar
                    i[st + k] += ai
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                st += len
            }
            len = len shl 1
        }
    }

    private fun softClip(x: Double): Double {
        val ax = abs(x)
        if (ax <= 0.8) return x
        return sign(x) * (0.8 + 0.2 * tanh((ax - 0.8) / 0.2))
    }

    companion object {
        /** in, depth, clarity, air, lift, out, cut, breath, focus (used by NearField), sexy */
        val DEFAULTS = floatArrayOf(0f, 28f, 0f, 2f, 30f, 0f, 50f, 9f, 80f, 60f)
        private const val TRIM = 0.7079457843841379 // -3 dB headroom for the bass
        private const val LN_TO_DB = 8.685889638065035 // 20 / ln(10)
        fun dbToLin(db: Double): Double = exp(db * 0.11512925464970229) // ln(10)/20
    }
}
