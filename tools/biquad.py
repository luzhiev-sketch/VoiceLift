import numpy as np


def biquad(kind, f, sr, gain_db=0.0, q=0.707):
    w = 2 * np.pi * f / sr
    cs, sn = np.cos(w), np.sin(w)
    if kind == "hp":
        al = sn / (2 * q)
        b = [(1 + cs) / 2, -(1 + cs), (1 + cs) / 2]
        a = [1 + al, -2 * cs, 1 - al]
    elif kind == "lp":
        al = sn / (2 * q)
        b = [(1 - cs) / 2, 1 - cs, (1 - cs) / 2]
        a = [1 + al, -2 * cs, 1 - al]
    elif kind == "peak":
        A = 10 ** (gain_db / 40)
        al = sn / (2 * q)
        b = [1 + al * A, -2 * cs, 1 - al * A]
        a = [1 + al / A, -2 * cs, 1 - al / A]
    elif kind in ("low", "high"):
        A = 10 ** (gain_db / 40)
        sq = 2 * np.sqrt(A) * (sn / 2 * np.sqrt(2))
        if kind == "low":
            b = [A * ((A + 1) - (A - 1) * cs + sq), 2 * A * ((A - 1) - (A + 1) * cs), A * ((A + 1) - (A - 1) * cs - sq)]
            a = [(A + 1) + (A - 1) * cs + sq, -2 * ((A - 1) + (A + 1) * cs), (A + 1) + (A - 1) * cs - sq]
        else:
            b = [A * ((A + 1) + (A - 1) * cs + sq), -2 * A * ((A - 1) + (A + 1) * cs), A * ((A + 1) + (A - 1) * cs - sq)]
            a = [(A + 1) - (A - 1) * cs + sq, 2 * ((A - 1) - (A + 1) * cs), (A + 1) - (A - 1) * cs - sq]
    b = np.array(b) / a[0]
    a = np.array(a) / a[0]
    return b, a
