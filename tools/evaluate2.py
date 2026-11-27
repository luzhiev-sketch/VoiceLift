"""Before/after with voice-aware classes (bird chirps excluded from 'speech' and 'kisses')."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfilt
sr, a = wavfile.read(sys.argv[1]); a = a.astype(float)
_, b = wavfile.read(sys.argv[2]); b = b.astype(float)
n = min(len(a), len(b)); a, b = a[:n], b[:n]
hop = int(0.02 * sr); nf = n // hop
def fr(x): return x[: nf * hop].reshape(nf, hop)
def db(v): return 20 * np.log10(v + 1e-12)
def band(x, lo, hi):
    sos = butter(4, [lo, hi], btype="band", fs=sr, output="sos")
    return db(np.sqrt(np.mean(fr(sosfilt(sos, x)) ** 2, 1)))
ra, rb = db(np.sqrt(np.mean(fr(a) ** 2, 1))), db(np.sqrt(np.mean(fr(b) ** 2, 1)))
pa = db(np.max(np.abs(fr(a)), 1))
lo = band(a, 80, 1000); hi = band(a, 2000, 8000)
flo = np.percentile(lo, 20)
voiced = lo > flo + 12
nt = lo < flo + 6
birds = nt & (hi > np.percentile(hi[nt], 30) + 8)
quiet = nt & ~birds
crest = pa - ra
kiss = (crest > 12) & (lo > flo + 8) & (lo < np.percentile(lo, 60))
soft = voiced & (ra < np.percentile(ra[voiced], 35))
loud = voiced & (ra > np.percentile(ra[voiced], 75))
def row(name, m):
    print(f"{name:22s} n={m.sum():4d}  before {np.median(ra[m]):6.1f}  after {np.median(rb[m]):6.1f}  change {np.median(rb[m]-ra[m]):+5.1f} dB")
row("background (no birds)", quiet)
row("bird chirps", birds)
row("soft speech", soft)
row("loud speech", loud)
row("kisses/lip sounds", kiss)
