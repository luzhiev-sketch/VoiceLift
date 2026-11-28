// Battery check for build 29: times GapCut/Gold (old vs cheaper maths) and null-tests them.
// Needs bare.f32 + bare_s.f32 (his bare take + voice amount), a1534.f32/b1618.f32 (raw 2-mic saves, float32 LE).
// javac Bench.java && java Bench null   (null test)   |   java Bench   (timing)
import java.io.*;
import java.nio.*;
import java.nio.file.*;

public class Bench {
    static final double SR = 48000;

    static class Biquad {
        double b0 = 1, b1, b2, a1, a2, z1, z2;
        double process(double x) { double y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y; }
        void set(double c0, double c1, double c2, double d0, double d1, double d2) { b0 = c0 / d0; b1 = c1 / d0; b2 = c2 / d0; a1 = d1 / d0; a2 = d2 / d0; }
        Biquad hp(double f) { double w = 2 * Math.PI * f / SR, cs = Math.cos(w), al = Math.sin(w) / (2 * 0.707); set((1 + cs) / 2, -(1 + cs), (1 + cs) / 2, 1 + al, -2 * cs, 1 - al); return this; }
        Biquad lp(double f) { double w = 2 * Math.PI * f / SR, cs = Math.cos(w), al = Math.sin(w) / (2 * 0.707); set((1 - cs) / 2, 1 - cs, (1 - cs) / 2, 1 + al, -2 * cs, 1 - al); return this; }
        Biquad peak(double f, double g, double q) { double a = Math.pow(10, g / 40), w = 2 * Math.PI * f / SR, cs = Math.cos(w), al = Math.sin(w) / (2 * q); set(1 + al * a, -2 * cs, 1 - al * a, 1 + al / a, -2 * cs, 1 - al / a); return this; }
    }
    static double c(double t) { return Math.exp(-1.0 / (t * SR)); }

    // ---- GapCut, verbatim ----
    static class GapCut {
        Biquad hpA = new Biquad().hp(100), lpA = new Biquad().lp(4000), hpB = new Biquad().hp(100), lpB = new Biquad().lp(4000);
        double att = c(0.002), rel = c(0.05), openC = c(0.001), closeC = c(0.20), ea = 1e-6, eb = 1e-6;
        int blk = (int) (0.05 * SR); double[] ring = new double[40]; int ringPos; double bsum; int bcnt; double floor = -60;
        int look = (int) (0.010 * SR); float[] dl = new float[look]; int dpos; int holdN = (int) (0.30 * SR), hold; double g = 1, floorLin = Math.pow(10, -0.5);
        volatile boolean cutting;
        GapCut() { java.util.Arrays.fill(ring, Double.NaN); }
        void process(float[] st, int frames, float[] out, float[] voice) {
            for (int i = 0; i < frames; i++) {
                double a = st[2 * i]; float b = st[2 * i + 1];
                double xa = Math.abs(lpA.process(hpA.process(a))), xb = Math.abs(lpB.process(hpB.process(b)));
                ea = xa > ea ? att * ea + (1 - att) * xa : rel * ea + (1 - rel) * xa;
                eb = xb > eb ? att * eb + (1 - att) * xb : rel * eb + (1 - rel) * xb;
                double dbB = 20 * Math.log10(eb + 1e-9), ild = dbB - 20 * Math.log10(ea + 1e-9);
                bsum += dbB;
                if (++bcnt == blk) { ring[ringPos] = bsum / bcnt; ringPos = (ringPos + 1) % ring.length; bsum = 0; bcnt = 0; double m = Double.MAX_VALUE; for (double v : ring) if (!Double.isNaN(v) && v < m) m = v; floor = m; }
                boolean talking = ild > 4.5 && dbB > floor + 4.0;
                if (talking) hold = holdN; else if (hold > 0) hold--;
                double target = hold > 0 ? 1.0 : floorLin, k = target > g ? openC : closeC;
                g = k * g + (1 - k) * target;
                cutting = g < 0.5;
                float delayed = dl[dpos]; dl[dpos] = b; dpos = (dpos + 1) % look;
                out[i] = (float) (delayed * g);
                double vv = (g - floorLin) / (1.0 - floorLin); voice[i] = (float) Math.max(0, Math.min(1, vv));
            }
        }
    }

