package com.luzhiev.voicelift;

/**
 * Echo canceller for the phone-at-ear case: her voice comes out of the earpiece and leaks into
 * the mouth mic. VoiceLift gets a copy of exactly what the call plays (her voice, "ref"), learns how
 * that sound reaches the mouth mic, and subtracts it. It only ever subtracts a filtered copy of
 * HER signal, so your voice is never cut or filtered, also while you both talk.
 *
 * Pieces:
 *  - delay finder: her copy arrives earlier than her echo; the delay is found by matching the
 *    loudness pattern of her copy with the top mic (where her echo is strongest).
 *  - echo filter: partitioned frequency-domain NLMS, 8 x 240 taps (40 ms) around that delay.
 *  - two filters (Ochiai two-path): one learns fast, the one in use is only replaced when the
 *    fast one is clearly better, so talking over her can't make the one in use go wrong.
 *  - while you talk (mouth mic louder than the top mic) learning slows down.
 *
 * Plain Java with no Android parts, so the exact same code is tested on the computer
 * (tools/aec/AecTest.java). 48 kHz, mono float.
 */
public final class Aec {
    public static final int B = 240;          // hop (5 ms); two hops per 10 ms engine block
    static final int N = 512, NB = N / 2 + 1, P = 8;
    static final int HIST = 1 << 16;           // her copy kept for 1.36 s
    static final int EHOPS = 800;              // 4 s of 5 ms loudness values for the delay finder
    static final int MAXLAG = 90;              // search delays 0..450 ms
    static final int LEAD = 720;               // put the echo ~15 ms into the 40 ms filter

    private final Fft fft = new Fft(N);
    private final float[] hist = new float[HIST];
    private long histN = 0;                    // samples of her copy written

    // filters: [partition][bin] real/imag
    private final double[][] wbR = new double[P][NB], wbI = new double[P][NB];
    private final double[][] wfR = new double[P][NB], wfI = new double[P][NB];
    private final double[][] xR = new double[P][NB], xI = new double[P][NB];
    private int xPos = 0;                      // newest partition index in the ring
    private final double[] sx = new double[NB];
    private final double[] re = new double[N], im = new double[N];
    private final double[] yb = new double[B], yf = new double[B], yEst = new double[B];
    private final double[] ySp = new double[NB], eSp = new double[NB], eAvg = new double[NB], yAvg = new double[NB];
    private final double[] muK = new double[NB], eR = new double[NB], eI = new double[NB];
    private double peyS = 0, pyyS = 1e-12, leak = 0, sumAdapt = 0;
    private boolean adapted = false;
    static double MU = 0.5, FRAC_POW = 1.0;
    static double MH = 0.063, ML = 0.126;      // her echo in mouth vs top (-12 dB), your voice in top vs mouth (-9 dB)
    static final double SPEC_AVG = (double) B / 48000, BETA0 = 2.0 * B / 48000, BETA_MAX = 0.5 * B / 48000;
    static final double MIN_LEAK = 0.005;
    private int conPart = 0;

    // two-path bookkeeping
    private double sef = 0, sd = 0;
    private int worse = 0;
    private double sefL = 0, sdL = 0;
    private boolean helping = false;
    private double davg1 = 0, dvar1 = 0, davg2 = 0, dvar2 = 0;

    // delay finder
    private final float[] eRef = new float[EHOPS], eTop = new float[EHOPS];
    private int eHop = 0;
    private int hopCount = 0;
    private int delay = -1;                    // samples, -1 = not found yet
    private int lastLag = -100, agree = 0, delayMoves = 0;
    private double lastCorr = 0;
    private double hpTopZ = 0, hpTopX = 0, hpMicZ = 0, hpMicX = 0;

    // input FIFO so any block size works; output has no extra delay because hops line up with
    // the engine's 480-sample blocks (2 x 240)
    private final float[] micQ = new float[B], topQ = new float[B], refQ = new float[B];
    private int q = 0;

    // status
    private double sEcho = 1e-12, sOut = 1e-12;
    private volatile double erleDb = 0;
    private volatile boolean active = false;
    private long quietHops = 0;
    private int resets = 0;

    public Aec() {
        java.util.Arrays.fill(eRef, -10f);
        java.util.Arrays.fill(eTop, -10f);
    }

