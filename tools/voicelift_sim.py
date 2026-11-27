"""Offline mirror of Dsp.kt (build 12: breath-aware, two-mic tone fix, sexy/intimate)."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import lfilter
from biquad import biquad

L = 8.685889638065035

def eq(x, sr, depth, clarity, air, sexy=0.0, two_mic=False):
    y = x
    extra = []
    if two_mic:   # the 2-mic capture is boomier and darker than the 1-mic one (measured, build 10)
        extra += [("peak", 110, -5, 1.2), ("peak", 900, 4, 1.2), ("peak", 2000, -5, 1.6), ("peak", 6500, 3, 0.9)]
    extra += [("peak", 2800, -2 * sexy / 0.6, 1.2), ("peak", 8000, 1.5 * sexy / 0.6, 1.0)]
    for kind, f, g, q in [("hp", 35, 0, 0.707), ("peak", 70, depth, 1.8), ("peak", 80, depth * 5 / 28, 3.0), ("peak", 120, -12, 1.2), ("peak", 500, 3, 1.4),
                          ("peak", 1150, -9, 1.4), ("peak", 2600, 4, 0.9), ("peak", 6500, -10, 1.4),
                          ("peak", 2800, clarity, 0.7), ("high", 7000, air, 0.707)] + extra:
        b, a = biquad(kind, f, sr, g, q); y = lfilter(b, a, y)
    return y

def process(x, sr, p, flat_thr=0.12, rel_c=0.0003, trace=False, two_mic=False):
    p = list(p) + [0.0] * (10 - len(p))
    inp, depth, clarity, air, lift, out, cut, breath_db, _focus, sexy = p[:10]
    sexy = min(max(sexy / 100, 0), 1)
    y = eq(x * 10 ** (inp / 20), sr, depth, clarity, air, sexy, two_mic) * 10 ** (-3 / 20)
    breath_db += 0 * sexy
    lift += 10 * sexy
    b1, a1 = biquad("hp", 80, sr, 0, 0.707); b2, a2 = biquad("lp", 1000, sr, 0, 0.707)
    side = lfilter(b2, a2, lfilter(b1, a1, y))
    lift = min(max(lift / 100, 0), 1)
    thr = -18 - 22 * lift; slope = 1 - 1 / (1 + 3 * lift); makeup = min(12, -thr * slope * 0.7)
    outg = 10 ** (out / 20); cut = min(max(cut / 100, 0), 1); gate_on = cut > 0.001
    margin = 9 + 4 * cut; rng = (6 + 30 * cut)
    atk = np.exp(-1 / (0.004 * sr)); rel = np.exp(-1 / (0.160 * sr))
    g_atk = np.exp(-1 / (0.001 * sr)); g_rel = np.exp(-1 / (0.120 * sr)); hold_n = int(0.12 * sr)
    open_c = np.exp(-1 / (0.003 * sr)); close_c = np.exp(-1 / (0.080 * sr))
    v_atk = np.exp(-1 / (0.002 * sr)); v_rel = np.exp(-1 / (0.030 * sr))
    f_smooth = np.exp(-1 / (0.25 * sr)); blk_n = int(0.1 * sr)
    N = 512; win = 0.5 - 0.5 * np.cos(2 * np.pi * np.arange(N) / (N - 1))
    lo, hi = int(2000 * N / sr), int(9000 * N / sr)
    air_ring = [None] * 190; ar_i = 0
    env = genv = ggain = venv = 0.0; hold = 0; floor = floor_t = -60.0
    blk_sum = 0.0; blk_cnt = 0; ring = [None] * 20; ring_i = 0
    bamt = 0.0; btgt = 0.0
    outv = np.empty_like(y); bt = np.zeros(len(y) // N + 1); vas = np.zeros(len(y))
    for i, v in enumerate(y):
        if (i + 1) % N == 0:
            s = np.fft.fft(y[i + 1 - N:i + 1] * win)[lo:hi + 1]
            pw = np.abs(s) ** 2 + 1e-20; mean = pw.mean()
            flat = np.exp(np.mean(np.log(pw))) / mean; adb = 10 * np.log10(mean)
            air_ring[ar_i] = adb; ar_i = (ar_i + 1) % 190
            fl = min(r for r in air_ring if r is not None)
            body_quiet = L * np.log(venv + 1e-9) < floor + 8
            btgt = 1.0 if (flat > flat_thr and adb > fl + 8 and body_quiet) else 0.0
            bt[i // N] = btgt
        bamt += (btgt - bamt) * (0.02 if btgt > bamt else rel_c)
        gm = 1.0
        ga = abs(side[i])
        if ga > genv: genv = g_atk * genv + (1 - g_atk) * ga; hold = hold_n
        elif hold > 0: hold -= 1
        else: genv = g_rel * genv + (1 - g_rel) * ga
        gd = L * np.log(genv + 1e-9)
        blk_sum += gd; blk_cnt += 1
        if blk_cnt >= blk_n:
            ring[ring_i] = blk_sum / blk_cnt; ring_i = (ring_i + 1) % 20; blk_sum = 0.0; blk_cnt = 0
            floor_t = min(max(min(r for r in ring if r is not None), -90), -15)
        floor = f_smooth * floor + (1 - f_smooth) * floor_t
        if gate_on:
            t = floor + margin
            target = 0.0 if gd >= t else -min(rng, (t - gd) * 1.5)
            target *= (1 - bamt)
            c = open_c if target > ggain else close_c
            ggain = c * ggain + (1 - c) * target; gm = 10 ** (ggain / 20)
        sa = abs(side[i])
        venv = v_atk * venv + (1 - v_atk) * sa if sa > venv else v_rel * venv + (1 - v_rel) * sa
        vamt = min(max((L * np.log(venv + 1e-9) - floor - 4) / 8, 0.0), 1.0)
        vas[i] = vamt
        a_ = abs(v); env = atk * env + (1 - atk) * a_ if a_ > env else rel * env + (1 - rel) * a_
        ed = L * np.log(env + 1e-9)
        gdb = makeup - ((ed - thr) * slope if ed > thr else 0)
        gdb *= vamt
        gdb += breath_db * bamt * (1 - vamt)
        z = v * 10 ** (gdb / 20) * outg * gm
        az = abs(z)
        if az > 0.8: z = np.sign(z) * (0.8 + 0.2 * np.tanh((az - 0.8) / 0.2))
        outv[i] = z
    if trace == 'va': return outv, vas
    return (outv, bt) if trace else outv

if __name__ == "__main__":
    sr, x = wavfile.read(sys.argv[1]); x = x.astype(float)
    p = [float(v) for v in sys.argv[3].split(",")]
    kw = {}
    if len(sys.argv) > 4: kw["flat_thr"] = float(sys.argv[4])
    if len(sys.argv) > 5: kw["rel_c"] = float(sys.argv[5])
    y, bt = process(x, sr, p, trace=True, **kw)
    wavfile.write(sys.argv[2], sr, y.astype(np.float32))
    print(sys.argv[2], "breath blocks", int(bt.sum()), "of", len(bt), "peak", round(20*np.log10(np.abs(y).max()),1))