    // ---- Gold, verbatim ----
    static class Gold {
        Biquad nas = new Biquad().peak(1100, -6, 1.2), dep = new Biquad().peak(80, 9, 1.0);
        Biquad[] lps = { new Biquad().lp(250), new Biquad().lp(2000), new Biquad().lp(6000) };
        double[] env = { 1e-12, 1e-12, 1e-12, 1e-12 }, tgt = { Double.NaN, Double.NaN, Double.NaN, Double.NaN };
        double ac = c(0.005), rc = c(0.10), tgtC = c(1.0);
        Biquad hp3 = new Biquad().hp(3000), hp45 = new Biquad().hp(4500), hfh = new Biquad().hp(4000), hfl = new Biquad().lp(10000), lfh = new Biquad().hp(100), lfl = new Biquad().lp(1000);
        double onePole = Math.exp(-2 * Math.PI * 60 / SR), shf, slf, limR = c(0.05), pe, layers = 0.35;
        void process(float[] buf, int n, float[] voice) {
            for (int i = 0; i < n; i++) {
                double v = dep.process(nas.process(buf[i])), s = voice[i];
                if (layers > 0) {
                    double rest = v, out = 0;
                    for (int k = 0; k < 4; k++) {
                        double band = k < 3 ? lps[k].process(rest) : rest;
                        if (k < 3) rest -= band;
                        double p = band * band, cc = p > env[k] ? ac : rc;
                        env[k] = cc * env[k] + (1 - cc) * p;
                        double edb = 10 * Math.log10(env[k] + 1e-14);
                        if (s > 0.8) tgt[k] = Double.isNaN(tgt[k]) ? edb : tgtC * tgt[k] + (1 - tgtC) * edb;
                        double g = 0;
                        if (!Double.isNaN(tgt[k])) g = Math.max(-6 * layers, Math.min(0, (tgt[k] - edb) * (1 - 1 / 3.0))) * s;
                        out += band * Math.pow(10.0, g / 20);
                    }
                    v = out;
                    double hf = hfl.process(hfh.process(v)), lf = lfl.process(lfh.process(v));
                    shf = onePole * shf + (1 - onePole) * hf * hf; slf = onePole * slf + (1 - onePole) * lf * lf;
                    double vowel = Math.max(0, Math.min(1, -10 * Math.log10((shf + 1e-12) / (slf + 1e-12)) / 6));
                    double harm = hp45.process(Math.abs(hp3.process(v)));
                    v += 0.9 * layers * harm * s * vowel;
                }
                double ap = Math.abs(v); pe = ap > pe ? ap : limR * pe + (1 - limR) * ap;
                if (pe > 0.89) v *= 0.89 / pe;
                buf[i] = (float) v;
            }
        }
    }

    // ---- Gold with only the filters (no log/pow), to see what the maths alone cost ----
    static class GoldFiltersOnly extends Gold {
        @Override void process(float[] buf, int n, float[] voice) {
            for (int i = 0; i < n; i++) {
                double v = dep.process(nas.process(buf[i])), s = voice[i];
                double rest = v, out = 0;
                for (int k = 0; k < 4; k++) {
                    double band = k < 3 ? lps[k].process(rest) : rest;
                    if (k < 3) rest -= band;
                    double p = band * band, cc = p > env[k] ? ac : rc; env[k] = cc * env[k] + (1 - cc) * p;
                    out += band;
                }
                v = out;
                double hf = hfl.process(hfh.process(v)), lf = lfl.process(lfh.process(v));
                shf = onePole * shf + (1 - onePole) * hf * hf; slf = onePole * slf + (1 - onePole) * lf * lf;
                double harm = hp45.process(Math.abs(hp3.process(v)));
                v += 0.9 * layers * harm * s;
                double ap = Math.abs(v); pe = ap > pe ? ap : limR * pe + (1 - limR) * ap;
                if (pe > 0.89) v *= 0.89 / pe;
                buf[i] = (float) v;
            }
        }
    }


