package com.redmi.decibelmeter;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Continuous SPL estimation from the microphone.
 *
 * v1.0.2 fixes for HyperOS 4.0.6.0 / Android 17:
 *  - AudioRecord.Builder instead of the legacy constructor
 *  - no synchronous getRecordingState() check (async on some OEM ROMs)
 *  - sample-rate fallback 48k -> 44.1k -> 16k with runtime A-weighting coefficients
 *  - detailed per-candidate diagnostics surfaced to the user and logcat
 *  - AppOps microphone check for HyperOS-specific blocking
 *  - all prior v1.0.1 concurrency / lifecycle fixes retained
 */
final class AudioMeterEngine {
    private static final String TAG = "DecibelMeter";
    private static final int READ_FRAMES = 1024;
    private static final long EMIT_INTERVAL_MS = 50;
    private static final long SILENT_PROBE_MS = 1500L;
    private static final int[] SAMPLE_RATES = {48000, 44100, 16000};
    private static final String[] SOURCE_NAMES = {
            "UNPROCESSED", "VOICE_RECOGNITION", "MIC", "VOICE_COMMUNICATION"
    };

    interface Listener {
        void onSample(Snapshot s);
        void onError(String message);
        /** Recording (only) stopped while measurement keeps running. */
        default void onRecordingError(String message) { }
    }

    static final class Snapshot {
        double db;
        double dbFs;
        double peakDb;
        double maxDb;
        double minDb;
        double avgDb;
        double leqDb;
        boolean clipping;
        double offsetDb;
        String sourceLabel;
        boolean aWeighting;
        boolean fastResponse;
        double elapsedSec;
        boolean recording;
        String recordingPath;
    }

    private static final class Spec {
        final int source;
        final int encoding;
        final int sampleRate;
        final String label;
        Spec(int source, String sourceName, int encoding, int sampleRate) {
            this.source = source;
            this.encoding = encoding;
            this.sampleRate = sampleRate;
            this.label = sourceName + " · "
                    + (encoding == AudioFormat.ENCODING_PCM_FLOAT ? "FLOAT" : "PCM16")
                    + " · " + (sampleRate / 1000) + "k";
        }
    }

    private static final class Candidate {
        final AudioRecord record;
        final Spec spec;
        final AcousticEchoCanceler aec;
        final AutomaticGainControl agc;
        Candidate(AudioRecord record, Spec spec, AcousticEchoCanceler aec, AutomaticGainControl agc) {
            this.record = record;
            this.spec = spec;
            this.aec = aec;
            this.agc = agc;
        }
        String displayLabel() {
            return spec.label + (aec != null && aec.getEnabled() ? " · AEC" : "");
        }
    }

    private final Context context;
    private final Prefs prefs;
    private final AWeighting aWeighting;
    private final WavRecorder recorder;
    private final EchoCanceller echoCanceller;
    private final Object lifecycleLock = new Object();
    private final StringBuilder diagnostics = new StringBuilder();

    private volatile Listener listener;
    private volatile double offsetDb;
    private volatile boolean aWeightingEnabled;
    private volatile boolean fastResponse;
    private volatile boolean recordEnabled;
    private volatile boolean echoCancelEnabled;
    private volatile boolean running;
    private volatile boolean startPending;
    private volatile boolean weightResetRequested;
    private volatile boolean readyForCalibration;
    private volatile String sourceLabel = "—";
    private volatile double lastDbFs = -120.0;
    private volatile long generation;

    private AudioRecord record;
    private Thread worker;
    private volatile boolean floatInput;

    private volatile boolean resetRequested;
    private double smoothMs;
    private boolean smoothInit;
    private double maxDb = Double.NEGATIVE_INFINITY;
    private double minDb = Double.POSITIVE_INFINITY;
    private double sumDb;
    private long countDb;
    private double leqEnergySec;
    private double leqDurationSec;
    private double elapsedSec;
    private double peakHoldDb = Double.NEGATIVE_INFINITY;
    private long peakHoldUntilMs;
    private int clipHits;
    private long clipResetMs;
    private boolean clipping;
    private long lastEmitMs;

