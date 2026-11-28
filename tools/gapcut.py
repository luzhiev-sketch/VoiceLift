"""Pure-mode background cut + earpiece echo cut. Mirror of GapCut.kt.
Turns the sound down ONLY between your words (your voice is 7-12 dB louder in the mouth mic).
Earpiece echo: her voice comes out at the top of the phone, next to the top mic (ch0), so it is
clearly louder there. Any sound clearly louder in the top mic while you're not talking gets an
extra cut. Your voice is always louder in the mouth mic, so it is never touched."""
import numpy as np, sys
sys.path.insert(0, '/home/claude/radio')
from radio import Bq, coef

def run(a, b, sr, range_db=10.0, echo=True, echo_ild=4.0, echo_db=30.0, echo_hold=0.25, over_floor=3.0, trace=False):
    hp_a, lp_a, hp_b, lp_b = Bq('hp', 100, sr), Bq('lp', 4000, sr), Bq('hp', 100, sr), Bq('lp', 4000, sr)
    att, rel = coef(0.002, sr), coef(0.05, sr)
    ea = eb = 1e-6
    blk = int(0.05 * sr); ring = []; bsum = 0.0; bcnt = 0; floor = -60.0
    look = int(0.010 * sr); dl = np.zeros(look)
    hold_n = int(0.30 * sr); hold = 0
    g = 1.0; open_c = coef(0.001, sr); close_c = coef(0.20, sr)
    floor_lin = 10 ** (-range_db / 20)
    f_amp = 10 ** ((-60 + over_floor) / 20)
    ge = 1.0; eh = 0; eh_n = int(echo_hold * sr); e_lin = 10 ** (-echo_db / 20)
    e_down = coef(0.010, sr); e_up = coef(0.08, sr); e_ild = 10 ** (echo_ild / 20); mouth_lin = 10 ** (2.0 / 20)
    y = np.empty_like(b); gs = np.empty_like(b); es = np.empty_like(b)
    for i in range(len(b)):
        xa = lp_a(hp_a(a[i])); xb = lp_b(hp_b(b[i]))
        va, vb = abs(xa), abs(xb)
        ea = att * ea + (1 - att) * va if va > ea else rel * ea + (1 - rel) * va
        eb = att * eb + (1 - att) * vb if vb > eb else rel * eb + (1 - rel) * vb
        db_b = 20 * np.log10(eb + 1e-9); ild = db_b - 20 * np.log10(ea + 1e-9)
        bsum += db_b; bcnt += 1
        if bcnt == blk:
            ring.append(bsum / bcnt); ring = ring[-40:]; floor = min(ring); bsum = 0.0; bcnt = 0
            f_amp = 10 ** ((floor + over_floor) / 20)
        talking = ild > 4.5 and db_b > floor + 4
        if talking: hold = hold_n
        elif hold > 0: hold -= 1
        target = 1.0 if hold > 0 else floor_lin
        c = open_c if target > g else close_c
        g = c * g + (1 - c) * target
        if echo:
            la, lb = ea + 1e-9, eb + 1e-9
            if lb > la * mouth_lin:            # mouth mic clearly louder: you, not her -> no echo cut
                eh = 0
            elif la > lb * e_ild and 20 * np.log10(la) > floor + 4:
                eh = eh_n
            elif eh > 0:
                eh -= 1
            # echo: bring it down to about the background level, never below -echo_db
            et = max(e_lin, min(1.0, f_amp / lb)) if eh > 0 else 1.0
            ce = e_down if et < ge else (open_c if talking else e_up)
            ge = ce * ge + (1 - ce) * et
        out = dl[i % look]; dl[i % look] = b[i]
        y[i] = out * g * ge; gs[i] = g * ge; es[i] = ge
    return (y, gs, es) if trace else y
