"""Spectral difference Samsung (target) vs Xiaomi on voiced frames, 1/3-octave."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfilt, welch

def voiced_spectrum(path):
    sr, x = wavfile.read(path); x = x.astype(float)
    hop = int(0.02 * sr); nf = len(x) // hop
    fr = x[: nf * hop].reshape(nf, hop)
    sos = butter(4, [80, 1000], btype="band", fs=sr, output="sos")
    lo = 20 * np.log10(np.sqrt(np.mean(sosfilt(sos, x)[: nf * hop].reshape(nf, hop) ** 2, 1)) + 1e-12)
    voiced = lo > np.percentile(lo, 20) + 12
    f, p = welch(fr[voiced].reshape(-1), fs=sr, nperseg=8192)
    return f, p

f, ps = voiced_spectrum(sys.argv[1])
_, px = voiced_spectrum(sys.argv[2])
centers = 1000 * 2 ** (np.arange(-14, 12) / 3)   # ~62 Hz .. 12.7 kHz
diffs = []
for c in centers:
    m = (f >= c / 2 ** (1 / 6)) & (f < c * 2 ** (1 / 6))
    s = 10 * np.log10(np.mean(ps[m])); x = 10 * np.log10(np.mean(px[m]))
    diffs.append((c, s, x))
ref = np.mean([s - x for c, s, x in diffs if 150 <= c <= 500])  # align level in the body of the voice
print(f"level offset (Samsung - Xiaomi, 150-500 Hz) = {ref:.1f} dB")
print("  freq   samsung  xiaomi  needed boost for Xiaomi")
for c, s, x in diffs:
    print(f"{c:7.0f}  {s:7.1f} {x:7.1f}   {s - x - ref:+5.1f}")
np.save("/home/claude/analysis/match_curve.npy", np.array([[c, s - x - ref] for c, s, x in diffs]))
