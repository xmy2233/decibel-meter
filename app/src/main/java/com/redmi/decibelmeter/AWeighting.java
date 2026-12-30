package com.redmi.decibelmeter;

/**
 * IEC 61672-1 A-weighting digital filter; coefficients are derived at runtime
 * for the actual AudioRecord sample rate (48 kHz preferred, 44.1k / 16k fallback).
 *
 * Analog magnitude (IEC 61672-1 / ANSI S1.42):
 *   R_A(f) = f4^2 f^4 / [ (f^2+f1^2) sqrt((f^2+f2^2)(f^2+f3^2)) (f^2+f4^2) ]
 *   f1=20.598997, f2=107.65265, f3=737.86223, f4=12194.217 Hz
 * realised as three cascaded biquads via bilinear transform, normalised to
 * exactly 0 dB at 1 kHz.
 */
final class AWeighting {
    private static final double F1 = 20.598997;
    private static final double F2 = 107.65265;
    private static final double F3 = 737.86223;
    private static final double F4 = 12194.217;
    private static final double TWO_PI = 2.0 * Math.PI;

    private final double[][] b = new double[3][3];
    private final double[][] a = new double[3][3];
    private final double[] x1 = new double[3];
    private final double[] x2 = new double[3];
    private final double[] y1 = new double[3];
    private final double[] y2 = new double[3];
    private double gain = 1.0;

    AWeighting(int sampleRate) {
        configure(sampleRate);
    }

    void configure(int fs) {
        double w1 = TWO_PI * F1, w2 = TWO_PI * F2, w3 = TWO_PI * F3, w4 = TWO_PI * F4;
        double[][] s1 = bilinear(new double[]{1, 0, 0}, new double[]{1, 2 * w1, w1 * w1}, fs);
        double[][] s2 = bilinear(new double[]{1, 0, 0}, new double[]{1, w2 + w3, w2 * w3}, fs);
        double[][] s3 = bilinear(new double[]{0, 0, w4 * w4}, new double[]{1, 2 * w4, w4 * w4}, fs);
        b[0] = s1[0]; a[0] = s1[1];
        b[1] = s2[0]; a[1] = s2[1];
        b[2] = s3[0]; a[2] = s3[1];
        double raw1k = magnitude(1.0, 1000.0, fs);
        gain = raw1k > 0 ? 1.0 / raw1k : 1.0;
        reset();
    }

    private static double[][] bilinear(double[] b, double[] a, double fs) {
        double b0 = b[0] / a[0], b1 = b[1] / a[0], b2 = b[2] / a[0];
        double a1 = a[1] / a[0], a2 = a[2] / a[0];
        double c = 2.0 * fs;
        double d0 = c * c + a1 * c + a2;
        double[] nb = {
                (b0 * c * c + b1 * c + b2) / d0,
                (-2 * b0 * c * c + 2 * b2) / d0,
                (b0 * c * c - b1 * c + b2) / d0
        };
        double[] da = {1.0, (-2 * c * c + 2 * a2) / d0, (c * c - a1 * c + a2) / d0};
        return new double[][]{nb, da};
    }

    private double magnitude(double g, double freq, double fs) {
        double w = TWO_PI * freq / fs;
        double c1 = Math.cos(w), s1 = -Math.sin(w);
        double c2 = Math.cos(2 * w), s2 = -Math.sin(2 * w);
        double numRe = g, numIm = 0.0;
        for (int i = 0; i < 3; i++) {
            double nr = b[i][0] + b[i][1] * c1 + b[i][2] * c2;
            double ni = b[i][1] * s1 + b[i][2] * s2;
            double dr = a[i][0] + a[i][1] * c1 + a[i][2] * c2;
            double di = a[i][1] * s1 + a[i][2] * s2;
            double nre = numRe * nr - numIm * ni;
            double nim = numRe * ni + numIm * nr;
            double dre = dr, dim = di; // denominator already normalised to 1 + ...
            double d2 = dre * dre + dim * dim;
            numRe = (nre * dre + nim * dim) / d2;
            numIm = (nim * dre - nre * dim) / d2;
        }
        return Math.hypot(numRe, numIm);
    }

    void reset() {
        for (int i = 0; i < 3; i++) {
            x1[i] = x2[i] = y1[i] = y2[i] = 0.0;
        }
    }

    double process(double in) {
        double v = in;
        for (int i = 0; i < 3; i++) {
            double out = b[i][0] * v + b[i][1] * x1[i] + b[i][2] * x2[i]
                    - a[i][1] * y1[i] - a[i][2] * y2[i];
            x2[i] = x1[i];
            x1[i] = v;
            y2[i] = y1[i];
            y1[i] = out;
            v = out;
        }
        return v * gain;
    }
}