    // ---- GapCut, cheaper but the same maths ----
    static class GapCutFast {
        Biquad hpA = new Biquad().hp(100), lpA = new Biquad().lp(4000), hpB = new Biquad().hp(100), lpB = new Biquad().lp(4000);
        double att = c(0.002), rel = c(0.05), openC = c(0.001), closeC = c(0.20), ea = 1e-6, eb = 1e-6;
        int blk = (int) (0.05 * SR); double[] ring = new double[40]; int ringPos; int bcnt; double floor = -60;
        double prod = 1.0; int prodExp = 0;
        static final double ILD = Math.pow(10, 4.5 / 20), LOG10_2 = Math.log10(2.0);
        double floorThr = Math.pow(10, (-60 + 4.0) / 20);
        int look = (int) (0.010 * SR); float[] dl = new float[look]; int dpos; int holdN = (int) (0.30 * SR), hold; double g = 1, floorLin = Math.pow(10, -0.5);
        volatile boolean cutting;
        GapCutFast() { java.util.Arrays.fill(ring, Double.NaN); }
        void process(float[] st, int frames, float[] out, float[] voice) {
            for (int i = 0; i < frames; i++) {
                double a = st[2 * i]; float b = st[2 * i + 1];
                double xa = Math.abs(lpA.process(hpA.process(a))), xb = Math.abs(lpB.process(hpB.process(b)));
                ea = xa > ea ? att * ea + (1 - att) * xa : rel * ea + (1 - rel) * xa;
                eb = xb > eb ? att * eb + (1 - att) * xb : rel * eb + (1 - rel) * xb;
                double lb = eb + 1e-9, la = ea + 1e-9;
                prod *= lb;
                if ((++bcnt & 15) == 0) { int e = Math.getExponent(prod); prod = Math.scalb(prod, -e); prodExp += e; }
                if (bcnt == blk) {
                    ring[ringPos] = 20.0 * (Math.log10(prod) + prodExp * LOG10_2) / bcnt;
                    ringPos = (ringPos + 1) % ring.length; prod = 1.0; prodExp = 0; bcnt = 0;
                    double m = Double.MAX_VALUE; for (double v : ring) if (!Double.isNaN(v) && v < m) m = v; floor = m;
                    floorThr = Math.pow(10.0, (floor + 4.0) / 20.0);
                }
                boolean talking = lb > la * ILD && lb > floorThr;
                if (talking) hold = holdN; else if (hold > 0) hold--;
                double target = hold > 0 ? 1.0 : floorLin, k = target > g ? openC : closeC;
                g = k * g + (1 - k) * target;
                float delayed = dl[dpos]; dl[dpos] = b; if (++dpos == look) dpos = 0;
                out[i] = (float) (delayed * g);
                double vv = (g - floorLin) / (1.0 - floorLin); voice[i] = (float) Math.max(0, Math.min(1, vv));
            }
            cutting = g < 0.5;
        }
    }