    public int delayMs() { return delay < 0 ? -1 : (delay + LEAD) * 1000 / 48000; }
    public double erleDb() { return erleDb; }
    public boolean active() { return active && helping; }
    public int resets() { return resets; }
    public int delayMoves() { return delayMoves; }
    public double lastCorr() { return lastCorr; }
    public double leak() { return leak; }
    public boolean adapted() { return adapted; }

    /**
     * mic = mouth mic (gets her echo removed in place into out), top = top mic, ref = her copy for
     * the same 10 ms, talking = per-sample "you're talking" (may be null).
     */
    public void process(float[] mic, float[] top, float[] ref, int n, float[] out) {
        int o = 0;
        for (int i = 0; i < n; i++) {
            micQ[q] = mic[i];
            topQ[q] = top[i];
            refQ[q] = ref[i];
            q++;
            if (q == B) {
                hop();
                for (int k = 0; k < B; k++) out[o++] = micQ[k];
                q = 0;
            }
        }
        // leftover samples (only if a block isn't a multiple of 240): pass straight through, but
        // keep her copy in step with the mic
        for (int k = 0; k < q; k++) {
            out[o++] = micQ[k];
            hist[(int) (histN & (HIST - 1))] = refQ[k];
            histN++;
        }
        q = 0;
    }

