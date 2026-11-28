import numpy as np, sys
from scipy.io import wavfile
from scipy.signal import lfilter, butter
sys.path.insert(0,'/home/claude/echo'); sys.path.insert(0,'/home/claude/voicelift/tools')
import gapcut as G
ge = G
class old:
    run = staticmethod(lambda *a, **k: G.run(*a, echo=False, **k))
def load(f):
    sr,a=wavfile.read(f); return sr, a.astype(np.float64)/32768
sr, her = load('/home/claude/analysis/xiaomi.wav')
if her.ndim>1: her=her.mean(1)
bb,aa=butter(2,[300/(sr/2),4000/(sr/2)],'band'); her=lfilter(bb,aa,her)
def db(p,q): return 10*np.log10(p/q)
look=int(0.01*sr)
for f in ['/home/claude/analysis/raw19/a_1534.wav','/home/claude/analysis/raw19/b_1618.wav','/home/claude/analysis/in12/raw.wav','/home/claude/analysis/raw/r1.wav']:
    _, x = load(f); a, b = x[:,0].copy(), x[:,1].copy(); n=len(a)
    _, g0 = old.run(a, b, sr, trace=True)
    him = g0 > 0.5                      # his words + 300 ms hold
    # no echo: what changes?
    _, g1n, e1n = ge.run(a, b, sr, trace=True)
    gap = ~him
    vin = np.r_[np.zeros(look), b[:-look]]
    print(f.split('/')[-1], f"(he talks {him.mean()*100:.0f}%)  no echo: his words kept {db(np.sum((vin*g1n)[him]**2), np.sum((vin*g0)[him]**2)):+.2f} dB, background between words {db(np.sum((vin*g1n)[gap]**2), np.sum((vin*g0)[gap]**2)):+.2f} dB, extra cut >3 dB {np.mean(e1n<0.7)*100:.1f}% of time")
    h = np.zeros(n); seg = her[int(1*sr):int(1*sr)+n]; h[:len(seg)] = seg
    # turn-taking: she talks only while he doesn't (with 0.2 s margins)
    m = np.convolve((~him).astype(float), np.ones(int(0.2*sr))/int(0.2*sr), 'same') > 0.999
    h *= m
    pk = lambda z: np.sqrt(np.mean(z[np.abs(z) > np.percentile(np.abs(z), 95)]**2))
    for loud in [0.3, 1.0]:
        for ild_db in [12, 6]:
            hh = h * pk(b) / (pk(h)+1e-12) * loud
            d = int(0.0004*sr)
            ea_ = hh; eb_ = np.r_[np.zeros(d), hh[:-d]] * 10**(-ild_db/20)
            A, B = a+ea_, b+eb_
            _, gA = old.run(A, B, sr, trace=True); _, gB, eB = ge.run(A, B, sr, trace=True)
            ein = np.r_[np.zeros(look), eb_[:-look]]
            print(f"   her echo (top mic +{ild_db} dB, loudness x{loud}): reaches her now {db(np.sum((ein*gA)**2), np.sum(ein**2)):.1f} dB, new {db(np.sum((ein*gB)**2), np.sum(ein**2)):.1f} dB; his words now {db(np.sum((vin*gA)[him]**2), np.sum((vin*g0)[him]**2)):+.2f} new {db(np.sum((vin*gB)[him]**2), np.sum((vin*g0)[him]**2)):+.2f} dB")
