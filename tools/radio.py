"""Radio mode (mirror of Dsp.kt radio stage): harmonic depth, de-esser, voice-only parallel
compression, peak limiter. Input: chain output (float, ~-20 dBFS voice). r in 0..1."""
import sys, numpy as np
sys.path.insert(0, '/home/claude/voicelift/tools')
from biquad import biquad as _bq

def biquad(kind, f, sr, g=0.0, q=0.707):
    if kind == 'bp':
        w = 2 * np.pi * f / sr; cs, sn = np.cos(w), np.sin(w); al = sn / (2 * q)
        b = np.array([al, 0.0, -al]); a = np.array([1 + al, -2 * cs, 1 - al]); return b / a[0], a / a[0]
    return _bq(kind, f, sr, g, q)

def coef(t, sr): return np.exp(-1.0 / (t * sr))

class Bq:
    def __init__(self, kind, f, sr, g=0.0, q=0.707):
        self.b, self.a = biquad(kind, f, sr, g, q); self.z1 = self.z2 = 0.0
    def __call__(self, x):
        b, a = self.b, self.a
        y = b[0] * x + self.z1
        self.z1 = b[1] * x - a[1] * y + self.z2
        self.z2 = b[2] * x - a[2] * y
        return y

def process(x, sr, r=0.6, voice_amt=None, hb_gain=3.0, ds_rel=14.0, pc_rel=24.0, pc_ratio=8.0, pc_mix=1.5, chest_db=4.0, air_db=3.3,
            lim=0.89, drive_db=0.0, trace=False):
    if r <= 0: return x.copy()
    n = len(x); y = np.empty(n)
    lo1, lo2, lo0 = Bq('lp', 120, sr), Bq('lp', 120, sr), Bq('hp', 40, sr)
    h1, h2, h3 = Bq('hp', 120, sr), Bq('hp', 120, sr), Bq('lp', 450, sr)
    sib = Bq('bp', 7000, sr, 0, 0.9)
    chest = Bq('low', 150, sr, chest_db * r)
    airq = Bq('high', 9000, sr, air_db * r)
    la, lr = coef(0.005, sr), coef(0.05, sr)
    rms_c = coef(0.010, sr); hf_c = coef(0.005, sr); ref_c = coef(1.5, sr)
    lmr = coef(0.05, sr)
    le = pe = 0.0; ms = hfms = 1e-8; ref = -25.0
    slope = 1 - 1 / pc_ratio
    ds_range = 4 + 6 * r
    red = np.zeros(n); hbs = np.zeros(n); los = np.zeros(n)
    for i in range(n):
        v = x[i]
        va = 1.0 if voice_amt is None else voice_amt[i]
        # level of your voice right now and on average (so everything is relative to you)
        ms = rms_c * ms + (1 - rms_c) * v * v
        edb = 10 * np.log10(ms + 1e-12)
        if va > 0.5: ref = ref_c * ref + (1 - ref_c) * edb
        # 0) broadcast tone: chest warmth always, top air only while you talk
        v = chest(v)
        va_air = airq(v); v = v + (va_air - v) * va
        # 1) harmonic depth: 2nd-4th harmonics of your 60-110 Hz base note
        lo = lo2(lo1(lo0(v)))
        al = abs(lo); le = la * le + (1 - la) * al if al > le else lr * le + (1 - lr) * al
        nn = max(-3.0, min(3.0, lo / (le + 1e-7)))
        h = (abs(nn) - 0.637) + 0.3 * (nn ** 3 - 0.75 * nn)
        hb = h3(h2(h1(h * le)))
        hbs[i] = hb; los[i] = lo
        v = v + hb_gain * r * hb * va   # only on your voice, never on room noise
        # 2) de-esser: loud 7 kHz bursts (s, t, sh) near your voice level; quiet breaths untouched
        s = sib(v)
        hfms = hf_c * hfms + (1 - hf_c) * s * s
        hdb = 10 * np.log10(hfms + 1e-12)
        over = hdb - (ref - ds_rel)
        cut = min(ds_range, over) if over > 0 else 0.0
        red[i] = cut
        v = v + s * (10 ** (-cut / 20) - 1)
        # 3) parallel compression, only while you talk: soft details come up, peaks keep moving
        thr = ref - pc_rel
        g = max(0.0, min(12.0, pc_rel * slope - ((edb - thr) * slope if edb > thr else 0.0)))  # upward only
        m = pc_mix * r * va
        v = (v + m * v * 10 ** (g / 20)) / (1 + m)
        # 4) a little more level into a peak limiter: radio loudness without clipping
        v *= 10 ** (drive_db * r / 20)
        ap = abs(v); pe = ap if ap > pe else lmr * pe + (1 - lmr) * ap
        if pe > lim: v *= lim / pe
        y[i] = v
    return (y, red, hbs, los) if trace else y

def voice_amount(x, sr):
    """Same idea as Dsp voiceAmt: 80 Hz-1 kHz envelope vs its 2 s floor."""
    from scipy.signal import butter, sosfilt
    side = sosfilt(butter(2, [80, 1000], btype='band', fs=sr, output='sos'), x)
    env = np.zeros_like(x); e = 0.0; at, rl = coef(0.002, sr), coef(0.03, sr)
    for i, v in enumerate(np.abs(side)):
        e = at * e + (1 - at) * v if v > e else rl * e + (1 - rl) * v; env[i] = e
    db = 20 * np.log10(env + 1e-9); blk = int(0.1 * sr); nb = len(db) // blk
    bm = db[:nb * blk].reshape(nb, blk).mean(1)
    fl = np.array([bm[max(0, k - 20):k + 1].min() for k in range(nb)]).repeat(blk)
    fl = np.concatenate([fl, np.full(len(db) - len(fl), fl[-1])])
    return np.clip((db - fl - 4) / 8, 0, 1)
