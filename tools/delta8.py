import sys, json
import numpy as np
from scipy.io import wavfile
from scipy.signal import lfilter
from biquad import biquad
sr, x = wavfile.read(sys.argv[1]); y = x.astype(float)
old = [("peak", 70, 28, 1.8), ("peak", 125, -9, 1.4), ("peak", 500, 3, 1.4), ("peak", 1150, -9, 1.4), ("peak", 2600, 7, 0.9), ("peak", 6500, -9, 1.4)]
new = json.loads(sys.argv[3])
for k, f, g, q in old:
    b, a = biquad(k, f, sr, -g, q); y = lfilter(b, a, y)
for k, f, g, q in new:
    b, a = biquad(k, f, sr, g, q if q else 0.707); y = lfilter(b, a, y)
wavfile.write(sys.argv[2], sr, y.astype(np.float32))
