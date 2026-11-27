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
    elif kind == "lp":
        al = sn / (2 * q)
        b = [(1 - cs) / 2, 1 - cs, (1 - cs) / 2]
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
    # Poco -> Samsung match (measured on the owner's recordings): the Poco loses
    # 20-26 dB at 62-79 Hz (his fundamental), and is ~5 dB hot at 1.25 kHz,
    # ~3 dB at 2.5 kHz and ~4 dB at 6.3 kHz. Depth = fundamental restore.
    for kind, f, g, q in [("hp", 35, 0, 0.707), ("peak", 72, depth, 1.8), ("peak", 125, -4.0, 1.4), ("peak", 250, 0.0, 1.0),
                          ("peak", 1250, -4.0, 1.4), ("high", 3000, -3.0, 0), ("peak", 6300, -3.0, 1.4),
                          ("peak", 2800, clarity, 0.7), ("high", 7000, air, 0)]:
        b, a = biquad(kind, f, sr, g, q if q else 0.707)
        y = lfilter(b, a, y)

    # Sidechain for the background cut: only the voice band (80 Hz - 1 kHz) can open it,
    # so bird chirps and hiss (2-8 kHz) can't.
    bs1, as1 = biquad("hp", 80, sr, 0, 0.707)
    bs2, as2 = biquad("lp", 1000, sr, 0, 0.707)
    side = lfilter(bs2, as2, lfilter(bs1, as1, y))

    lift = min(max(lift / 100, 0), 1)
    thr = -18 - 22 * lift
    ratio = 1 + 3 * lift
    slope = 1 - 1 / ratio
    makeup = min(12, -thr * slope * 0.7)
    outg = 10 ** (out / 20)
    cut = min(max(cut / 100, 0), 1)
    gate_on = cut > 0.001
    margin = (float(sys.argv[4]) if len(sys.argv) > 4 else 9) + 4 * cut
    rng = 6 + 30 * cut

    atk = np.exp(-1 / (0.004 * sr)); rel = np.exp(-1 / (0.160 * sr))
    g_atk = np.exp(-1 / (0.001 * sr)); g_rel = np.exp(-1 / (0.120 * sr))
    hold_n = int(0.120 * sr)
    open_c = np.exp(-1 / (0.003 * sr)); close_c = np.exp(-1 / (0.080 * sr))
    f_rise = 1.5 / sr; f_fall = np.exp(-1 / (0.3 * sr))
    L = 8.685889638065035

    env = 0.0; genv = 0.0; hold = 0; ggain = 0.0; floor = -60.0
    venv = 0.0
    v_atk = np.exp(-1 / (0.002 * sr)); v_rel = np.exp(-1 / (0.030 * sr))
    blk_n = int(0.1 * sr); blk_sum = 0.0; blk_cnt = 0
    ring = [None] * 20  # 2 s of 100 ms block averages
    ring_i = 0; floor_target = -60.0
    f_smooth = np.exp(-1 / (0.25 * sr))
    outv = np.empty_like(y)
    gate_trace = np.empty_like(y)
    for i, v in enumerate(y):
        gm = 1.0
        if gate_on:
            ga = abs(side[i])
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
        # Lift only boosts while your voice band is active (fast, no hold), so the
        # gaps between words (birds, PC) never get the makeup boost.
        sa = abs(side[i])
        venv = v_atk * venv + (1 - v_atk) * sa if sa > venv else v_rel * venv + (1 - v_rel) * sa
        vdb = L * np.log(venv + 1e-9)
        voice_amt = min(max((vdb - floor - 4) / 8, 0.0), 1.0)
        a_ = abs(v)
        env = atk * env + (1 - atk) * a_ if a_ > env else rel * env + (1 - rel) * a_
        ed = L * np.log(env + 1e-9)
        gdb = makeup
        if ed > thr:
            gdb -= (ed - thr) * slope
        gdb *= voice_amt  # whole lift stage only acts on your voice; birds/PC pass at unity
        z = v * 10 ** (gdb / 20) * outg * gm
        az = abs(z)
        if az > 0.8:
            z = np.sign(z) * (0.8 + 0.2 * np.tanh((az - 0.8) / 0.2))
        outv[i] = z
        gate_trace[i] = ggain
    return outv, gate_trace


if __name__ == "__main__":
    src, dst = sys.argv[1], sys.argv[2]
    params = [float(v) for v in sys.argv[3].split(",")] if len(sys.argv) > 3 else [0, 10, 0, 0, 45, 0, 50]
    sr, x = wavfile.read(src)
    x = x.astype(np.float64)
    y, gt = process(x, sr, params)
    wavfile.write(dst, sr, y.astype(np.float32))
    np.save(dst + ".gate.npy", gt[:: int(0.02 * sr)])
    print("done", dst, "peak", 20 * np.log10(np.max(np.abs(y)) + 1e-12))
