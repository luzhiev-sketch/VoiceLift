"""Streaming mirror of Gold.kt: less nasal + depth EQ, layers (downward multiband) + vowel sparkle,
peak limiter. voice[] = 0..1 talking amount (from GapCut in the app)."""
import numpy as np, sys
sys.path.insert(0, '/home/claude/radio')
from radio import Bq, coef

class OnePole:
    def __init__(self, fc, sr): self.a = np.exp(-2 * np.pi * fc / sr); self.z = 0.0
    def __call__(self, x): self.z = self.a * self.z + (1 - self.a) * x; return self.z

def process(x, sr, voice, nasal_db=5.0, depth_db=7.5, layers=0.5):
    nas, dep = Bq('peak', 1100, sr, -nasal_db, 1.2), Bq('peak', 80, sr, depth_db, 1.0)
    edges = [250, 2000, 6000]; lps = [Bq('lp', f, sr) for f in edges]
    ac, rc = coef(0.005, sr), coef(0.10, sr); tgt_c = coef(1.0, sr)
    env = [1e-12] * 4; tgt = [None] * 4
    hp3, hp45 = Bq('hp', 3000, sr), Bq('hp', 4500, sr)
    hfh, hfl, lfh, lfl = Bq('hp', 4000, sr), Bq('lp', 10000, sr), Bq('hp', 100, sr), Bq('lp', 1000, sr)
    shf, slf = OnePole(60, sr), OnePole(60, sr)
    lim_r = coef(0.05, sr); pe = 0.0; ceil = 0.89
    y = np.empty_like(x)
    for i in range(len(x)):
        v = dep(nas(x[i])); s = voice[i]
        if layers > 0:
            rest = v; out = 0.0
            for k in range(4):
                band = lps[k](rest) if k < 3 else rest
                if k < 3: rest = rest - band
                p = band * band; c = ac if p > env[k] else rc; env[k] = c * env[k] + (1 - c) * p
                edb = 10 * np.log10(env[k] + 1e-14)
                if s > 0.8: tgt[k] = edb if tgt[k] is None else tgt_c * tgt[k] + (1 - tgt_c) * edb
                g = 0.0
                if tgt[k] is not None:
                    g = max(-6.0 * layers, min(0.0, (tgt[k] - edb) * (1 - 1 / 3.0))) * s
                out += band * 10 ** (g / 20)
            v = out
            hr = shf(hfl(hfh(v)) ** 2); lr = slf(lfl(lfh(v)) ** 2)
            vowel = min(1.0, max(0.0, -10 * np.log10((hr + 1e-12) / (lr + 1e-12)) / 6))
            harm = hp45(abs(hp3(v)))
            v = v + 0.9 * layers * harm * s * vowel
        else:
            hp3(v)
        ap = abs(v); pe = ap if ap > pe else lim_r * pe + (1 - lim_r) * ap
        if pe > ceil: v *= ceil / pe
        y[i] = v
    return y