    private void hop() {
        // her copy into the history
        double er = 0;
        for (int k = 0; k < B; k++) {
            float r = refQ[k];
            hist[(int) (histN & (HIST - 1))] = r;
            histN++;
            er += r * r;
        }
        // loudness of the top mic (high-passed) and her copy, for the delay finder
        double et = 0, emouth = 0;
        for (int k = 0; k < B; k++) {
            double x = topQ[k];
            double y = 0.97 * (hpTopZ + x - hpTopX);   // simple 230 Hz-ish high pass
            hpTopX = x;
            hpTopZ = y;
            et += y * y;
            double xm = micQ[k];
            double ym = 0.97 * (hpMicZ + xm - hpMicX);
            hpMicX = xm;
            hpMicZ = ym;
            emouth += ym * ym;
        }
        eRef[eHop] = (float) Math.log10(er + 1e-10);
        eTop[eHop] = (float) Math.log10(et + 1e-10);
        eHop = (eHop + 1) % EHOPS;
        hopCount++;
        if (er > 1e-7) quietHops = 0; else quietHops++;
        if (hopCount % 100 == 0) findDelay();

        // nothing from her for 2 s, or no delay yet: pass through, nothing to cancel
        if (delay < 0 || quietHops > 400) {
            active = false;
            return;
        }
        active = true;
        // Two-mic check of how much of the mouth mic is her echo right now: her echo is ~12 dB
        // louder in the top mic, your voice and the room are not. Learning is scaled by that share,
        // so it nearly stops while you talk or the room is loud, and runs fully while only she talks.
        double echoTop = Math.max(0, et - ML * emouth) / (1 - MH * ML);
        double frac = Math.min(1, MH * echoTop / (emouth + 1e-12));
        frac = FRAC_POW == 1 ? frac : Math.pow(frac, FRAC_POW);
        boolean talking = emouth > 2.8 * et && emouth > 1e-6;    // mouth mic 4.5 dB louder: you

        // newest frame of her copy, delayed
        long end = histN - delay;              // one past the newest delayed sample
        for (int k = 0; k < N; k++) {
            long idx = end - N + k;
            re[k] = idx >= 0 ? hist[(int) (idx & (HIST - 1))] : 0;
            im[k] = 0;
        }
        fft.fwd(re, im);
        xPos = (xPos + P - 1) % P;
        double[] xr = xR[xPos], xi = xI[xPos];
        double pow = 0;
        for (int k = 0; k < NB; k++) {
            xr[k] = re[k];
            xi[k] = im[k];
            double p2 = re[k] * re[k] + im[k] * im[k];
            sx[k] = 0.8 * sx[k] + 0.2 * p2;
            pow += sx[k];
        }
        double reg = 1e-4 * pow / NB + 1e-6;

        filterOut2();

        // errors
        double eB = 0, eF = 0, eD = 0, dbf = 0, syy = 0, sey = 0, sxx = 0;
        for (int k = 0; k < B; k++) {
            double d = micQ[k];
            double ebk = d - yb[k], efk = d - yf[k];
            dbf += (yb[k] - yf[k]) * (yb[k] - yf[k]);
            syy += yb[k] * yb[k];
            sey += ebk * yb[k];
            yEst[k] = yb[k];
            yb[k] = ebk;                       // reuse as error buffers
            yf[k] = efk;
            eB += ebk * ebk;
            eF += efk * efk;
            eD += d * d;
            double xk = hist[(int) ((end - B + k) & (HIST - 1))];
            sxx += xk * xk;
        }
        sd = 0.9 * sd + 0.1 * eD;

        // spectra of her echo estimate and of the error (fast filter), one FFT for both
        for (int k = 0; k < N; k++) {
            boolean in = k >= N - B;
            re[k] = in ? yEst[k - (N - B)] : 0;
            im[k] = in ? yb[k - (N - B)] : 0;
        }
        fft.fwd(re, im);
        for (int k = 0; k < NB; k++) {
            int j = (N - k) % N;
            double yr = 0.5 * (re[k] + re[j]), yi = 0.5 * (im[k] - im[j]);
            ySp[k] = yr * yr + yi * yi;
            eR[k] = 0.5 * (im[k] + im[j]);
            eI[k] = -0.5 * (re[k] - re[j]);
        }

        // learning rate (Valin 2007, as in Speex): learn fast only where the error is mostly HER
        // echo. leak = how much the error's ups and downs follow the echo estimate's.
        double pey = 0, pyy = 0;
        for (int k = 0; k < NB; k++) {
            double ek = eR[k] * eR[k] + eI[k] * eI[k];
            eSp[k] = ek;
            double eh = ek - eAvg[k], yh = ySp[k] - yAvg[k];
            pey += eh * yh;
            pyy += yh * yh;
            eAvg[k] = (1 - SPEC_AVG) * eAvg[k] + SPEC_AVG * ek;
            yAvg[k] = (1 - SPEC_AVG) * yAvg[k] + SPEC_AVG * ySp[k];
        }
        pyy = Math.sqrt(pyy);
        pey = pey / (pyy + 1e-30);
        double see = eB + 1e-20;
        double alpha = Math.min(BETA0 * syy, BETA_MAX * see) / see;
        peyS = (1 - alpha) * peyS + alpha * pey;
        pyyS = (1 - alpha) * pyyS + alpha * pyy;
        if (pyyS < 1e-12) pyyS = 1e-12;
        if (peyS < MIN_LEAK * pyyS) peyS = MIN_LEAK * pyyS;
        if (peyS > pyyS) peyS = pyyS;
        leak = peyS / pyyS;
        double rer = (0.0001 * sxx + 3 * leak * syy) / see;
        double lo = sey * sey / (see * syy + 1e-30);
        if (rer < lo) rer = lo;
        if (rer > 0.5) rer = 0.5;
        if (!adapted && sumAdapt > P && leak > 0.03) adapted = true;
        double rate0 = 0;
        if (!adapted) {
            if (sxx > 1e-6) rate0 = Math.min(0.25 * sxx, 0.25 * see) / see;
            sumAdapt += rate0;
        }
        for (int k = 0; k < NB; k++) {
            double rho;
            if (adapted) {
                double ek = eSp[k] + 1e-20;
                double r = Math.min(leak * ySp[k], 0.5 * ek);
                r = 0.7 * r + 0.3 * rer * ek;
                rho = r / ek;
            } else {
                rho = rate0;
            }
            muK[k] = MU * rho * frac / (P * sx[k] + reg);
        }

        // learn (fast filter): W += mu * conj(X) * E
        for (int p = 0; p < P; p++) {
            int xp = (xPos + p) % P;
            double[] ar = xR[xp], ai = xI[xp], wr = wbR[p], wi = wbI[p];
            for (int k = 0; k < NB; k++) {
                double g = muK[k];
                wr[k] += g * (ar[k] * eR[k] + ai[k] * eI[k]);
                wi[k] += g * (ar[k] * eI[k] - ai[k] * eR[k]);
            }
        }
        constrain(wbR[conPart], wbI[conPart]);
        conPart = (conPart + 1) % P;

        // two-path (as in Speex): the fast filter replaces the one in use only when the gain in
        // error is bigger than the uncertainty (how different the two filters' outputs are);
        // if the fast one is clearly worse (you both talked) it restarts from the one in use.
        double diff = eF - eB;
        davg1 = 0.6 * davg1 + 0.4 * diff;
        dvar1 = 0.36 * dvar1 + 0.16 * eF * dbf;
        davg2 = 0.85 * davg2 + 0.15 * diff;
        dvar2 = 0.7225 * dvar2 + 0.0225 * eF * dbf;
        if (diff * Math.abs(diff) > eF * dbf || davg1 * Math.abs(davg1) > 0.5 * dvar1
                || davg2 * Math.abs(davg2) > 0.25 * dvar2) {
            copy(wbR, wbI, wfR, wfI);
            System.arraycopy(yb, 0, yf, 0, B);  // this hop already uses the better filter
            eF = eB;
            davg1 = dvar1 = davg2 = dvar2 = 0;
        } else if (-diff * Math.abs(diff) > 4 * eF * dbf || -davg1 * Math.abs(davg1) > 4 * dvar1
                || -davg2 * Math.abs(davg2) > 4 * dvar2) {
            copy(wfR, wfI, wbR, wbI);
            davg1 = dvar1 = davg2 = dvar2 = 0;
        }
        sef = 0.9 * sef + 0.1 * eF;
        // the one in use made it clearly worse than nothing for 250 ms while she talks: drop it
        if (sxx > 1e-5 && sef > 2 * sd) worse++; else worse = 0;
        if (worse > 50) {
            worse = 0;
            zero(wfR, wfI);
            zero(wbR, wbI);
            sef = sd;
            adapted = false;
            sumAdapt = 0;
            resets++;
        }

        // Only subtract when it really helps: over the last ~2 s of her talking, the cleaned mouth
        // mic must be quieter than the raw one. With no echo (earphones, speaker far away) it
        // isn't, and the mouth mic passes through untouched.
        if (sxx > 1e-5) {
            sefL = 0.99 * sefL + 0.01 * eF;
            sdL = 0.99 * sdL + 0.01 * eD;
            if (!helping && sefL < 0.93 * sdL) helping = true;
            else if (helping && sefL > 0.98 * sdL) helping = false;
        }
        if (helping) for (int k = 0; k < B; k++) micQ[k] = (float) yf[k];

        // status: how much of her echo is gone, measured while only she talks
        if (!talking && er > 1e-6) {
            sEcho = 0.995 * sEcho + 0.005 * eD;
            sOut = 0.995 * sOut + 0.005 * eF;
            erleDb = 10 * Math.log10(sEcho / (sOut + 1e-12));
        }
    }

