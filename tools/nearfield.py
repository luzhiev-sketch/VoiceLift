"""Two-mic near-field focus (prototype mirrored by NearField.kt)."""
import numpy as np

class NearField:
    def __init__(self, sr, focus=0.6):
        self.N = 512; self.H = 256
        n = np.arange(self.N)
        self.win = np.sqrt(0.5 - 0.5 * np.cos(2 * np.pi * n / self.N))  # sqrt periodic Hann, COLA at 50%
        K = self.N // 2 + 1
        self.pn = np.full(K, 1e-10); self.pf = np.full(K, 1e-10)
        self.base = np.zeros(K); self.gains = []; self.g = np.ones(K)
        self.floor_lin = 10 ** (-30 * focus / 20)
        self.lvl_ring = []; self.floor_db = -80.0
        self.side = 0.0  # >0: channel 0 is the mouth mic
        self.frames = 0
    def frame(self, a, b):
        """a, b: N samples of both mics. Returns processed N samples (windowed for OLA) of the near mic."""
        A = np.fft.rfft(a * self.win); B = np.fft.rfft(b * self.win)
        pa = np.abs(A) ** 2 + 1e-12; pb = np.abs(B) ** 2 + 1e-12
        la, lb = 10 * np.log10(pa.sum()), 10 * np.log10(pb.sum())
        lvl = max(la, lb)
        self.lvl_ring.append(lvl); self.lvl_ring = self.lvl_ring[-375:]  # ~2 s of hops
        self.floor_db = min(self.lvl_ring)
        if lvl > self.floor_db + 20:   # loud = you talking: the louder mic is the mouth mic
            self.side += 0.02 * (np.clip(la - lb, -20, 20) - self.side)
        X, Pn, Pf = (A, pa, pb) if self.side >= 0 else (B, pb, pa)
        self.pn = 0.3 * self.pn + 0.7 * Pn; self.pf = 0.3 * self.pf + 0.7 * Pf
        ild = 10 * np.log10(self.pn / self.pf)
        # far sounds are the low end of the ILD per bin: track it (falls fast, rises slowly)
        self.base += np.where(ild < self.base, 0.05, 0.002) * (ild - self.base)
        rel = ild - self.base
        t = np.clip((rel - 3) / 3, 0, 1)
        tg = self.floor_lin + (1 - self.floor_lin) * t
        self.g = np.where(tg > self.g, 0.5 * self.g + 0.5 * tg, 0.85 * self.g + 0.15 * tg)
        self.gains.append(self.g.copy())
        return np.fft.irfft(X * self.g) * self.win

def run(a, b, sr, focus=0.6):
    nf = NearField(sr, focus); N, H = nf.N, nf.H
    out = np.zeros(len(a) + N)
    for s in range(0, len(a) - N, H):
        out[s:s + N] += nf.frame(a[s:s + N], b[s:s + N])
    return out[:len(a)], nf

def apply_gains(x, gains, nf):
    N, H = nf.N, nf.H; out = np.zeros(len(x) + N)
    for i, s in enumerate(range(0, len(x) - N, H)):
        out[s:s + N] += np.fft.irfft(np.fft.rfft(x[s:s + N] * nf.win) * gains[i]) * nf.win
    return out[:len(x)]
