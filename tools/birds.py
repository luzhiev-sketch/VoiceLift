"""Measure bird-like events (high-band energy while you're not talking) before/after."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfilt

sr, a = wavfile.read(sys.argv[1]); a = a.astype(np.float64)
_, b = wavfile.read(sys.argv[2]); b = b.astype(np.float64)
n = min(len(a), len(b)); a, b = a[:n], b[:n]
hop = int(0.02 * sr); nf = n // hop

def band(x, lo, hi):
    sos = butter(4, [lo, hi], btype="band", fs=sr, output="sos")
    y = sosfilt(sos, x)[: nf * hop].reshape(nf, hop)
    return 20 * np.log10(np.sqrt(np.mean(y**2, 1)) + 1e-12)

lo_a = band(a, 80, 1000)          # where his voice lives
hi_a = band(a, 2000, 8000)        # where birds live
hi_b = band(b, 2000, 8000)
lo_b = band(b, 80, 1000)

floor_lo = np.percentile(lo_a, 20)
not_talking = lo_a < floor_lo + 6
hi_floor = np.percentile(hi_a[not_talking], 30)
birds = not_talking & (hi_a > hi_floor + 8)
talking = lo_a > np.percentile(lo_a, 70)
print(f"frames: not talking {not_talking.sum()}, bird events {birds.sum()}, talking {talking.sum()}")
print(f"bird events 2-8 kHz: before {np.median(hi_a[birds]):.1f} dB  after {np.median(hi_b[birds]):.1f} dB")
print(f"quiet hiss  2-8 kHz: before {np.median(hi_a[not_talking & ~birds]):.1f}  after {np.median(hi_b[not_talking & ~birds]):.1f}")
print(f"your voice 80-1k:    before {np.median(lo_a[talking]):.1f}  after {np.median(lo_b[talking]):.1f}")
print(f"your voice 2-8k:     before {np.median(hi_a[talking]):.1f}  after {np.median(hi_b[talking]):.1f}")
print("bird event times (s):", np.round(np.where(birds)[0][:25] * 0.02, 2))
