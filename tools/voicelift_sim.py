"""Offline mirror of VoiceLift's Dsp.kt, to render before/after demos on a recording."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import lfilter


def biquad(kind, f, sr, gain_db=0.0, q=0.707):
    w = 2 * np.pi * f / sr
    cs, sn = np.cos(w), np.sin(w)
    if kind == "hp":
        al = sn / (2 * q)
        b = [(1 + cs) / 2, -(1 + cs), (1 + cs) / 2]
        a = [1 + al, -2 * cs, 1 - al]
    elif kind == "peak":
        A = 10 ** (gain_db / 40)
        al = sn / (2 * q)
        b = [1 + al * A, -2 * cs, 1 - al * A]
        a = [1 + al / A, -2 * cs, 1 - al / A]
    elif kind in ("low", "high"):
        A = 10 ** (gain_db / 40)
        sq = 2 * np.sqrt(A) * (sn / 2 * np.sqrt(2))
        if kind == "low":
            b = [A * ((A + 1) - (A - 1) * cs + sq), 2 * A * ((A - 1) - (A + 1) * cs), A * ((A + 1) - (A - 1) * cs - sq)]
            a = [(A + 1) + (A - 1) * cs + sq, -2 * ((A - 1) + (A + 1) * cs), (A + 1) + (A - 1) * cs - sq]
        else:
            b = [A * ((A + 1) + (A - 1) * cs + sq), -2 * A * ((A - 1) + (A + 1) * cs), A * ((A + 1) + (A - 1) * cs - sq)]
            a = [(A + 1) - (A - 1) * cs + sq, 2 * ((A - 1) - (A + 1) * cs), (A + 1) - (A - 1) * cs - sq]
    b = np.array(b) / a[0]
    a = np.array(a) / a[0]
    return b, a


def process(x, sr, p):
    inp, depth, clarity, air, lift, out, cut = p
    y = x * 10 ** (inp / 20)
    for kind, f, g, q in [("hp", 45, 0, 0.707), ("low", 120, depth, 0), ("peak", 300, -2.5, 1.0),
                          ("peak", 2800, clarity, 0.7), ("high", 7000, air, 0)]:
        b, a = biquad(kind, f, sr, g, q if q else 0.707)
        y = lfilter(b, a, y)

    lift = min(max(lift / 100, 0), 1)
    thr = -18 - 22 * lift
    ratio = 1 + 3 * lift
    slope = 1 - 1 / ratio
    makeup = min(12, -thr * slope * 0.7)
    outg = 10 ** (out / 20)
    cut = min(max(cut / 100, 0), 1)
    gate_on = cut > 0.001
    margin = 12 + 4 * cut
    rng = 6 + 30 * cut

    atk = np.exp(-1 / (0.004 * sr)); rel = np.exp(-1 / (0.160 * sr))
    g_atk = np.exp(-1 / (0.001 * sr)); g_rel = np.exp(-1 / (0.120 * sr))
    hold_n = int(0.120 * sr)
    open_c = np.exp(-1 / (0.003 * sr)); close_c = np.exp(-1 / (0.080 * sr))
    f_rise = 1.5 / sr; f_fall = np.exp(-1 / (0.3 * sr))
    L = 8.685889638065035

    env = 0.0; genv = 0.0; hold = 0; ggain = 0.0; floor = -60.0
    blk_n = int(0.1 * sr); blk_sum = 0.0; blk_cnt = 0
    ring = [None] * 20  # 2 s of 100 ms block averages
    ring_i = 0; floor_target = -60.0
    f_smooth = np.exp(-1 / (0.25 * sr))
    outv = np.empty_like(y)
    gate_trace = np.empty_like(y)
    for i, v in enumerate(y):
        gm = 1.0
        if gate_on:
            ga = abs(v)
            if ga > genv:
                genv = g_atk * genv + (1 - g_atk) * ga; hold = hold_n
            elif hold > 0:
                hold -= 1
            else:
                genv = g_rel * genv + (1 - g_rel) * ga
            gd = L * np.log(genv + 1e-9)
            # Minimum statistics: floor = quietest 100 ms block of the last 2 s.
            blk_sum += gd; blk_cnt += 1
            if blk_cnt >= blk_n:
                ring[ring_i] = blk_sum / blk_cnt
                ring_i = (ring_i + 1) % len(ring)
                blk_sum = 0.0; blk_cnt = 0
                vals = [r for r in ring if r is not None]
                floor_target = min(max(min(vals), -90), -15)
            floor = f_smooth * floor + (1 - f_smooth) * floor_target
            t = floor + margin
            target = 0.0 if gd >= t else -min(rng, (t - gd) * 1.5)
            c = open_c if target > ggain else close_c
            ggain = c * ggain + (1 - c) * target
            gm = 10 ** (ggain / 20)
        a_ = abs(v)
        env = atk * env + (1 - atk) * a_ if a_ > env else rel * env + (1 - rel) * a_
        ed = L * np.log(env + 1e-9)
        gdb = makeup
        if ed > thr:
            gdb -= (ed - thr) * slope
        z = v * 10 ** (gdb / 20) * outg * gm
        az = abs(z)
        if az > 0.8:
            z = np.sign(z) * (0.8 + 0.2 * np.tanh((az - 0.8) / 0.2))
        outv[i] = z
        gate_trace[i] = ggain
    return outv, gate_trace


if __name__ == "__main__":
    src, dst = sys.argv[1], sys.argv[2]
    params = [float(v) for v in sys.argv[3].split(",")] if len(sys.argv) > 3 else [0, 3, 5, 1, 45, 0, 50]
    sr, x = wavfile.read(src)
    x = x.astype(np.float64)
    y, gt = process(x, sr, params)
    wavfile.write(dst, sr, y.astype(np.float32))
    np.save(dst + ".gate.npy", gt[:: int(0.02 * sr)])
    print("done", dst, "peak", 20 * np.log10(np.max(np.abs(y)) + 1e-12))
