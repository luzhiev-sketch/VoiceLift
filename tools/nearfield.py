"""Two-mic close-voice focus: streaming mirror of NearField.kt (build 10)."""
import numpy as np

class NearField:
    def __init__(self, sr=48000, focus=0.8):
        self.N, self.H = 512, 256
        n = np.arange(self.N)
        self.win = np.sqrt(0.5 - 0.5 * np.cos(2 * np.pi * n / self.N))
        K = self.N // 2 + 1
        f = np.arange(K) * sr / self.N
        self.low = (f >= 80) & (f < 1000)
        self.mid = (f >= 1000) & (f < 2500)
        self.hi = f >= 2500
        self.lo_db = np.where(self.mid, 1.0, np.where(self.hi, 4.0, 3.0)); self.w_db = np.where(self.mid, 3.0, 4.0)
        self.pn = np.full(K, 1e-10); self.pf = np.full(K, 1e-10)
        self.base = np.zeros(K); self.g = np.ones(K)
        self.floor_lin = 10 ** (-30 * focus / 20)
        self.ring = []; self.peak = -60.0; self.side = -6.0; self.near_a = False   # Poco F6: ch1 is the mouth (bottom) mic
        self.dring = []; self.hops = 0; self.active = True; self.p90 = 9.0; self.proven = False; self.low = 0
        self.log = []
    def frame(self, a, b):
        A = np.fft.rfft(a * self.win); B = np.fft.rfft(b * self.win)
        pa = np.abs(A) ** 2 + 1e-12; pb = np.abs(B) ** 2 + 1e-12
        la, lb = 10 * np.log10(pa[self.low].sum()), 10 * np.log10(pb[self.low].sum())
        lvl = max(la, lb)
        self.ring.append(lvl); self.ring = self.ring[-375:]
        floor = min(self.ring)
        d = la - lb
        # your voice is the loudest thing at the mic: only learn the mouth mic from near-peak frames
        self.peak = lvl if lvl > self.peak else self.peak - 0.002
        if lvl > max(floor + 8, self.peak - 10) and abs(d) < 13:
            self.side += 0.02 * (d - self.side)
            self.dring.append(-d); self.dring = self.dring[-1000:]   # how much louder the mouth mic (ch1) is
        # safety: is your voice clearly louder in one mic? (p90 of the level difference, last ~5 s)
        self.hops += 1
        if self.hops % 94 == 0 and len(self.dring) >= 100:
            self.p90 = float(np.percentile(self.dring, 90))
            if self.p90 > 5: self.active = True; self.low = 0
            elif self.p90 < 4:
                self.low += 1
                if self.low >= 20: self.active = False   # ~10 s of sound with no mic difference
        self.near_a = False   # Poco F6: ch1 is always the mouth mic (7-9 dB louder on all 4 raw saves)
        X, Pn, Pf = (A, pa, pb) if self.near_a else (B, pb, pa)
        fr = 10 * np.log10(Pn[self.low].sum() / Pf[self.low].sum())
        self.pn = 0.3 * self.pn + 0.7 * Pn; self.pf = 0.3 * self.pf + 0.7 * Pf
        ild = 10 * np.log10(self.pn / self.pf)
        if fr <= 4:
            self.base += 0.02 * (ild - self.base)
        t = np.clip((ild - self.base - self.lo_db) / self.w_db, 0, 1)
        vf = np.clip((fr - 3) / 4, 0, 1)
        t[self.hi] = np.maximum(t[self.hi], 0.5 * vf)
        tg = self.floor_lin + (1 - self.floor_lin) * t if self.active else np.ones_like(t)
        self.g = np.where(tg > self.g, 0.5 * self.g + 0.5 * tg, 0.85 * self.g + 0.15 * tg)
        self.log.append((X.copy(), self.g.copy(), self.side if not self.near_a else 99, self.active, self.p90))
        return np.fft.irfft(X * self.g) * self.win

def run(a, b, sr=48000, focus=0.8):
    nf = NearField(sr, focus); N, H = nf.N, nf.H
    out = np.zeros(len(a) + N)
    for s in range(0, len(a) - N, H):
        out[s:s + N] += nf.frame(a[s:s + N], b[s:s + N])
    return out[:len(a)], nf