    // ---- Gold, cheaper: same maths, log/pow only where the answer isn't already known ----
    static class GoldFast {
        Biquad nas = new Biquad().peak(1100, -6, 1.2), dep = new Biquad().peak(80, 9, 1.0);
        Biquad[] lps = { new Biquad().lp(250), new Biquad().lp(2000), new Biquad().lp(6000) };
        double[] env = { 1e-12, 1e-12, 1e-12, 1e-12 }, tgt = { Double.NaN, Double.NaN, Double.NaN, Double.NaN };
        double[] tLin = new double[4], tHi = new double[4];
        double ac = c(0.005), rc = c(0.10), tgtC = c(1.0);
        int STEP = 8; double tgtCN = Math.pow(c(1.0), 8); int tick;
        Biquad hp3 = new Biquad().hp(3000), hp45 = new Biquad().hp(4500), hfh = new Biquad().hp(4000), hfl = new Biquad().lp(10000), lfh = new Biquad().hp(100), lfl = new Biquad().lp(1000);
        double onePole = Math.exp(-2 * Math.PI * 60 / SR), shf, slf, limR = c(0.05), pe, layers = 0.35;
        double gMin = Math.pow(10, -0.3 * 0.35), hiMul = Math.pow(10, 0.9 * 0.35);
        static final double V1 = Math.pow(10, -0.6);
        void process(float[] buf, int n, float[] voice) {
            for (int i = 0; i < n; i++) {
                double v = dep.process(nas.process(buf[i])), s = voice[i];
                if (layers > 0) {
                    boolean upd = s > 0.8 && (++tick & (STEP - 1)) == 0;
                    double rest = v, out = 0;
                    for (int k = 0; k < 4; k++) {
                        double band = k < 3 ? lps[k].process(rest) : rest;
                        if (k < 3) rest -= band;
                        double p = band * band, cc = p > env[k] ? ac : rc;
                        env[k] = cc * env[k] + (1 - cc) * p;
                        double e = env[k] + 1e-14;
                        if (upd || (s > 0.8 && Double.isNaN(tgt[k]))) {
                            double edb = 10 * Math.log10(e);
                            tgt[k] = Double.isNaN(tgt[k]) ? edb : tgtCN * tgt[k] + (1 - tgtCN) * edb;
                            tLin[k] = Math.pow(10.0, tgt[k] / 10.0); tHi[k] = tLin[k] * hiMul;
                        }
                        if (Double.isNaN(tgt[k]) || s <= 0 || e <= tLin[k]) { out += band; continue; }
                        double gl = e >= tHi[k] ? gMin : Math.cbrt(tLin[k] / e);
                        out += band * (s >= 1 ? gl : Math.pow(gl, s));
                    }
                    v = out;
                    double hf = hfl.process(hfh.process(v)), lf = lfl.process(lfh.process(v));
                    shf = onePole * shf + (1 - onePole) * hf * hf; slf = onePole * slf + (1 - onePole) * lf * lf;
                    double harm = hp45.process(Math.abs(hp3.process(v)));
                    if (s > 0) {
                        double r = (shf + 1e-12) / (slf + 1e-12);
                        double vowel = r <= V1 ? 1.0 : r >= 1.0 ? 0.0 : -10 * Math.log10(r) / 6;
                        v += 0.9 * layers * harm * s * vowel;
                    }
                }
                double ap = Math.abs(v); pe = ap > pe ? ap : limR * pe + (1 - limR) * ap;
                if (pe > 0.89) v *= 0.89 / pe;
                buf[i] = (float) v;
            }
        }
    }

