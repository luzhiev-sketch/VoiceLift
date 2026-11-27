package com.luzhiev.voicelift

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Two-mic close-voice focus.
 *
 * Held to the ear, the mouth is ~3 cm from one mic and ~15 cm from the other,
 * so your voice (and breath) is ~10-15 dB louder in the mouth mic. A PC
 * speaker or birds a metre away hit both mics about equally. Per frequency
 * bin, anything without that level difference is turned down, so the
 * background stays down even while you talk, not only between words.
 *
 * STFT 512 / hop 256, sqrt-Hann in and out (perfect reconstruction).
 * Measured on his phone (raw 2-mic save): his voice is ~9 dB louder in ch1 below
 * 1 kHz, ~4-6 dB above; PC music ~0 dB. Latency 512 samples (10.7 ms).
 * Mirrored by tools/nearfield.py.
 */
class NearField {
    private val n = 512
    private val h = 256
    private val k = n / 2 + 1
    private val win = DoubleArray(n) { sqrt(0.5 - 0.5 * cos(2.0 * PI * it / n)) }

    private val inA = DoubleArray(n)
    private val inB = DoubleArray(n)
    private var fill = n - h
    private val ola = DoubleArray(n)
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)

    private val pn = DoubleArray(k) { 1e-10 }
    private val pf = DoubleArray(k) { 1e-10 }
    private val base = DoubleArray(k)
    private val gain = DoubleArray(k) { 1.0 }
    private val gr = DoubleArray(k)
    private val gi = DoubleArray(k)
    private val ar = DoubleArray(k)
    private val ai = DoubleArray(k)
    private val br = DoubleArray(k)
    private val bi = DoubleArray(k)

    private val lvlRing = DoubleArray(375) { Double.NaN } // ~2 s of hops
    private var lvlPos = 0

    // Bins (48 kHz, 512 FFT = 93.75 Hz each): voice body 80-1000 Hz, mid 1-2.5 kHz, top from 2.5 kHz.
    private val lowLo = 1
    private val lowHi = 10
    private val midHi = 26
    private val nearIsA = false // Poco F6: ch1 is the mouth (bottom) mic
    // Safety: if your voice isn't clearly louder in one mic (some mic modes give near-identical
    // channels), the focus can't tell you from the room and would cut your voice: switch it off.
    @Volatile var active = true
        private set
    private var lowChecks = 0
    private var peak = -60.0
    private val dRing = DoubleArray(1000)
    private val dSort = DoubleArray(1000)
    private var dCount = 0
    private var dPos = 0
    private var hops = 0
    @Volatile private var p90 = 9.0

    private var floorLin = 1.0
    @Volatile var focus = 0.0
        private set

    // Diagnostics
    @Volatile var side = -6.0 // ch0 minus ch1 level in the voice band while talking (dB)
        private set
    @Volatile var corr = 0.0
        private set
    @Volatile var gainDb = 0.0 // average gain applied, recent
        private set

    // Output FIFO, primed with n samples of latency.
    private val fifo = DoubleArray(16384)
    private var rd = 0
    private var wr = n

    fun setFocus(f: Double) {
        focus = f.coerceIn(0.0, 1.0)
        floorLin = Math.pow(10.0, -30.0 * focus / 20.0)
    }

    /** Interleaved stereo in, mono out (frames samples). */
    fun process(stereo: FloatArray, frames: Int, out: FloatArray) {
        for (i in 0 until frames) {
            inA[fill] = stereo[2 * i].toDouble()
            inB[fill] = stereo[2 * i + 1].toDouble()
            fill++
            if (fill == n) {
                frame()
                System.arraycopy(inA, h, inA, 0, n - h)
                System.arraycopy(inB, h, inB, 0, n - h)
                fill = n - h
            }
            out[i] = fifo[rd].toFloat()
            rd = (rd + 1) and (fifo.size - 1)
        }
    }

    private fun frame() {
        // Both mics in one complex FFT: z = a + i*b.
        var sab = 0.0
        var saa = 0.0
        var sbb = 0.0
        for (j in 0 until n) {
            re[j] = inA[j] * win[j]
            im[j] = inB[j] * win[j]
            sab += inA[j] * inB[j]; saa += inA[j] * inA[j]; sbb += inB[j] * inB[j]
        }
        corr += 0.02 * (sab / (sqrt(saa * sbb) + 1e-20) - corr)
        fftInPlace(re, im, false)

        // Separate the two mics' spectra.
        var lowA = 0.0
        var lowB = 0.0
        for (q in 0 until k) {
            val nq = (n - q) and (n - 1)
            val zr = re[q]; val zi = im[q]; val cr = re[nq]; val ci = -im[nq]
            ar[q] = 0.5 * (zr + cr); ai[q] = 0.5 * (zi + ci)
            br[q] = 0.5 * (zi - ci); bi[q] = -0.5 * (zr - cr)
            if (q in lowLo..lowHi) {
                lowA += ar[q] * ar[q] + ai[q] * ai[q]
                lowB += br[q] * br[q] + bi[q] * bi[q]
            }
        }
        val la = 10.0 * log10(lowA + 1e-12)
        val lb = 10.0 * log10(lowB + 1e-12)
        val lvl = maxOf(la, lb)
        lvlRing[lvlPos] = lvl
        lvlPos = (lvlPos + 1) % lvlRing.size
        var floor = Double.MAX_VALUE
        for (v in lvlRing) if (!v.isNaN() && v < floor) floor = v
        // Build 20: the mouth mic is always ch1 on the Poco F6 (7-9 dB louder on all four raw
        // saves). Build 19 tried to detect it and a tap near the top mic flipped it to ch0, which
        // made the focus treat your voice as background ("voice 1 dB louder, avg gain -10 dB").
        // Measurement now only learns from your loudest moments (your voice), never quiet
        // background, and is used for the status line and the safety below.
        val d = la - lb
        peak = if (lvl > peak) lvl else peak - 0.002
        if (lvl > maxOf(floor + 8.0, peak - 10.0) && abs(d) < 13.0) {
            side += 0.02 * (d - side)
            dRing[dPos] = -d // how much louder ch1 (mouth) is
            dPos = (dPos + 1) % dRing.size
            if (dCount < dRing.size) dCount++
        }
        // Safety: if ~10 s of your sound shows no clear mic difference, switch the focus off
        // rather than cut your voice. Any clear difference switches it straight back on.
        hops++
        if (hops % 94 == 0 && dCount >= 100) {
            System.arraycopy(dRing, 0, dSort, 0, dCount)
            java.util.Arrays.sort(dSort, 0, dCount)
            p90 = dSort[(dCount * 9) / 10]
            if (p90 > 5.0) {
                active = true
                lowChecks = 0
            } else if (p90 < 4.0) {
                lowChecks++
                if (lowChecks >= 20) active = false
            }
        }

        val frIld = if (nearIsA) la - lb else lb - la
        val talking = frIld > 4.0
        val vf = ((frIld - 3.0) / 4.0).coerceIn(0.0, 1.0)

        var gsum = 0.0
        for (q in 0 until k) {
            val pa = ar[q] * ar[q] + ai[q] * ai[q] + 1e-12
            val pb = br[q] * br[q] + bi[q] * bi[q] + 1e-12
            pn[q] = 0.3 * pn[q] + 0.7 * (if (nearIsA) pa else pb)
            pf[q] = 0.3 * pf[q] + 0.7 * (if (nearIsA) pb else pa)
            val ild = 10.0 * log10(pn[q] / pf[q])
            // How far sounds land on the two mics, learned while you're not talking.
            if (!talking) base[q] += 0.02 * (ild - base[q])
            val mid = q > lowHi && q <= midHi
            val lo = if (mid) 1.0 else 3.0
            val w = if (mid) 3.0 else 4.0
            var t = ((ild - base[q] - lo) / w).coerceIn(0.0, 1.0)
            // Top band (consonants, breath): the two mics differ less there, so also trust
            // whether your voice band says you're talking.
            if (q > midHi) t = maxOf(t, 0.8 * vf)
            val tg = if (active) floorLin + (1.0 - floorLin) * t else 1.0
            gain[q] = if (tg > gain[q]) 0.5 * gain[q] + 0.5 * tg else 0.85 * gain[q] + 0.15 * tg
            gsum += gain[q]
            gr[q] = (if (nearIsA) ar[q] else br[q]) * gain[q]
            gi[q] = (if (nearIsA) ai[q] else bi[q]) * gain[q]
        }
        gainDb += 0.05 * (20.0 * log10(gsum / k + 1e-9) - gainDb)

        // Rebuild the full spectrum (Hermitian) and inverse FFT.
        for (q in 0 until k) {
            re[q] = gr[q]; im[q] = gi[q]
            if (q in 1 until n / 2) {
                re[n - q] = gr[q]; im[n - q] = -gi[q]
            }
        }
        fftInPlace(re, im, true)
        for (j in 0 until n) ola[j] += re[j] / n * win[j]
        for (j in 0 until h) {
            fifo[wr] = ola[j]
            wr = (wr + 1) and (fifo.size - 1)
        }
        System.arraycopy(ola, h, ola, 0, n - h)
        java.util.Arrays.fill(ola, n - h, n, 0.0)
    }

    fun voiceDiffDb(): Int = p90.toInt()

    fun describe(): String {
        val c = corr
        if (c > 0.995 && abs(side) < 0.5) return "2 mics: identical signals (phone gives only one mic here)"
        if (!active) return String.format(java.util.Locale.US,
            "2 mics: voice only %.0f dB louder in the mouth mic, focus OFF (would cut your voice)", p90)
        return String.format(
            java.util.Locale.US, "2 mics: mouth=ch1, your voice %.0f dB louder there, focus %.0f%%, avg gain %.0f dB",
            p90, focus * 100, gainDb,
        )
    }
}

/** In-place radix-2 complex FFT (unnormalised; inverse when inv). */
internal fun fftInPlace(r: DoubleArray, i: DoubleArray, inv: Boolean) {
    val n = r.size
    var j = 0
    for (q in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j xor bit
        if (q < j) {
            var t = r[q]; r[q] = r[j]; r[j] = t
            t = i[q]; i[q] = i[j]; i[j] = t
        }
    }
    var len = 2
    while (len <= n) {
        val ang = (if (inv) 2.0 else -2.0) * PI / len
        val wr = cos(ang)
        val wi = sin(ang)
        var st = 0
        while (st < n) {
            var cr = 1.0
            var ci = 0.0
            val half = len / 2
            for (q in 0 until half) {
                val a = st + q
                val b = a + half
                val xr = r[b] * cr - i[b] * ci
                val xi = r[b] * ci + i[b] * cr
                r[b] = r[a] - xr; i[b] = i[a] - xi
                r[a] += xr; i[a] += xi
                val ncr = cr * wr - ci * wi
                ci = cr * wi + ci * wr
                cr = ncr
            }
            st += len
        }
        len = len shl 1
    }
}
