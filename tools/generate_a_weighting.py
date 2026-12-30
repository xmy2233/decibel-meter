"""Derive IEC 61672-1 A-weighting biquad coefficients for 48 kHz.

Reference magnitude (IEC 61672-1 / ANSI S1.42):
  R_A(f) = f4^2 f^4 / [ (f^2+f1^2) sqrt((f^2+f2^2)(f^2+f3^2)) (f^2+f4^2) ]
  f1=20.598997, f2=107.65265, f3=737.86223, f4=12194.217 Hz, normalised at 1 kHz.
"""
import cmath
import math

FS = 48000.0
F1, F2, F3, F4 = 20.598997, 107.65265, 737.86223, 12194.217


def bilinear(b, a, fs):
    b0, b1, b2 = [x / a[0] for x in b]
    a0, a1, a2 = 1.0, a[1] / a[0], a[2] / a[0]
    c = 2.0 * fs
    nb = [b0 * c * c + b1 * c + b2, -2 * b0 * c * c + 2 * b2, b0 * c * c - b1 * c + b2]
    da = [c * c + a1 * c + a2, -2 * c * c + 2 * a2, c * c - a1 * c + a2]
    return ([x / da[0] for x in nb], [x / da[0] for x in da])


def build(fs):
    w1, w2, w3, w4 = (2 * math.pi * f for f in (F1, F2, F3, F4))
    secs = [
        bilinear([1, 0, 0], [1, 2 * w1, w1 * w1], fs),
        bilinear([1, 0, 0], [1, w2 + w3, w2 * w3], fs),
        bilinear([0, 0, w4 * w4], [1, 2 * w4, w4 * w4], fs),
    ]
    gain = 10 ** (-response(secs, 1.0, 1000.0, fs) / 20)
    return secs, gain


def response(secs, gain, freq, fs):
    z = cmath.exp(-2j * math.pi * freq / fs)
    h = gain
    for b, a in secs:
        h *= (b[0] + b[1] * z + b[2] * z * z) / (a[0] + a[1] * z + a[2] * z * z)
    return 20 * math.log10(abs(h))


def reference(f):
    g = lambda x: (F4 * F4 * x ** 4) / ((x * x + F1 * F1)
            * math.sqrt((x * x + F2 * F2) * (x * x + F3 * F3)) * (x * x + F4 * F4))
    return 20 * math.log10(g(f) / g(1000.0))


secs, gain = build(FS)
print(f"gain = {gain:.12f}")
errs = []
for f in [20, 31.5, 63, 100, 125, 200, 400, 500, 1000, 2000, 4000, 6300, 8000, 10000, 12500, 16000, 20000]:
    got = response(secs, gain, f, FS)
    err = got - reference(f)
    errs.append(abs(err))
    print(f"  {f:7.1f} Hz  ref={reference(f):+7.2f} dB  got={got:+7.2f} dB  err={err:+.2f}")
print(f"max abs err = {max(errs):.2f} dB")
for i, (b, a) in enumerate(secs):
    print(f"  sec{i+1}: b=[{b[0]:+.12f}, {b[1]:+.12f}, {b[2]:+.12f}] a=[{a[0]:+.12f}, {a[1]:+.12f}, {a[2]:+.12f}]")
