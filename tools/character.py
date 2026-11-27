"""Voice character: dynamics (not monotonous), breathiness, breath sounds, pitch movement."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfilt

def bandframes(x, sr, lo, hi, hop):
    sos = butter(4, [lo, hi], btype="band", fs=sr, output="sos")
    y = sosfilt(sos, x); nf = len(y) // hop
    return 20 * np.log10(np.sqrt(np.mean(y[: nf * hop].reshape(nf, hop) ** 2, 1)) + 1e-12)

print(f"{'file':22s} {'dyn p90-p10':>11s} {'dyn std':>8s} {'breathy 3-8k vs body':>21s} {'breath frames':>13s} {'breath lvl vs voice':>19s} {'pitch range':>11s}")
for path in sys.argv[1:]:
    sr, x = wavfile.read(path); x = x.astype(float)
    hop = int(0.05 * sr)
    body = bandframes(x, sr, 100, 600, hop)
    air = bandframes(x, sr, 3000, 8000, hop)
    voiced = body > np.percentile(body, 30) + 10
    # dynamics of the voice: spread of 50 ms body levels while voiced
    dyn = np.percentile(body[voiced], 90) - np.percentile(body[voiced], 10)
    dstd = np.std(body[voiced])
    breathy = np.median(air[voiced] - body[voiced])
    # breath sounds: air band up, body band near floor
    floor_b = np.percentile(body, 20); floor_a = np.percentile(air, 20)
    breath = (~voiced) & (air > floor_a + 10) & (body < floor_b + 8)
    blev = np.median(air[breath]) - np.median(body[voiced]) if breath.sum() else float("nan")
    # pitch range (semitones p10-p90) on voiced 40 ms frames
    w = int(0.04 * sr); f0 = []
    for i in np.where(voiced)[0]:
        s = x[i * hop: i * hop + w]
        if len(s) < w: continue
        s = s - s.mean(); ac = np.correlate(s, s, "full")[w - 1:]
        lo, hi = int(sr / 400), int(sr / 55)
        k = lo + np.argmax(ac[lo:hi])
        if ac[0] > 0 and ac[k] / ac[0] > 0.45: f0.append(sr / k)
    pr = 12 * np.log2(np.percentile(f0, 90) / np.percentile(f0, 10)) if len(f0) > 5 else float("nan")
    name = path.split("/")[-1]
    print(f"{name:22s} {dyn:9.1f}dB {dstd:6.1f}dB {breathy:19.1f}dB {breath.sum():13d} {blev:17.1f}dB {pr:9.1f}st")