    AudioMeterEngine(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = new Prefs(this.context);
        this.aWeighting = new AWeighting(48000);
        this.recorder = new WavRecorder(this.context, this::notifyRecordingError);
        this.echoCanceller = new EchoCanceller(this.context);
        this.offsetDb = prefs.getOffset();
        this.aWeightingEnabled = prefs.isAWeighting();
        this.fastResponse = prefs.isFastResponse();
        this.recordEnabled = prefs.isRecordEnabled();
        this.echoCancelEnabled = prefs.isEchoCancelEnabled();
    }

    void setListener(Listener l) {
        listener = l;
    }

    void applyPreferences() {
        offsetDb = prefs.getOffset();
        aWeightingEnabled = prefs.isAWeighting();
        fastResponse = prefs.isFastResponse();
        recordEnabled = prefs.isRecordEnabled();
        echoCancelEnabled = prefs.isEchoCancelEnabled();
    }

    void setEchoCancelEnabled(boolean enabled) {
        echoCancelEnabled = enabled;
        prefs.setEchoCancelEnabled(enabled);
    }

    boolean isEchoCancelEnabled() {
        return echoCancelEnabled;
    }

    void setPlaybackProjection(MediaProjection projection) {
        if (!echoCancelEnabled || projection == null) return;
        echoCanceller.start(projection);
        appendDiagnostic("software AEC=" + echoCanceller.isActive());
    }

    boolean isSoftwareAecActive() {
        return echoCanceller.isActive();
    }

    void setRecordEnabled(boolean enabled) {
        recordEnabled = enabled;
        prefs.setRecordEnabled(enabled);
        if (!enabled) recorder.close();
    }

    boolean isRecordEnabled() {
        return recordEnabled;
    }

    String getRecordingPath() {
        return recorder.getCurrentPath();
    }

    void setAWeighting(boolean enabled) {
        aWeightingEnabled = enabled;
        prefs.setAWeighting(enabled);
        weightResetRequested = true;
        resetStats();
    }

    void setFastResponse(boolean fast) {
        fastResponse = fast;
        prefs.setFastResponse(fast);
    }

    double getOffsetDb() {
        return offsetDb;
    }

    String getSourceLabel() {
        return sourceLabel;
    }

    String getWeightingLabel() {
        return aWeightingEnabled ? "A" : "Z";
    }

    boolean isRunning() {
        return running;
    }

    boolean isStartPending() {
        return startPending;
    }

    String getDiagnostics() {
        synchronized (diagnostics) {
            return diagnostics.toString();
        }
    }

    void resetStats() {
        resetRequested = true;
    }

    boolean calibrate(double referenceDb) {
        if (!readyForCalibration) return false;
        double newOffset = referenceDb - lastDbFs;
        offsetDb = Math.max(60.0, Math.min(160.0, newOffset));
        prefs.setOffset((float) offsetDb);
        resetStats();
        return true;
    }

    void setOffsetDb(double v) {
        offsetDb = Math.max(60.0, Math.min(160.0, v));
        prefs.setOffset((float) offsetDb);
    }

    void resetCalibration() {
        prefs.resetCalibration();
        offsetDb = prefs.getOffset();
        resetStats();
    }

    private boolean isCurrent(long gen) {
        return generation == gen;
    }