    /** Both filters' outputs with one inverse FFT (real part = fast filter, imaginary = in use). */
    private void filterOut2() {
        for (int k = 0; k < NB; k++) {
            double br = 0, bi = 0, fr = 0, fi = 0;
            for (int p = 0; p < P; p++) {
                int xp = (xPos + p) % P;
                double ar = xR[xp][k], ai = xI[xp][k];
                double wr = wbR[p][k], wi = wbI[p][k];
                br += ar * wr - ai * wi;
                bi += ar * wi + ai * wr;
                wr = wfR[p][k];
                wi = wfI[p][k];
                fr += ar * wr - ai * wi;
                fi += ar * wi + ai * wr;
            }
            // Z = Yb + i*Yf, using the conjugate symmetry of both
            re[k] = br - fi;
            im[k] = bi + fr;
            if (k > 0 && k < N / 2) {
                re[N - k] = br + fi;
                im[N - k] = -bi + fr;
            }
        }
        fft.inv(re, im);
        for (int k = 0; k < B; k++) {
            yb[k] = re[N - B + k];
            yf[k] = im[N - B + k];
        }
    }

    /** Keep only the first 240 taps of a partition (overlap-save gradient constraint). */
    private void constrain(double[] wr, double[] wi) {
        for (int k = 0; k < NB; k++) {
            re[k] = wr[k];
            im[k] = wi[k];
        }
        for (int k = 1; k < N / 2; k++) {
            re[N - k] = re[k];
            im[N - k] = -im[k];
        }
        fft.inv(re, im);
        for (int k = B; k < N; k++) re[k] = 0;
        for (int k = 0; k < N; k++) im[k] = 0;
        fft.fwd(re, im);
        for (int k = 0; k < NB; k++) {
            wr[k] = re[k];
            wi[k] = im[k];
        }
    }

    private static void copy(double[][] sr, double[][] si, double[][] dr, double[][] di) {
        for (int p = 0; p < P; p++) {
            System.arraycopy(sr[p], 0, dr[p], 0, NB);
            System.arraycopy(si[p], 0, di[p], 0, NB);
        }
    }

    private static void zero(double[][] r, double[][] i) {
        for (int p = 0; p < P; p++) {
            java.util.Arrays.fill(r[p], 0);
            java.util.Arrays.fill(i[p], 0);
        }
    }

