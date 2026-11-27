"""Split 'high band up, body quiet' frames into noisy (breath) vs tonal (birds) by spectral flatness."""
import sys
import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfilt
for path in sys.argv[1:]:
    sr, x = wavfile.read(path); x = x.astype(float)
    hop = int(0.05 * sr); nf = len(x) // hop
    def bf(lo, hi):
        y = sosfilt(butter(4, [lo, hi], btype="band", fs=sr, output="sos"), x)
        return 20 * np.log10(np.sqrt(np.mean(y[: nf * hop].reshape(nf, hop) ** 2, 1)) + 1e-12)
    body, air = bf(100, 600), bf(3000, 8000)
    voiced = body > np.percentile(body, 30) + 10
    cand = (~voiced) & (air > np.percentile(air, 20) + 10) & (body < np.percentile(body, 20) + 8)
    f = np.fft.rfftfreq(hop, 1 / sr); band = (f >= 2000) & (f <= 9000)
    flat = []
    for i in np.where(cand)[0]:
        s = np.abs(np.fft.rfft(x[i * hop:(i + 1) * hop] * np.hanning(hop)))[band] ** 2 + 1e-20
        flat.append(np.exp(np.mean(np.log(s))) / np.mean(s))
    flat = np.array(flat)
    v = np.where(voiced)[0]
    print(f"{path.split('/')[-1]:16s} candidates {cand.sum():3d}: noisy/breath (flatness>0.25) {np.sum(flat>0.25):3d}, tonal/birds (<0.08) {np.sum(flat<0.08):3d}, between {np.sum((flat>=0.08)&(flat<=0.25)):3d}; median flatness {np.median(flat) if len(flat) else float('nan'):.3f}")
