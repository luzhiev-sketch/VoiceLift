// Offline test of app/src/main/java/com/luzhiev/voicelift/Aec.java on his real 2-mic saves plus a
// simulated earpiece echo. Usage: javac -d . ../../app/src/main/java/com/luzhiev/voicelift/Aec.java AecTest.java
//   java -cp . AecTest him_stereo.f32 her.f32 [echoDelayMs] [mouthEchoDb] [drive] [herLevel]
import com.luzhiev.voicelift.Aec;
import java.nio.*;
import java.nio.file.*;
import java.util.Random;

public class AecTest {
    static float[] load(String f) throws Exception {
        FloatBuffer fb = ByteBuffer.wrap(Files.readAllBytes(Paths.get(f))).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] a = new float[fb.remaining()]; fb.get(a); return a;
    }
    static double[] ir(Random r, int len, double decayMs, double gain) {
        double[] h = new double[len]; double e = 0;
        for (int i = 0; i < len; i++) { h[i] = r.nextGaussian() * Math.exp(-i / (decayMs * 48)); }
        h[0] += 3; h[1] += 1.5;
        for (double v : h) e += v * v;
        double s = gain / Math.sqrt(e);
        for (int i = 0; i < len; i++) h[i] *= s;
        return h;
    }
    static float[] conv(float[] x, double[] h, int delay) {
        float[] y = new float[x.length];
        for (int n = 0; n < x.length; n++) {
            double s = 0;
            for (int k = 0; k < h.length; k++) { int m = n - delay - k; if (m < 0) break; s += h[k] * x[m]; }
            y[n] = (float) s;
        }
        return y;
    }
    public static void main(String[] args) throws Exception {
        float[] st = load(args[0]), herAll = load(args[1]);
        int echoMs = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        double mouthDb = args.length > 3 ? Double.parseDouble(args[3]) : -12;
        double drive = args.length > 4 ? Double.parseDouble(args[4]) : 0;      // earpiece distortion
        double herLvl = args.length > 5 ? Double.parseDouble(args[5]) : 1.0;
        int n = st.length / 2;
        double nearScale = args.length > 6 ? Double.parseDouble(args[6]) : 1.0;   // 0 = no near-end
        float[] top = new float[n], mouth = new float[n];
        for (int i = 0; i < n; i++) { top[i] = (float) (st[2 * i] * nearScale); mouth[i] = (float) (st[2 * i + 1] * nearScale); }
        // her talk pattern: 0.8-2.5 s chunks, 0.3-1.5 s pauses, ignoring his turns (lots of overlap)
        Random r = new Random(5);
        float[] ref = new float[n]; boolean[] her = new boolean[n];
        int t = 48000, src = 0;
        while (t < n) {
            int len = (int) ((0.8 + 1.7 * r.nextDouble()) * 48000);
            for (int i = t; i < Math.min(n, t + len); i++) { ref[i] = herAll[(src++) % herAll.length] * (float) herLvl; her[i] = true; }
            t += len + (int) ((0.3 + 1.2 * r.nextDouble()) * 48000);
        }
        // what the earpiece plays (optionally distorted), then the two acoustic paths
        float[] spk = new float[n];
        for (int i = 0; i < n; i++) spk[i] = (float) (drive > 0 ? Math.tanh(drive * ref[i]) / drive : ref[i]);
        int d = echoMs * 48;
        boolean move = args.length > 7 && args[7].equals("move");   // he moves the phone half way
        float[] eTop = conv(spk, ir(r, 400, 3, 1.0), d);
        float[] eMouth = conv(spk, ir(r, 600, 6, Math.pow(10, mouthDb / 20)), d + 15);
        if (move) {
            float[] t2 = conv(spk, ir(r, 400, 3, 1.4), d), m2 = conv(spk, ir(r, 600, 6, Math.pow(10, (mouthDb + 3) / 20)), d + 25);
            for (int i = n / 2; i < n; i++) { eTop[i] = t2[i]; eMouth[i] = m2[i]; }
        }
        float[] micIn = new float[n], topIn = new float[n];
        for (int i = 0; i < n; i++) { micIn[i] = mouth[i] + eMouth[i]; topIn[i] = top[i] + eTop[i]; }
        // his talking: mouth mic clearly louder (from his clean saves, 10 ms windows)
        boolean[] him = new boolean[n];
        for (int b0 = 0; b0 + 480 <= n; b0 += 480) {
            double em = 0, et = 0;
            for (int i = b0; i < b0 + 480; i++) { em += mouth[i] * mouth[i]; et += top[i] * top[i]; }
            boolean h = em > 2.8 * et && em > 480 * 1e-6;
            for (int i = b0; i < b0 + 480; i++) him[i] = h;
        }
        Aec aec = new Aec();
        float[] out = new float[n], blkM = new float[480], blkT = new float[480], blkR = new float[480], blkO = new float[480];
        long t0 = System.nanoTime();
        int firstActive = -1, lastD = -2;
        for (int b0 = 0; b0 + 480 <= n; b0 += 480) {
            System.arraycopy(micIn, b0, blkM, 0, 480); System.arraycopy(topIn, b0, blkT, 0, 480); System.arraycopy(ref, b0, blkR, 0, 480);
            aec.process(blkM, blkT, blkR, 480, blkO);
            System.arraycopy(blkO, 0, out, b0, 480);
            if (firstActive < 0 && aec.active()) firstActive = b0;
            if (aec.delayMs() != lastD) { if (System.getenv("AEC_DEBUG") != null) System.out.printf("   %.1f s: delay %d ms (corr %.2f)%n", b0 / 48000.0, aec.delayMs(), aec.lastCorr()); lastD = aec.delayMs(); }
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        // results after a settling time
        int from = 15 * 48000;
        double[] eIn = new double[3], eRes = new double[3]; // 0 = only she talks, 1 = both talk, 2 = only he talks
        double voiceChange = 0, voice = 0;
        for (int i = from; i < n; i++) {
            double res = out[i] - mouth[i];
            int k = her[i] ? (him[i] ? 1 : 0) : (him[i] ? 2 : -1);
            if (k >= 0) { eIn[k] += eMouth[i] * eMouth[i]; eRes[k] += res * res; }
            boolean herNear = false;   // her echo can still be arriving up to delay + 30 ms after she stops
            for (int j = Math.max(0, i - d - 1500); j <= i && !herNear; j += 240) herNear = her[j];
            if (!herNear && him[i]) { voiceChange += res * res; voice += mouth[i] * mouth[i]; }
        }
        System.out.printf("echo %d ms, mouth echo %.0f dB, distortion %.1f, her level %.2f%s | found delay %d ms (corr %.2f), active from %.1f s, resets %d, delay moves %d, CPU %.1f ms per s%n",
            echoMs, mouthDb, drive, herLvl, move ? ", phone moved half way" : "", aec.delayMs(), aec.lastCorr(), firstActive / 48000.0, aec.resets(), aec.delayMoves(), ms / (n / 48000.0));
        System.out.printf("   her echo removed: while only she talks %.1f dB, while you both talk %.1f dB;  your voice alone changed: %s%n",
            10 * Math.log10(eIn[0] / (eRes[0] + 1e-20)), 10 * Math.log10(eIn[1] / (eRes[1] + 1e-20)),
            voiceChange == 0 ? "not at all (bit-exact)" : String.format("%.1f dB below your voice", 10 * Math.log10(voice / voiceChange)));
        // convergence curve: echo removed per 3 s (only-she-talks samples)
        StringBuilder sb = new StringBuilder("   echo removed per 3 s:");
        for (int s0 = 0; s0 + 3 * 48000 <= n; s0 += 3 * 48000) {
            double a = 0, b = 0;
            for (int i = s0; i < s0 + 3 * 48000; i++) if (her[i]) { a += eMouth[i] * eMouth[i]; double res = out[i] - mouth[i]; b += res * res; }
            sb.append(String.format(" %.0f", a > 0 ? 10 * Math.log10(a / (b + 1e-20)) : 0));
        }
        System.out.println(sb);
    }
}
