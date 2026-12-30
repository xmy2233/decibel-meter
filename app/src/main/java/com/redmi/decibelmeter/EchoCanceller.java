package com.redmi.decibelmeter;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * Software acoustic echo cancellation using the phone's own playback audio as
 * a reference signal.
 *
 * Android's AcousticEchoCanceler only sees the telephony RX path, so it cannot
 * remove music/video/game audio played through the speakers. This class captures
 * media playback via MediaProjection (API 29+) and runs a decimated NLMS
 * adaptive filter to subtract the echo from the microphone stream.
 */
@TargetApi(Build.VERSION_CODES.Q)
final class EchoCanceller {
    private static final String TAG = "DecibelMeter";
    private static final int RATE = 48000;
    private static final int DECIM = 3;                 // 48 kHz -> 16 kHz
    private static final int RATE16 = 16000;
    private static final int TAPS = 1024;               // 64 ms filter @16 kHz
    private static final int BLOCK16 = 256;             // 16 ms adaptive block
    private static final int RING_SIZE = RATE * 2;      // 2 s reference history
    private static final int MAX_DELAY16 = 1600;        // 100 ms delay search

    private final Context context;
    private final short[] ring = new short[RING_SIZE];
    private volatile int writePos;

    private MediaProjection projection;
    private AudioRecord reference;
    private Thread refThread;
    private volatile boolean running;

    private final float[] w = new float[TAPS];
    private final float[] refHist = new float[TAPS];
    private final float[] mic16 = new float[BLOCK16];
    private final float[] ref16 = new float[BLOCK16];
    private final float[] echo16 = new float[BLOCK16];
    private int blockFill;
    private int blockCount;
    private int delay16 = 240; // initial 15 ms; refined by cross-correlation
    private long lastAlignMs;

    EchoCanceller(Context context) {
        this.context = context.getApplicationContext();
    }

    boolean isActive() {
        return running && reference != null;
    }