    static float[] load(String f) throws Exception {
        byte[] raw = Files.readAllBytes(Paths.get(f));
        FloatBuffer fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] st = new float[fb.remaining()]; fb.get(st); return st;
    }
    static void report(String name, float[] a, float[] b, int n) {
        double sd = 0, sa = 0, pk = 0; int at = 0;
        for (int i = 0; i < n; i++) { double d = a[i] - b[i]; sd += d * d; sa += (double) a[i] * a[i]; if (Math.abs(d) > pk) { pk = Math.abs(d); at = i; } }
        System.out.printf("%-34s difference %.1f dB below the voice, biggest single-sample difference %.1f dBFS (at %.3f s)%n", name, 10 * Math.log10(sd / sa + 1e-30), 20 * Math.log10(pk + 1e-30), at / SR);
    }
    static void nullTests() throws Exception {
        // 1) his bare take with the voice amount used in the listening tests
        float[] x = load("bare.f32"), s = load("bare_s.f32"); int N = x.length, n = 480;
        float[] a = x.clone(), b = x.clone();
        Gold g1 = new Gold(); GoldFast g2 = new GoldFast();
        for (int off = 0; off + n <= N; off += n) {
            float[] ba = java.util.Arrays.copyOfRange(a, off, off + n), bb = java.util.Arrays.copyOfRange(b, off, off + n), vs = java.util.Arrays.copyOfRange(s, off, off + n);
            g1.process(ba, n, vs); g2.process(bb, n, vs);
            System.arraycopy(ba, 0, a, off, n); System.arraycopy(bb, 0, b, off, n);
        }
        report("bare take, gold", a, b, N - N % n);
        // 2) the full app chain (background cut -> gold) on two raw 2-mic saves
        for (String f : new String[] { "a1534.f32", "b1618.f32" }) {
            float[] st = load(f); int F = st.length / 2;
            GapCut c1 = new GapCut(); GapCutFast c2 = new GapCutFast(); Gold h1 = new Gold(); GoldFast h2 = new GoldFast();
            float[] oa = new float[F], ob = new float[F], va = new float[F], vb2 = new float[F];
            float[] sb = new float[n * 2], b1 = new float[n], b2 = new float[n], v1 = new float[n], v2 = new float[n];
            for (int off = 0; off + n <= F; off += n) {
                System.arraycopy(st, off * 2, sb, 0, n * 2);
                c1.process(sb, n, b1, v1); c2.process(sb, n, b2, v2);
                System.arraycopy(v1, 0, va, off, n); System.arraycopy(v2, 0, vb2, off, n);
                float[] cut1 = b1.clone(), cut2 = b2.clone();
                h1.process(b1, n, v1); h2.process(b2, n, v2);
                System.arraycopy(b1, 0, oa, off, n); System.arraycopy(b2, 0, ob, off, n);
                if (off == 0) {}
            }
            report(f + " voice amount", va, vb2, F - F % n);
            report(f + " full chain", oa, ob, F - F % n);
        }
    }

    public static void main(String[] a) throws Exception {
        if (a.length > 0 && a[0].equals("null")) { nullTests(); return; }
        byte[] raw = Files.readAllBytes(Paths.get("stereo60.f32"));
        FloatBuffer fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] st = new float[fb.remaining()]; fb.get(st);
        int frames = st.length / 2, n = 480;
        for (int rep = 0; rep < 3; rep++) {
            long tG = 0, tGold = 0, tF = 0;
            GapCut gc = new GapCut(); Gold gold = new Gold(); GoldFast gf = new GoldFast(); GapCutFast gc2 = new GapCutFast(); long tG2 = 0;
            float[] sb = new float[n * 2], buf = new float[n], vb = new float[n], buf2 = new float[n];
            for (int off = 0; off + n <= frames; off += n) {
                System.arraycopy(st, off * 2, sb, 0, n * 2);
                long t0 = System.nanoTime(); gc.process(sb, n, buf, vb); long t1 = System.nanoTime();
                System.arraycopy(buf, 0, buf2, 0, n);
                gold.process(buf, n, vb); long t2 = System.nanoTime();
                gf.process(buf2, n, vb); long t3 = System.nanoTime();
                float[] tmp = new float[n], tv = new float[n]; long t4 = System.nanoTime(); gc2.process(sb, n, tmp, tv); tG2 += System.nanoTime() - t4;
                tG += t1 - t0; tGold += t2 - t1; tF += t3 - t2;
            }
            double sec = frames / SR;
            System.out.printf("rep %d, CPU per second of audio:  background cut %.2f -> %.2f ms   gold %.2f -> %.2f ms%n", rep, tG / 1e6 / sec, tG2 / 1e6 / sec, tGold / 1e6 / sec, tF / 1e6 / sec);
        }
    }
}
