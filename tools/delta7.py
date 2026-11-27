"""Predict build-7 call result: undo build-6 EQ on call_on.wav, apply a candidate build-7 EQ."""
import sys, json
import numpy as np
from scipy.io import wavfile
from scipy.signal import lfilter
from biquad import biquad
sr, x = wavfile.read(sys.argv[1]); y = x.astype(float)
old = [("peak", 72, 14, 1.8), ("peak", 125, -4, 1.4), ("peak", 1250, -4, 1.4), ("high", 3000, -3, 0.707), ("peak", 6300, -3, 1.4)]
new = json.loads(sys.argv[3]); trim = float(sys.argv[4]) if len(sys.argv) > 4 else -3
for k, f, g, q in old:
    b, a = biquad(k, f, sr, -g, q); y = lfilter(b, a, y)
for k, f, g, q in new:
    b, a = biquad(k, f, sr, g, q); y = lfilter(b, a, y)
y *= 10 ** (trim / 20)
wavfile.write(sys.argv[2], sr, y.astype(np.float32))
