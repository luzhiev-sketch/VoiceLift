package com.luzhiev.voicelift

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * "Gold": the steps he picked by ear on his own bare take, applied to the pure mouth mic.
 *
 *  - Less nasal: dip at 1.1 kHz, where the Poco's mic honks (bare mic ~5 dB above the Samsung).
 *  - Depth: lift on his ~80 Hz base note.
 *  - Layers: each layer (body <250 Hz, texture 250-2k, presence 2-6k, air >6k) has its loud
 *    moments reined in on its own, only downward, so nothing quiet (no nasal m/n) is lifted.
 *  - Sparkle: Aphex-style overtones from 3 kHz up, on vowels only (never on s/sh/t/f).
 *  - Peak limiter at -1 dBFS (the depth lift adds level).
 *
 * Listening tests on his bare take (20:32): "D" (nasal 4, depth 6) and "D + B" (+ layers/sparkle)
 * beat the bare take; final pick between "D + B" and "D stronger" (nasal 6, depth 9, no layers).
 * Mirrored by tools/gold_stream.py.
 */
class Gold(private val sr: Double) {
    private val nas = Biquad()
    private val dep = Biquad()
    private val lps = Array(3) { Biquad() }
    private val env = DoubleArray(4) { 1e-12 }
    private val tgt = DoubleArray(4) { Double.NaN }
    private val tLin = DoubleArray(4)   // 10^(tgt/10): the target as power
    private val tHi = DoubleArray(4)    // above this power the band is at the max cut
    private val ac = c(0.005)
    private val rc = c(0.10)
    // The 1 s target moves ~0.0002 dB per sample: updating it every 8th talking sample is the same
    // sound (null test on his bare take: difference -100 dB) at an eighth of the log/pow work.
    private val tgtC8 = c(1.0).pow(8)
    private var tick = 0
    private var gMin = 1.0
    private var hiMul = 1.0
    private val hp3 = Biquad()
    private val hp45 = Biquad()
    private val hfh = Biquad()
    private val hfl = Biquad()
    private val lfh = Biquad()
    private val lfl = Biquad()
    private val onePole = exp(-2.0 * Math.PI * 60.0 / sr)
    private var shf = 0.0
    private var slf = 0.0
    private val limR = c(0.05)
    private var pe = 0.0
    private var layers = 0.5

    init {
        lps[0].lowPass(250.0, 0.707, sr)
        lps[1].lowPass(2000.0, 0.707, sr)
        lps[2].lowPass(6000.0, 0.707, sr)
        hp3.highPass(3000.0, 0.707, sr)
        hp45.highPass(4500.0, 0.707, sr)
        hfh.highPass(4000.0, 0.707, sr)
        hfl.lowPass(10000.0, 0.707, sr)
        lfh.highPass(100.0, 0.707, sr)
        lfl.lowPass(1000.0, 0.707, sr)
        set(5.0, 7.5, 0.5)
    }

    private fun c(t: Double) = exp(-1.0 / (t * sr))

    fun set(nasalDb: Double, depthDb: Double, layersAmt: Double) {
        nas.peak(1100.0, -nasalDb.coerceIn(0.0, 12.0), 1.2, sr)
        dep.peak(80.0, depthDb.coerceIn(0.0, 15.0), 1.0, sr)
        layers = layersAmt.coerceIn(0.0, 1.0)
        // gain = 10^(max(-6*layers, min(0, (tgt-edb)*2/3))/20) = clamp(cbrt(tLin/env), gMin, 1)
        gMin = 10.0.pow(-0.3 * layers)
        hiMul = 10.0.pow(0.9 * layers)
        for (k in 0 until 4) tHi[k] = tLin[k] * hiMul
    }

    /**
     * In place. voice[i] = 0..1 how much you're talking (from GapCut).
     * Battery: the same maths as before (tools/gold_stream.py), but log/pow only run where the
     * answer isn't already known: a band below its target gets gain 1, one far above gets the max
     * cut, and the vowel check only needs a log in between. ~9 log/pow per sample before, ~1 now.
     */
    fun process(buf: FloatArray, n: Int, voice: FloatArray) {
        for (i in 0 until n) {
            var v = dep.process(nas.process(buf[i].toDouble()))
            val s = voice[i].toDouble()
            if (layers > 0.0) {
                var upd = false
                if (s > 0.8) {
                    tick++
                    upd = (tick and 7) == 0
                }
                var rest = v
                var out = 0.0
                for (k in 0 until 4) {
                    val band = if (k < 3) lps[k].process(rest) else rest
                    if (k < 3) rest -= band
                    val p = band * band
                    val cc = if (p > env[k]) ac else rc
                    env[k] = cc * env[k] + (1 - cc) * p
                    val e = env[k] + 1e-14
                    if (upd || (s > 0.8 && tgt[k].isNaN())) {
                        val edb = 10.0 * log10(e)
                        tgt[k] = if (tgt[k].isNaN()) edb else tgtC8 * tgt[k] + (1 - tgtC8) * edb
                        tLin[k] = 10.0.pow(tgt[k] / 10.0)
                        tHi[k] = tLin[k] * hiMul
                    }
                    if (tgt[k].isNaN() || s <= 0.0 || e <= tLin[k]) {
                        out += band
                        continue
                    }
                    val gl = if (e >= tHi[k]) gMin else Math.cbrt(tLin[k] / e)
                    out += band * (if (s >= 1.0) gl else gl.pow(s))
                }
                v = out
                val hf = hfl.process(hfh.process(v))
                val lf = lfl.process(lfh.process(v))
                shf = onePole * shf + (1 - onePole) * hf * hf
                slf = onePole * slf + (1 - onePole) * lf * lf
                val harm = hp45.process(abs(hp3.process(v)))
                if (s > 0.0) {
                    // vowel = clamp(-10*log10(r)/6, 0, 1): 1 when r <= 10^-0.6, 0 when r >= 1
                    val r = (shf + 1e-12) / (slf + 1e-12)
                    val vowel = if (r <= V1) 1.0 else if (r >= 1.0) 0.0 else -10.0 * log10(r) / 6.0
                    v += 0.9 * layers * harm * s * vowel
                }
            }
            val ap = abs(v)
            pe = if (ap > pe) ap else limR * pe + (1 - limR) * ap
            if (pe > 0.89) v *= 0.89 / pe
            buf[i] = v.toFloat()
        }
    }

    companion object {
        private val V1 = 10.0.pow(-0.6)
    }
}
