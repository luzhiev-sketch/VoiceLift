package com.luzhiev.voicelift

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Radio mode: the broadcast-chain part of a pro voice, applied last.
 * Amount 0 = bypass (exactly build 17). Mirrored by tools/radio.py.
 *
 *  0. Broadcast tone: chest warmth (low shelf 150 Hz) always, top air (9 kHz)
 *     only while you talk so the silence between words stays clean.
 *  1. Harmonic depth: 2nd-4th harmonics of your 60-110 Hz base note, only on
 *     your voice, so phone speakers and earbuds that can't play 72 Hz still
 *     convey the depth (the brain fills in the missing low note).
 *  2. De-esser: loud 7 kHz bursts (s, t, sh) near your voice level are turned
 *     down; quiet breaths are far below its threshold and pass untouched.
 *  3. Parallel "upward" density: a compressed copy mixed in under your voice
 *     lifts soft words and details; loud parts are not touched, so your
 *     melody stays (spread 13.7 -> 11.4 dB at 60% on your recording).
 *  4. Peak limiter at -1 dBFS.
 *
 * All levels are relative to a running estimate of your own voice level.
 */
class Radio(private val sr: Double) {
    private val lo0 = Biquad()
    private val lo1 = Biquad()
    private val lo2 = Biquad()
    private val h1 = Biquad()
    private val h2 = Biquad()
    private val h3 = Biquad()
    private val sib = Biquad()
    private val chest = Biquad()
    private val air = Biquad()

    private val la = c(0.005)
    private val lr = c(0.05)
    private val rmsC = c(0.010)
    private val hfC = c(0.005)
    private val refC = c(1.5)
    private val limR = c(0.05)

    private var le = 0.0
    private var pe = 0.0
    private var ms = 1e-8
    private var hfms = 1e-8
    private var ref = -25.0
    private var r = 0.0
    private var dsRange = 4.0

    private val hbGain = 3.0
    private val dsRel = 14.0
    private val pcRel = 24.0
    private val slope = 1.0 - 1.0 / 8.0
    private val pcMix = 1.5
    private val lim = 0.89

    init {
        lo0.highPass(40.0, 0.707, sr)
        lo1.lowPass(120.0, 0.707, sr)
        lo2.lowPass(120.0, 0.707, sr)
        h1.highPass(120.0, 0.707, sr)
        h2.highPass(120.0, 0.707, sr)
        h3.lowPass(450.0, 0.707, sr)
        sib.bandPass(7000.0, 0.9, sr)
        set(0.6)
    }

    private fun c(t: Double) = exp(-1.0 / (t * sr))

    fun set(amount: Double) {
        r = amount.coerceIn(0.0, 1.0)
        chest.lowShelf(150.0, 4.0 * r, sr)
        air.highShelf(9000.0, 3.3 * r, sr)
        dsRange = 4.0 + 6.0 * r
    }

    fun process(x: Double, va: Double): Double {
        if (r <= 0.0) return x
        var v = x
        ms = rmsC * ms + (1 - rmsC) * v * v
        val edb = 10.0 * log10(ms + 1e-12)
        if (va > 0.5) ref = refC * ref + (1 - refC) * edb

        // 0) broadcast tone
        v = chest.process(v)
        val va0 = air.process(v)
        v += (va0 - v) * va

        // 1) harmonic depth
        val lo = lo2.process(lo1.process(lo0.process(v)))
        val al = abs(lo)
        le = if (al > le) la * le + (1 - la) * al else lr * le + (1 - lr) * al
        val nn = (lo / (le + 1e-7)).coerceIn(-3.0, 3.0)
        val h = (abs(nn) - 0.637) + 0.3 * (nn * nn * nn - 0.75 * nn)
        val hb = h3.process(h2.process(h1.process(h * le)))
        v += hbGain * r * hb * va

        // 2) de-esser
        val s = sib.process(v)
        hfms = hfC * hfms + (1 - hfC) * s * s
        val over = 10.0 * log10(hfms + 1e-12) - (ref - dsRel)
        if (over > 0) {
            val cut = min(dsRange, over)
            v += s * (10.0.pow(-cut / 20.0) - 1.0)
        }

        // 3) parallel upward density, only while you talk
        val thr = ref - pcRel
        val g = max(0.0, min(12.0, pcRel * slope - (if (edb > thr) (edb - thr) * slope else 0.0)))
        val m = pcMix * r * va
        if (m > 0) v = (v + m * v * 10.0.pow(g / 20.0)) / (1 + m)

        // 4) peak limiter
        val ap = abs(v)
        pe = if (ap > pe) ap else limR * pe + (1 - limR) * ap
        if (pe > lim) v *= lim / pe
        return v
    }
}