    void start(MediaProjection projection) {
        stop();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || projection == null) return;
        try {
            AudioPlaybackCaptureConfiguration cap = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            reference = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(Math.max(minBuf, 8192))
                    .setAudioPlaybackCaptureConfig(cap)
                    .build();
            if (reference.getState() != AudioRecord.STATE_INITIALIZED) {
                reference.release();
                reference = null;
                Log.w(TAG, "playback capture uninitialized");
                return;
            }
            this.projection = projection;
            reference.startRecording();
            running = true;
            writePos = 0;
            blockFill = 0;
            blockCount = 0;
            lastAlignMs = 0;
            refThread = new Thread(this::readReference, "decibel-ref");
            refThread.start();
            Log.w(TAG, "software AEC active (playback capture 48k)");
        } catch (RuntimeException e) {
            Log.w(TAG, "playback capture failed: " + e);
            stop();
        }
    }

    private void readReference() {
        short[] buf = new short[1024];
        while (running) {
            int n = reference.read(buf, 0, buf.length);
            if (n <= 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) break;
                android.os.SystemClock.sleep(5);
                continue;
            }
            int pos = writePos;
            for (int i = 0; i < n; i++) {
                ring[pos] = buf[i];
                pos = (pos + 1) % RING_SIZE;
            }
            writePos = pos;
        }
        running = false;
    }

    /** Subtracts estimated speaker echo from mic48 in place. */
    void process(float[] mic48, int n) {
        if (!isActive() || n <= 0) return;
        int pos = 0;
        while (pos < n) {
            // Decimate 3:1 directly into 16 kHz blocks.
            int take = Math.min(BLOCK16 - blockFill, (n - pos) / DECIM);
            if (take <= 0) break;
            for (int j = 0; j < take; j++) {
                int base = pos + j * DECIM;
                mic16[blockFill + j] = (mic48[base] + mic48[base + 1] + mic48[base + 2]) / 3f;
            }
            blockFill += take;
            pos += take * DECIM;
            if (blockFill == BLOCK16) {
                int consumed = pos;
                int start48 = writePos - delay16 * DECIM - consumed - BLOCK16 * DECIM;
                readReferenceDelayed(start48, ref16, BLOCK16, 0);
                alignDelay();
                // Update filter weights every 4th block (64 ms); echo is estimated
                // every block with the current weights. Cuts NLMS CPU noticeably.
                adapt((blockCount++ & 3) == 0); // fills echo16[]
                applyEcho(mic48, n, consumed);
                blockFill = 0;
            }
        }
    }

    private void readReferenceDelayed(int start48, float[] out, int count, int offset) {
        int idx = ((start48 % RING_SIZE) + RING_SIZE) % RING_SIZE;
        for (int j = 0; j < count; j++) {
            float sum = 0f;
            for (int k = 0; k < DECIM; k++) {
                sum += ring[(idx + k) % RING_SIZE];
            }
            out[offset + j] = sum / (DECIM * 32768.0f);
            idx = (idx + DECIM) % RING_SIZE;
        }
    }

    /** Cross-correlate mic vs reference to track acoustic path delay. */
    private void alignDelay() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAlignMs < 500L) return;
        lastAlignMs = now;
        float best = -1f;
        int bestDelay = delay16;
        for (int d = 16; d <= MAX_DELAY16; d += 32) {
            int idx = ((writePos - d * DECIM - BLOCK16 * DECIM) % RING_SIZE + RING_SIZE) % RING_SIZE;
            float corr = 0f;
            for (int i = 0; i < BLOCK16; i += 4) {
                float r = (ring[idx] + ring[(idx + 1) % RING_SIZE] + ring[(idx + 2) % RING_SIZE])
                        / (3f * 32768.0f);
                corr += mic16[i] * r;
                idx = (idx + 12) % RING_SIZE;
            }
            if (corr > best) {
                best = corr;
                bestDelay = d;
            }
        }
        if (best > 0.0005f) delay16 = bestDelay;
    }

    private void adapt(boolean updateWeights) {
        for (int i = 0; i < BLOCK16; i++) {
            float x = ref16[i];
            System.arraycopy(refHist, 0, refHist, 1, TAPS - 1);
            refHist[0] = x;
            float y = 0f;
            float norm = 1e-6f;
            for (int k = 0; k < TAPS; k++) {
                float h = refHist[k];
                y += w[k] * h;
                if (updateWeights) norm += h * h;
            }
            echo16[i] = y;
            if (updateWeights) {
                float e = mic16[i] - y;
                float step = 0.25f / norm;
                for (int k = 0; k < TAPS; k++) {
                    w[k] += step * e * refHist[k];
                    if (w[k] > 2f) w[k] = 2f;
                    else if (w[k] < -2f) w[k] = -2f;
                }
            }
        }
    }

    /** Interpolate 16 kHz echo estimate back to 48 kHz and subtract. */
    private void applyEcho(float[] mic48, int n, int consumed) {
        int from = Math.max(0, consumed - BLOCK16 * DECIM);
        int count = Math.min(n, consumed) - from;
        for (int i = from; i < from + count; i++) {
            float pos = (i - consumed) / (float) DECIM + BLOCK16;
            int m = (int) pos;
            if (m < 0) m = 0;
            if (m >= BLOCK16 - 1) m = BLOCK16 - 2;
            float frac = pos - m;
            float est = echo16[m] * (1f - frac) + echo16[m + 1] * frac;
            mic48[i] -= est;
        }
    }

    void stop() {
        running = false;
        Thread t = refThread;
        refThread = null;
        if (t != null) {
            try { t.join(400); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        if (reference != null) {
            try {
                if (reference.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) reference.stop();
            } catch (RuntimeException ignored) { }
            try { reference.release(); } catch (RuntimeException ignored) { }
            reference = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (RuntimeException ignored) { }
            projection = null;
        }
    }
}