    /** Match the loudness pattern of her copy with the top mic over the last 4 s. */
    private void findDelay() {
        // she must have talked a fair part of the window
        int act = 0;
        double mr, mt;
        for (int i = 0; i < EHOPS; i++) if (eRef[i] > -6) act++;
        int w = Math.min(hopCount, EHOPS);           // use what's filled (from 2 s on)
        if (w < EHOPS / 2 || act < w / 8) return;
        int start = EHOPS - w;                        // t runs over the newest w hops
        mr = 0;
        mt = 0;
        for (int t = start; t < EHOPS; t++) {
            int it = (eHop + t) % EHOPS;
            mr += Math.max(eRef[it], -7);
            mt += eTop[it];
        }
        mr /= w;
        mt /= w;
        double best = -1, curCorr = -1;
        int bestLag = -1;
        for (int lag = 0; lag <= MAXLAG; lag++) {
            double sxy = 0, sxx = 0, syy = 0;
            for (int t = start + lag; t < EHOPS; t++) {
                int it = (eHop + t) % EHOPS;            // oldest..newest
                int ir = (eHop + t - lag) % EHOPS;
                double a = Math.max(eRef[ir], -7) - mr, b = eTop[it] - mt;
                sxy += a * b;
                sxx += a * a;
                syy += b * b;
            }
            double c = sxy / Math.sqrt(sxx * syy + 1e-20);
            if (delay >= 0 && lag == (delay + LEAD) / B) curCorr = c;
            if (c > best) {
                best = c;
                bestLag = lag;
            }
        }
        lastCorr = best;
        if (best < 0.5) return;
        int d = Math.max(0, bestLag * B - LEAD);
        if (Math.abs(bestLag - lastLag) <= 1) agree++; else agree = 0;
        // First time: two estimates that agree. Later (already working): only move if the new
        // delay is clearly different, matches clearly better than the current one and is found 5
        // times in a row (2.5 s), so talking over her can't knock a working filter out.
        boolean go = delay < 0 ? agree >= 1
            : (agree >= 4 && best > 0.5 && best > curCorr + 0.15 && Math.abs(d - delay) > 3 * B);
        if (go) {
            delay = d;
            zero(wbR, wbI);
            zero(wfR, wfI);
            sef = sd = 0;
            davg1 = dvar1 = davg2 = dvar2 = 0;
            adapted = false;
            sumAdapt = 0;
            peyS = 0;
            pyyS = 1e-12;
            agree = 0;
            delayMoves++;
            helping = false;
            sefL = sdL = 0;
        }
        lastLag = bestLag;
    }

    /** In-place radix-2 complex FFT. */
    static final class Fft {
        final int n;
        final double[] cs, sn;
        final int[] rev;

        Fft(int n) {
            this.n = n;
            cs = new double[n / 2];
            sn = new double[n / 2];
            for (int i = 0; i < n / 2; i++) {
                cs[i] = Math.cos(2 * Math.PI * i / n);
                sn[i] = Math.sin(2 * Math.PI * i / n);
            }
            rev = new int[n];
            int bits = Integer.numberOfTrailingZeros(n);
            for (int i = 0; i < n; i++) rev[i] = Integer.reverse(i) >>> (32 - bits);
        }

        void fwd(double[] r, double[] i) { run(r, i, -1); }

        void inv(double[] r, double[] i) {
            run(r, i, 1);
            double s = 1.0 / n;
            for (int k = 0; k < n; k++) {
                r[k] *= s;
                i[k] *= s;
            }
        }

        private void run(double[] r, double[] im, int sign) {
            for (int k = 0; k < n; k++) {
                int j = rev[k];
                if (j > k) {
                    double t = r[k]; r[k] = r[j]; r[j] = t;
                    t = im[k]; im[k] = im[j]; im[j] = t;
                }
            }
            for (int len = 2; len <= n; len <<= 1) {
                int half = len >> 1, step = n / len;
                for (int s = 0; s < n; s += len) {
                    for (int k = 0; k < half; k++) {
                        double wr = cs[k * step], wi = sign * sn[k * step];
                        int a = s + k, b = a + half;
                        double tr = r[b] * wr - im[b] * wi, ti = r[b] * wi + im[b] * wr;
                        r[b] = r[a] - tr;
                        im[b] = im[a] - ti;
                        r[a] += tr;
                        im[a] += ti;
                    }
                }
            }
        }
    }
}
