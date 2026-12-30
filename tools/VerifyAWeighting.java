package com.redmi.decibelmeter;

/** Time-domain verification of the runtime-generated A-weighting filter. */
public class VerifyAWeighting {
    private static double measure(AWeighting f, int fs, double freq, double ampRms) {
        f.reset();
        double sumSq = 0.0;
        int skip = fs / 5, total = fs * 2;
        for (int n = 0; n < total; n++) {
            double x = ampRms * Math.sqrt(2.0) * Math.sin(2.0 * Math.PI * freq * n / fs);
            double y = f.process(x);
            if (n >= skip) sumSq += y * y;
        }
        return 20.0 * Math.log10(Math.sqrt(sumSq / (total - skip)) / ampRms);
    }

    public static void main(String[] args) {
        double[] freqs = {20, 31.5, 63, 100, 125, 200, 500, 1000, 2000, 4000, 8000, 10000};
        double[] refs = {-50.39, -39.52, -26.22, -19.14, -16.19, -10.85, -3.25, 0.0, 1.20, 0.96, -1.15, -2.49};
        for (int fs : new int[]{48000, 44100, 16000}) {
            AWeighting f = new AWeighting(fs);
            double maxErr = 0;
            for (int i = 0; i < freqs.length; i++) {
                if (freqs[i] > fs / 2.2) continue;
                double got = measure(f, fs, freqs[i], 0.01);
                maxErr = Math.max(maxErr, Math.abs(got - refs[i]));
            }
            double ampRms = Math.pow(10, -26.0 / 20.0);
            double spl = 20 * Math.log10(ampRms) + measure(f, fs, 1000.0, ampRms) + 120.0;
            System.out.printf("fs=%5d  maxErr(<=10kHz)=%.3f dB  94dB calibration point=%.2f dB SPL%n",
                    fs, maxErr, spl);
            if (maxErr > 2.0 || Math.abs(spl - 94.0) > 0.1) {
                throw new AssertionError("A-weighting verification failed at fs=" + fs);
            }
        }
    }
}
