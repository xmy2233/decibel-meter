package com.redmi.decibelmeter;

import android.content.Context;
import android.os.Environment;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streams raw microphone PCM into standard 16-bit mono PCM WAV files.
 * Files live in the app's external private directory, visible to the user via
 * the in-app "录音文件" entry and via file managers without storage permission.
 */
final class WavRecorder {
    private static final int HEADER_BYTES = 44;
    private static final int FLUSH_THRESHOLD = 16384;
    private static final long MAX_DATA_BYTES = 1_900_000_000L; // stay below RIFF uint32

    private final File dir;
    private FileOutputStream fos;
    private BufferedOutputStream bos;
    private File currentFile;
    private long dataBytes;
    private int sampleRate;
    private long createdAtMs;
    private boolean closed = true;
    private static final Pattern NAME_TS = Pattern.compile("dB_(\\d{8})_(\\d{6})(?:_(\\d{3}))?");
    /** Wall-clock anchor points: {frameIndex, unixEpochMs}. Sampled every ~0.5 s. */
    private final java.util.ArrayList<long[]> stamps = new java.util.ArrayList<>();
    private long lastStampFrame;
    private long stampIntervalFrames;

    WavRecorder(Context context) {
        File base = context.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS);
        if (base == null) {
            File root = context.getExternalFilesDir(null);
            base = root != null ? new File(root, "recordings") : new File(context.getFilesDir(), "recordings");
        }
        dir = base;
    }

    static File getRecordingsDir(Context context) {
        File base = context.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS);
        if (base == null) {
            File root = context.getExternalFilesDir(null);
            base = root != null ? new File(root, "recordings") : new File(context.getFilesDir(), "recordings");
        }
        if (!base.exists()) {
            base.mkdirs();
        }
        return base;
    }

    synchronized String getCurrentPath() {
        return currentFile == null ? null : currentFile.getAbsolutePath();
    }

    synchronized boolean isRecording() {
        return !closed && currentFile != null;
    }

    synchronized void open(int rate) throws IOException {
        close();
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        sampleRate = rate;
        createdAtMs = System.currentTimeMillis();
        stamps.clear();
        stamps.add(new long[]{0L, createdAtMs});
        lastStampFrame = 0L;
        stampIntervalFrames = Math.max(1L, sampleRate / 2L);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.CHINA)
                .format(new Date(createdAtMs));
        File file = new File(dir, "dB_" + stamp + ".wav");
        int suffix = 1;
        while (file.exists()) {
            file = new File(dir, "dB_" + stamp + "_" + (suffix++) + ".wav");
        }
        fos = new FileOutputStream(file);
        bos = new BufferedOutputStream(fos, FLUSH_THRESHOLD * 2);
        bos.write(buildHeader(0));
        currentFile = file;
        dataBytes = 0;
        closed = false;
    }

    synchronized void writePcm16(short[] samples, int count) {
        if (closed || currentFile == null || count <= 0) return;
        try {
            int bytes = count * 2;
            if (dataBytes + bytes > MAX_DATA_BYTES) {
                close();
                open(sampleRate);
                if (closed) return;
            }
            byte[] out = new byte[bytes];
            for (int i = 0; i < count; i++) {
                out[i * 2] = (byte) (samples[i] & 0xFF);
                out[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xFF);
            }
            bos.write(out);
            dataBytes += bytes;
            noteTimestamp();
            if (dataBytes >= FLUSH_THRESHOLD) {
                bos.flush();
            }
        } catch (IOException e) {
            markFailed(e);
        }
    }
    // NOTE: writeFloat below has the identical tail; keep both in sync.

    private void noteTimestamp() {
        long frames = dataBytes / 2;
        if (frames - lastStampFrame >= stampIntervalFrames) {
            stamps.add(new long[]{frames, System.currentTimeMillis()});
            lastStampFrame = frames;
        }
    }

    synchronized void writeFloat(float[] samples, int count) {
        if (closed || currentFile == null || count <= 0) return;
        try {
            int bytes = count * 2;
            if (dataBytes + bytes > MAX_DATA_BYTES) {
                close();
                open(sampleRate);
                if (closed) return;
            }
            byte[] out = new byte[bytes];
            for (int i = 0; i < count; i++) {
                float v = samples[i];
                if (v > 1.0f) v = 1.0f;
                else if (v < -1.0f) v = -1.0f;
                int s = Math.round(v * 32767.0f);
                out[i * 2] = (byte) (s & 0xFF);
                out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
            }
            bos.write(out);
            dataBytes += bytes;
            noteTimestamp();
            if (dataBytes >= FLUSH_THRESHOLD) {
                bos.flush();
            }
        } catch (IOException e) {
            markFailed(e);
        }
    }

    private void markFailed(IOException e) {
        android.util.Log.w("DecibelMeter", "WAV write failed: " + e);
        close();
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (bos != null) {
                bos.flush();
                bos.close();
            }
        } catch (IOException ignored) { }
        try {
            if (fos != null) fos.close();
        } catch (IOException ignored) { }
        File finished = currentFile;
        long finishedBytes = dataBytes;
        long stampMs = createdAtMs;
        bos = null;
        fos = null;
        if (finished != null && finished.exists()) {
            byte[] info = buildInfoChunk(stampMs);
            byte[] tstm = buildTimestampChunk(sampleRate, stamps);
            int riffSize = 36 + (int) finishedBytes + info.length + tstm.length;
            try (RandomAccessFile raf = new RandomAccessFile(finished, "rw")) {
                raf.seek(4);
                raf.writeInt(LE(riffSize));
                raf.seek(40);
                raf.writeInt(LE((int) finishedBytes));
                // Trailing metadata chunks go after the data chunk so the PCM
                // offset stays at byte 44 and players that read `data` by its
                // declared size simply skip them; playback is unaffected.
                raf.seek(raf.length());
                raf.write(info);
                raf.write(tstm);
            } catch (IOException ignored) { }
        }
        currentFile = null;
        dataBytes = 0;
    }

    /**
     * Custom "tstm" chunk: wall-clock anchors for analysis.
     * Layout (little-endian):
     *   4  "tstm"
     *   4  chunkSize = 12 + 16 * entryCount
     *   4  version = 1
     *   4  sampleRate (Hz)
     *   4  entryCount
     *   entryCount * { uint64 frameIndex (PCM frame from data start), uint64 unixMs }
     */
    static byte[] buildTimestampChunk(int sampleRate, java.util.List<long[]> entries) {
        int n = entries == null ? 0 : entries.size();
        int size = 12 + 16 * n;
        ByteBuffer bb = ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("tstm".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(size);
        bb.putInt(1);
        bb.putInt(sampleRate);
        bb.putInt(n);
        for (int i = 0; i < n; i++) {
            long[] e = entries.get(i);
            bb.putLong(e[0]);
            bb.putLong(e[1]);
        }
        return bb.array();
    }

    /** RIFF LIST/INFO chunk carrying the recording wall-clock timestamp. */
    private static byte[] buildInfoChunk(long createdAtMs) {
        byte[] icrd = infoField("ICRD",
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(createdAtMs)));
        byte[] isft = infoField("ISFT", "DecibelMeter");
        int size = 4 + icrd.length + isft.length; // "INFO" + sub-chunks
        ByteBuffer bb = ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("LIST".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(size);
        bb.put("INFO".getBytes(StandardCharsets.US_ASCII));
        bb.put(icrd);
        bb.put(isft);
        return bb.array();
    }

    private static byte[] infoField(String id, String value) {
        byte[] raw = (value + '\0').getBytes(StandardCharsets.US_ASCII);
        int padded = (raw.length + 1) & ~1; // RIFF chunks are word aligned
        ByteBuffer bb = ByteBuffer.allocate(8 + padded).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(id.getBytes(StandardCharsets.US_ASCII));
        bb.putInt(padded);
        bb.put(raw);
        return bb.array();
    }

    /** Human-readable wall-clock time of a recording (from its filename, fallback mtime). */
    static String timestampLabel(File file) {
        if (file == null) return "--";
        Matcher m = NAME_TS.matcher(file.getName());
        if (m.find()) {
            try {
                Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA)
                        .parse(m.group(1) + "_" + m.group(2));
                if (d != null) {
                    return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(d);
                }
            } catch (java.text.ParseException ignored) { }
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date(file.lastModified()));
    }

    /** Reads WAV duration from the header; returns seconds, or -1 on failure. */
    static double durationSeconds(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.length() < HEADER_BYTES) return -1;
            byte[] header = new byte[HEADER_BYTES];
            raf.readFully(header);
            ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt(0) != 0x46464952 || bb.getInt(8) != 0x45564157) return -1; // RIFF / WAVE
            int rate = bb.getInt(24);
            int bits = bb.getShort(34) & 0xFFFF;
            int channels = bb.getShort(22) & 0xFFFF;
            long dataSize = Math.min(file.length() - HEADER_BYTES, bb.getInt(40) & 0xFFFFFFFFL);
            if (rate <= 0 || bits <= 0 || channels <= 0) return -1;
            return dataSize / (double) (rate * channels * (bits / 8));
        } catch (IOException e) {
            return -1;
        }
    }

    private byte[] buildHeader(int dataSize) {
        ByteBuffer bb = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x46464952);            // "RIFF"
        bb.putInt(4, 36 + dataSize);         // chunk size
        bb.putInt(8, 0x45564157);            // "WAVE"
        bb.putInt(12, 0x20746D66);           // "fmt "
        bb.putInt(16, 16);                   // PCM fmt chunk size
        bb.putShort(20, (short) 1);          // PCM
        bb.putShort(22, (short) 1);          // mono
        bb.putInt(24, sampleRate);
        bb.putInt(28, sampleRate * 2);       // byte rate
        bb.putShort(32, (short) 2);          // block align
        bb.putShort(34, (short) 16);         // bits per sample
        bb.putInt(36, 0x61746164);           // "data"
        bb.putInt(40, dataSize);
        return bb.array();
    }

    private static int LE(int v) {
        return Integer.reverseBytes(v);
    }
}
