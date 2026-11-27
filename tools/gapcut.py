"""Pure-mode background cut: turns the sound down ONLY between your words. Mirror of GapCut.kt.
Your voice is detected by the two mics (it is 7-12 dB louder in the mouth mic; room/PC sound is not),
the audio is delayed 10 ms so the cut is already open when a word starts, and it stays open 300 ms
after you stop so word endings and breaths are never clipped."""
import numpy as np
import sys; sys.path.insert(0, '/home/claude/radio')
from radio import Bq, coef

def run(a, b, sr, range_db=10.0, trace=False):
    hp_a, lp_a, hp_b, lp_b = Bq('hp', 100, sr), Bq('lp', 4000, sr), Bq('hp', 100, sr), Bq('lp', 4000, sr)
    att, rel = coef(0.002, sr), coef(0.05, sr)
    ea = eb = 1e-6
    blk = int(0.05 * sr); ring = []; bsum = 0.0; bcnt = 0; floor = -60.0
    look = int(0.010 * sr); dl = np.zeros(look)
    hold_n = int(0.30 * sr); hold = 0
    g = 1.0; open_c = coef(0.001, sr); close_c = coef(0.20, sr)
    floor_lin = 10 ** (-range_db / 20)
    y = np.empty_like(b); gs = np.empty_like(b)
    for i in range(len(b)):
        xa = lp_a(hp_a(a[i])); xb = lp_b(hp_b(b[i]))
        va, vb = abs(xa), abs(xb)
        ea = att * ea + (1 - att) * va if va > ea else rel * ea + (1 - rel) * va
        eb = att * eb + (1 - att) * vb if vb > eb else rel * eb + (1 - rel) * vb
        db_b = 20 * np.log10(eb + 1e-9); ild = db_b - 20 * np.log10(ea + 1e-9)
        bsum += db_b; bcnt += 1
        if bcnt == blk:
            ring.append(bsum / bcnt); ring = ring[-40:]; floor = min(ring); bsum = 0.0; bcnt = 0
        talking = ild > 4.5 and db_b > floor + 4
        if talking: hold = hold_n
        elif hold > 0: hold -= 1
        target = 1.0 if hold > 0 else floor_lin
        c = open_c if target > g else close_c
        g = c * g + (1 - c) * target
        out = dl[i % look]; dl[i % look] = b[i]          # 10 ms lookahead delay
        y[i] = out * g; gs[i] = g
    return (y, gs) if trace else y