    private Spec[] buildSpecs() {
        boolean unprocessedSupported = false;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            String prop = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED);
            unprocessedSupported = "true".equalsIgnoreCase(prop);
        }
        boolean floatSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N;
        // Explicit (sourceId, nameIndex) pairs to avoid any index/ID confusion.
        List<int[]> sources = new ArrayList<>();
        // VOICE_COMMUNICATION is the only source with a speaker reference path
        // for hardware AEC: it separates the phone's own playback from room audio.
        if (echoCancelEnabled) {
            sources.add(new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, 3});
        }
        if (unprocessedSupported) {
            sources.add(new int[]{MediaRecorder.AudioSource.UNPROCESSED, 0});
        }
        sources.add(new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, 1});
        sources.add(new int[]{MediaRecorder.AudioSource.MIC, 2});

        List<Spec> out = new ArrayList<>();
        for (int rate : SAMPLE_RATES) {
            for (int[] s : sources) {
                String name = SOURCE_NAMES[s[1]];
                if (floatSupported) {
                    out.add(new Spec(s[0], name, AudioFormat.ENCODING_PCM_FLOAT, rate));
                }
                out.add(new Spec(s[0], name, AudioFormat.ENCODING_PCM_16BIT, rate));
            }
        }
        return out.toArray(new Spec[0]);
    }

    private void appendDiagnostic(String text) {
        Log.w(TAG, text);
        synchronized (diagnostics) {
            if (diagnostics.length() > 1200) diagnostics.setLength(0);
            diagnostics.append(text).append('\n');
        }
    }

    private Candidate openSpec(Spec spec) {
        int bytesPerSample = spec.encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
        int minBuf = AudioRecord.getMinBufferSize(spec.sampleRate,
                AudioFormat.CHANNEL_IN_MONO, spec.encoding);
        if (minBuf <= 0) {
            appendDiagnostic(spec.label + " getMinBufferSize=" + minBuf);
            return null;
        }
        int bufBytes = Math.max(minBuf, (spec.sampleRate * 40 / 1000) * bytesPerSample * 2);
        AudioRecord rec = null;
        AcousticEchoCanceler aec = null;
        AutomaticGainControl agc = null;
        try {
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(spec.encoding)
                    .setSampleRate(spec.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            rec = new AudioRecord.Builder()
                    .setAudioSource(spec.source)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufBytes)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                appendDiagnostic(spec.label + " state=" + rec.getState());
                rec.release();
                return null;
            }
            // Do NOT synchronously require RECORDSTATE_RECORDING: some OEM ROMs
            // flip this flag asynchronously after startRecording() returns.
            rec.startRecording();
            if (echoCancelEnabled && spec.source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                int session = rec.getAudioSessionId();
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(session);
                        if (aec != null) aec.setEnabled(true);
                    }
                    // AGC would flatten real SPL changes; keep it off.
                    if (AutomaticGainControl.isAvailable()) {
                        agc = AutomaticGainControl.create(session);
                        if (agc != null) agc.setEnabled(false);
                    }
                    appendDiagnostic(spec.label + " AEC="
                            + (aec != null && aec.getEnabled())
                            + " AGC_off=" + (agc == null || !agc.getEnabled()));
                } catch (RuntimeException e) {
                    appendDiagnostic(spec.label + " AEC init failed: " + e);
                    if (aec != null) { try { aec.release(); } catch (RuntimeException ignored) { } aec = null; }
                    if (agc != null) { try { agc.release(); } catch (RuntimeException ignored) { } agc = null; }
                }
            }
            appendDiagnostic(spec.label + " OK (minBuf=" + minBuf + ", buf=" + bufBytes + ")");
            return new Candidate(rec, spec, aec, agc);
        } catch (RuntimeException e) {
            appendDiagnostic(spec.label + " " + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + " (minBuf=" + minBuf + ")");
            if (aec != null) { try { aec.release(); } catch (RuntimeException ignored) { } }
            if (agc != null) { try { agc.release(); } catch (RuntimeException ignored) { } }
            if (rec != null) {
                try { rec.release(); } catch (RuntimeException ignored) { }
            }
            return null;
        }
    }

    void start() throws AudioInitException {
        long gen;
        synchronized (lifecycleLock) {
            if (running || startPending) return;
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new AudioInitException("NO_PERMISSION");
            }
            gen = ++generation;
            startPending = true;
        }
        synchronized (diagnostics) { diagnostics.setLength(0); }
        try {
            AppOpsManager aom = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (aom != null) {
                int mode = aom.checkOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO,
                        Process.myUid(), context.getPackageName());
                appendDiagnostic("AppOps OP_RECORD_AUDIO=" + mode
                        + " (ALLOWED=" + AppOpsManager.MODE_ALLOWED + ")");
                if (mode == AppOpsManager.MODE_ERRORED) {
                    throw new AudioInitException("MIC_OP_DENIED", getDiagnostics());
                }
            }
            Spec[] specs = buildSpecs();
            Candidate first = null;
            for (Spec spec : specs) {
                if (!isCurrent(gen)) throw new AudioInitException("CANCELLED");
                first = openSpec(spec);
                if (first != null) break;
            }
            if (first == null) {
                throw new AudioInitException("INIT_FAILED", getDiagnostics());
            }
            synchronized (lifecycleLock) {
                if (!isCurrent(gen)) {
                    releaseQuietly(first);
                    throw new AudioInitException("CANCELLED");
                }
                final Candidate initial = first;
                record = initial.record;
                floatInput = initial.spec.encoding == AudioFormat.ENCODING_PCM_FLOAT;
                sourceLabel = initial.displayLabel();
                aWeighting.configure(initial.spec.sampleRate);
                if (recordEnabled) openRecorder(initial.spec.sampleRate);
                weightResetRequested = false;
                running = true;
                resetRequested = true;
                worker = new Thread(() -> captureThread(gen, initial, specs), "decibel-capture");
                worker.setPriority(Thread.NORM_PRIORITY + 1);
                worker.start();
            }
        } finally {
            synchronized (lifecycleLock) {
                if (isCurrent(gen)) startPending = false;
            }
        }
    }

    void stop() {
        Thread t;
        AudioRecord rec;
        synchronized (lifecycleLock) {
            generation++;
            running = false;
            startPending = false;
            t = worker;
            worker = null;
            rec = record;
            record = null;
        }
        if (t != null && t != Thread.currentThread()) {
            try { t.join(600); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        releaseQuietly(rec);
        echoCanceller.stop();
        recorder.close();
        sourceLabel = "—";
        readyForCalibration = false;
    }

    private void openRecorder(int rate) {
        try {
            recorder.open(rate);
            appendDiagnostic("WAV -> " + recorder.getCurrentPath());
        } catch (IOException e) {
            appendDiagnostic("WAV open failed: " + e);
            notifyRecordingError(e.getMessage() == null ? "无法创建录音文件" : e.getMessage());
        }
    }

    private void notifyRecordingError(String message) {
        Listener l = listener;
        if (l != null) l.onRecordingError(message);
    }

    private static void releaseQuietly(Candidate c) {
        if (c == null) return;
        if (c.aec != null) { try { c.aec.release(); } catch (RuntimeException ignored) { } }
        if (c.agc != null) { try { c.agc.release(); } catch (RuntimeException ignored) { } }
        releaseQuietly(c.record);
    }

    private static void releaseQuietly(AudioRecord rec) {
        if (rec == null) return;
        try {
            if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
        } catch (RuntimeException ignored) { }
        try { rec.release(); } catch (RuntimeException ignored) { }
    }

    private void clearStatsLocked() {
        smoothMs = 0.0;
        smoothInit = false;
        readyForCalibration = false;
        maxDb = Double.NEGATIVE_INFINITY;
        minDb = Double.POSITIVE_INFINITY;
        sumDb = 0.0;
        countDb = 0;
        leqEnergySec = 0.0;
        leqDurationSec = 0.0;
        elapsedSec = 0.0;
        peakHoldDb = Double.NEGATIVE_INFINITY;
        peakHoldUntilMs = 0L;
        clipHits = 0;
        clipping = false;
        clipResetMs = SystemClock.elapsedRealtime();
    }

    private void captureThread(long gen, Candidate first, Spec[] specs) {
        Candidate current = first;
        int specIndex = 0;
        boolean lastDead = false;
        while (isCurrent(gen) && current != null) {
            boolean deadStream = captureLoop(gen, current);
            lastDead = deadStream;
            if (!isCurrent(gen)) break;
            synchronized (lifecycleLock) {
                if (record == current.record) record = null;
            }
            releaseQuietly(current);
            if (!deadStream || specIndex + 1 >= specs.length) break;
            Candidate next = null;
            for (int i = specIndex + 1; i < specs.length; i++) {
                if (!isCurrent(gen)) break;
                next = openSpec(specs[i]);
                if (next != null) {
                    specIndex = i;
                    break;
                }
            }
            if (next == null) break;
            synchronized (lifecycleLock) {
                if (!isCurrent(gen)) {
                    releaseQuietly(next);
                    break;
                }
                record = next.record;
                floatInput = next.spec.encoding == AudioFormat.ENCODING_PCM_FLOAT;
                sourceLabel = next.displayLabel();
                aWeighting.configure(next.spec.sampleRate);
                recorder.close();
                if (recordEnabled) openRecorder(next.spec.sampleRate);
                resetRequested = true;
                current = next;
            }
        }
        if (isCurrent(gen)) {
            synchronized (lifecycleLock) {
                if (isCurrent(gen)) {
                    running = false;
                    generation++;
                }
            }
            notifyError(lastDead ? "MIC_SILENT" : "CAPTURE_STOPPED");
        }
    }

    private boolean captureLoop(long gen, Candidate candidate) {
        final AudioRecord rec = candidate.record;
        final boolean useFloat = candidate.spec.encoding == AudioFormat.ENCODING_PCM_FLOAT;
        final double sampleRate = candidate.spec.sampleRate;
        float[] floatBuf = useFloat ? new float[READ_FRAMES] : null;
        short[] shortBuf = useFloat ? null : new short[READ_FRAMES];
        float[] cleanBuf = new float[READ_FRAMES];

        long zeroStartMs = SystemClock.elapsedRealtime();
        long readErrors = 0;
        long totalFrames = 0;
        long tsCheckMs = 0;
        boolean tsLogged = false;
        AudioTimestamp hwTs = new AudioTimestamp();
        long wallBaseMs = System.currentTimeMillis();
        long nanoBase = System.nanoTime();
        if (candidate.spec.sampleRate < 32000) {
            appendDiagnostic(candidate.spec.label
                    + " low sample rate: A-weighting above ~6 kHz is approximate");
        }
        while (isCurrent(gen)) {
            int n = useFloat
                    ? rec.read(floatBuf, 0, READ_FRAMES, AudioRecord.READ_BLOCKING)
                    : rec.read(shortBuf, 0, READ_FRAMES);
            if (n <= 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                    appendDiagnostic(candidate.spec.label + " read error=" + n);
                    return false;
                }
                if (++readErrors == 100) {
                    appendDiagnostic(candidate.spec.label + " read returned 0/negative 100 times");
                }
                SystemClock.sleep(5);
                continue;
            }
            readErrors = 0;
            totalFrames += n;
            long tsNow = SystemClock.elapsedRealtime();
            if (tsNow - tsCheckMs >= 100L) {
                tsCheckMs = tsNow;
                try {
                    if (rec.getTimestamp(hwTs, AudioTimestamp.TIMEBASE_MONOTONIC)
                            == AudioRecord.SUCCESS) {
                        long f = hwTs.framePosition;
                        long wall = wallBaseMs + (hwTs.nanoTime - nanoBase) / 1_000_000L;
                        if (f >= 0 && f <= totalFrames + (long) (sampleRate * 2)
                                && f + (long) (sampleRate * 5) >= totalFrames) {
                            recorder.noteAnchor(f, wall);
                        }
                        if (!tsLogged) {
                            tsLogged = true;
                            appendDiagnostic(candidate.spec.label + " hw timestamps OK");
                        }
                    } else if (!tsLogged && totalFrames > sampleRate * 2) {
                        tsLogged = true;
                        appendDiagnostic(candidate.spec.label
                                + " hw timestamps unsupported, using write-time anchors");
                    }
                } catch (RuntimeException ignored) { }
            }
            boolean activeAec = echoCanceller.isActive();
            if (activeAec) {
                for (int i = 0; i < n; i++) {
                    cleanBuf[i] = useFloat ? floatBuf[i] : (shortBuf[i] / 32768.0f);
                }
                echoCanceller.process(cleanBuf, n);
            }
            if (recordEnabled) {
                if (activeAec) recorder.writeFloat(cleanBuf, n);
                else if (useFloat) recorder.writeFloat(floatBuf, n);
                else recorder.writePcm16(shortBuf, n);
            }
            if (weightResetRequested) {
                aWeighting.reset();
                weightResetRequested = false;
            }
            if (resetRequested) {
                clearStatsLocked();
                resetRequested = false;
                zeroStartMs = SystemClock.elapsedRealtime();
            }

            double sumSq = 0.0;
            double samplePeak = 0.0;
            int blockClips = 0;
            boolean allZero = true;
            for (int i = 0; i < n; i++) {
                double raw = activeAec ? cleanBuf[i]
                        : (useFloat ? floatBuf[i] : (shortBuf[i] / 32768.0));
                if (raw != 0.0) allZero = false;
                if (Math.abs(raw) >= 0.999) blockClips++;
                double v = aWeightingEnabled ? aWeighting.process(raw) : raw;
                sumSq += v * v;
                double a = Math.abs(v);
                if (a > samplePeak) samplePeak = a;
            }

            long now = SystemClock.elapsedRealtime();
            if (allZero) {
                if (now - zeroStartMs >= SILENT_PROBE_MS) {
                    appendDiagnostic(candidate.spec.label + " exact-zero stream for "
                            + SILENT_PROBE_MS + " ms");
                    return true;
                }
            } else {
                zeroStartMs = now;
            }

            double dt = n / sampleRate;
            double meanSq = sumSq / n;
            double tau = fastResponse ? 0.125 : 1.0;
            double alpha = 1.0 - Math.exp(-dt / tau);
            if (!smoothInit) {
                smoothMs = meanSq;
                smoothInit = true;
            } else {
                smoothMs = alpha * meanSq + (1.0 - alpha) * smoothMs;
            }

            double db = Math.max(0.0, 10.0 * Math.log10(Math.max(smoothMs, 1e-12)) + offsetDb);
            double dbFs = 10.0 * Math.log10(Math.max(smoothMs, 1e-12));
            double peakDb = Math.max(0.0, 20.0 * Math.log10(Math.max(samplePeak, 1e-6)) + offsetDb);

            elapsedSec += dt;
            if (elapsedSec > 0.3) {
                if (db > maxDb) maxDb = db;
                if (db < minDb) minDb = db;
                sumDb += db;
                countDb++;
                leqEnergySec += meanSq * dt;
                leqDurationSec += dt;
                if (elapsedSec >= 1.0) readyForCalibration = true;
            }

            if (peakDb >= peakHoldDb) {
                peakHoldDb = peakDb;
                peakHoldUntilMs = now + 1500L;
            } else if (now > peakHoldUntilMs) {
                peakHoldDb = Math.max(db, peakHoldDb - 12.0 * ((now - peakHoldUntilMs) / 1000.0));
            }

            if (now - clipResetMs > 1000L) {
                clipHits = 0;
                clipResetMs = now;
                clipping = false;
            }
            clipHits += blockClips;
            if (clipHits > 8) clipping = true;

            if (now - lastEmitMs >= EMIT_INTERVAL_MS) {
                lastEmitMs = now;
                Snapshot s = new Snapshot();
                s.db = db;
                s.dbFs = dbFs;
                lastDbFs = dbFs;
                s.peakDb = peakHoldDb;
                s.maxDb = countDb > 0 ? maxDb : db;
                s.minDb = countDb > 0 ? minDb : db;
                s.avgDb = countDb > 0 ? sumDb / countDb : db;
                s.leqDb = leqDurationSec > 0
                        ? Math.max(0.0, 10.0 * Math.log10(leqEnergySec / leqDurationSec) + offsetDb)
                        : db;
                s.clipping = clipping;
                s.offsetDb = offsetDb;
                s.sourceLabel = sourceLabel;
                s.aWeighting = aWeightingEnabled;
                s.fastResponse = fastResponse;
                s.elapsedSec = elapsedSec;
                s.recording = recorder.isRecording();
                s.recordingPath = recorder.getCurrentPath();
                Listener l = listener;
                if (l != null) l.onSample(s);
            }
        }
        return false;
    }

    private void notifyError(String msg) {
        Listener l = listener;
        if (l != null) l.onError(msg);
    }

    static final class AudioInitException extends Exception {
        final String reason;
        final String detail;
        AudioInitException(String reason) {
            this(reason, null);
        }
        AudioInitException(String reason, String detail) {
            super(reason);
            this.reason = reason;
            this.detail = detail;
        }
        String errorCode() {
            return detail == null ? reason : reason + "::" + detail;
        }
    }
}
