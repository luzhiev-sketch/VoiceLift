import sys
import numpy as np
from scipy.io import wavfile
from scipy import signal

sr, a = wavfile.read(sys.argv[1]); a = a.astype(np.float64)
_, b = wavfile.read(sys.argv[2]); b = b.astype(np.float64)
hop = int(0.02 * sr)
nf = min(len(a), len(b)) // hop
A = a[: nf * hop].reshape(nf, hop); B = b[: nf * hop].reshape(nf, hop)
ra = 20 * np.log10(np.sqrt(np.mean(A**2, 1)) + 1e-12)
rb = 20 * np.log10(np.sqrt(np.mean(B**2, 1)) + 1e-12)
pa = 20 * np.log10(np.max(np.abs(A), 1) + 1e-12)
quiet = ra <= np.percentile(ra, 20)
loud = ra >= np.percentile(ra, 80)
mid = (ra > np.percentile(ra, 45)) & (ra < np.percentile(ra, 65))
trans = ((pa - ra) > 15) & (pa > np.percentile(ra, 20) + 20)

def med(x, m): return np.median(x[m])
print(f"background frames: before {med(ra,quiet):.1f} dB  after {med(rb,quiet):.1f} dB")
print(f"soft speech frames: before {med(ra,mid):.1f}  after {med(rb,mid):.1f}")
print(f"loud speech frames: before {med(ra,loud):.1f}  after {med(rb,loud):.1f}")
print(f"kiss/transient frames: before {med(ra,trans):.1f}  after {med(rb,trans):.1f}")
print(f"voice-to-background gap: before {med(ra,loud)-med(ra,quiet):.1f} dB  after {med(rb,loud)-med(rb,quiet):.1f} dB")
print(f"kiss-to-background gap:  before {med(ra,trans)-med(ra,quiet):.1f} dB  after {med(rb,trans)-med(rb,quiet):.1f} dB")
print(f"samples in soft-clip zone (>0.8): {100*np.mean(np.abs(b)>0.8):.3f}%   peak {20*np.log10(np.max(np.abs(b))):.2f} dBFS")

def bands(x, m):
    f, p = signal.welch(x[: nf*hop].reshape(nf, hop)[m].reshape(-1), fs=sr, nperseg=2048)
    r = []
    for lo, hi in [(40,120),(120,250),(250,500),(500,1000),(1000,2000),(2000,4000),(4000,8000),(8000,12000)]:
        mm = (f>=lo)&(f<hi); r.append(10*np.log10(np.mean(p[mm])+1e-20))
    return np.array(r)
print("voice band balance rel. to 120-250 Hz (before -> after):")
names = ["40-120","120-250","250-500","500-1k","1k-2k","2k-4k","4k-8k","8k-12k"]
va, vb = bands(a, loud), bands(b, loud)
for n, x1, x2 in zip(names, va - va[1], vb - vb[1]):
    print(f"  {n:8s} {x1:6.1f} -> {x2:6.1f}")
