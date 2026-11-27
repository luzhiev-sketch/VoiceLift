import sys
import numpy as np
from scipy.io import wavfile
from scipy import signal

path = sys.argv[1]
sr, x = wavfile.read(path)
x = x.astype(np.float64)
print(f"sr={sr} dur={len(x)/sr:.1f}s peak={20*np.log10(np.max(np.abs(x))+1e-12):.1f} dBFS")

# Frame levels (20 ms)
hop = int(0.02 * sr)
nf = len(x) // hop
fr = x[: nf * hop].reshape(nf, hop)
rms_db = 20 * np.log10(np.sqrt(np.mean(fr**2, axis=1)) + 1e-12)
pk_db = 20 * np.log10(np.max(np.abs(fr), axis=1) + 1e-12)

pct = np.percentile(rms_db, [5, 10, 25, 50, 75, 90, 95, 99])
print("frame RMS percentiles 5/10/25/50/75/90/95/99:", " ".join(f"{p:.1f}" for p in pct))

# Histogram of levels to find modes
hist, edges = np.histogram(rms_db, bins=np.arange(-90, 0, 3))
print("level histogram (dB bin: % frames):")
for h, e in zip(hist, edges):
    if h:
        print(f"  {e:6.0f}..{e+3:4.0f}: {100*h/nf:5.1f}% {'#'*int(60*h/nf)}")

# Timeline, 1 s resolution
print("timeline (1 s): median/max frame RMS dB")
per = int(1 / 0.02)
for i in range(0, nf, per):
    seg = rms_db[i:i+per]
    print(f"  {i*0.02:5.1f}s  med {np.median(seg):6.1f}  max {np.max(seg):6.1f}  {'#'*max(0,int((np.max(seg)+70)/2))}")

# Classify: noise floor = quiet frames, voice = loud frames
floor_thr = np.percentile(rms_db, 20)
loud_thr = np.percentile(rms_db, 80)
quiet = rms_db <= floor_thr
loud = rms_db >= loud_thr
print(f"quiet frames <= {floor_thr:.1f} dB, loud frames >= {loud_thr:.1f} dB")

def spectrum(mask):
    segs = fr[mask]
    w = np.hanning(hop)
    n = 4096
    acc = np.zeros(n // 2 + 1)
    # concatenate masked frames into longer chunks for better resolution
    cat = segs.reshape(-1)
    f, p = signal.welch(cat, fs=sr, nperseg=n)
    return f, 10 * np.log10(p + 1e-20)

fq, pq = spectrum(quiet)
fl, pl = spectrum(loud)
bands = [(40, 80), (80, 120), (120, 180), (180, 250), (250, 400), (400, 700), (700, 1200),
         (1200, 2000), (2000, 3000), (3000, 4500), (4500, 6500), (6500, 9000), (9000, 12000), (12000, 16000), (16000, 20000)]
print("band energy dB (loud=voice, quiet=background, diff):")
for a, b in bands:
    m = (fq >= a) & (fq < b)
    vq = 10 * np.log10(np.mean(10 ** (pq[m] / 10)))
    vl = 10 * np.log10(np.mean(10 ** (pl[m] / 10)))
    print(f"  {a:5d}-{b:5d} Hz  voice {vl:6.1f}  bg {vq:6.1f}  snr {vl-vq:5.1f}")

# Pitch (autocorrelation) on loud frames, 40 ms windows
win = int(0.04 * sr)
f0s = []
for i in np.where(loud)[0]:
    s = i * hop
    seg = x[s:s+win]
    if len(seg) < win:
        continue
    seg = seg - seg.mean()
    ac = np.correlate(seg, seg, 'full')[win-1:]
    lo, hi = int(sr / 400), int(sr / 55)
    if hi >= len(ac):
        continue
    k = lo + np.argmax(ac[lo:hi])
    if ac[0] > 0 and ac[k] / ac[0] > 0.45:
        f0s.append(sr / k)
f0s = np.array(f0s)
if len(f0s):
    print(f"pitch: voiced frames {len(f0s)}, median {np.median(f0s):.0f} Hz, p10 {np.percentile(f0s,10):.0f}, p90 {np.percentile(f0s,90):.0f}")

# Spectral centroid of voice vs background
def centroid(f, p):
    lin = 10 ** (p / 10)
    return np.sum(f * lin) / np.sum(lin)
print(f"centroid voice {centroid(fl, pl):.0f} Hz, background {centroid(fq, pq):.0f} Hz")

# Transients (possible kisses): short frames with peak/rms crest high and level above floor
crest = pk_db - rms_db
cand = np.where((crest > 15) & (pk_db > floor_thr + 20))[0]
print(f"transient-like frames (crest>15dB, peak>floor+20): {len(cand)}; times: " +
      ", ".join(f"{c*0.02:.2f}" for c in cand[:40]))
