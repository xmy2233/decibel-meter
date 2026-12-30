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
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streams raw microphone PCM into standard 16-bit mono PCM WAV files.
 * Files live in the app's external private directory, visible to the user via
 * the in-app "录音文件" entry and via file managers without storage permission.
 *
 * Crash safety: the header is re-patched with the current data length every
 * ~2 s while recording, and {@link #repairIfNeeded(File)} can finish an
 * interrupted file (header + LIST/INFO + synthetic tstm anchors from the
 * filename timestamp) when the process was killed mid-recording.
 */
final class WavRecorder {
    private static final int HEADER_BYTES = 44;
    private static final int FLUSH_THRESHOLD = 16384;
    private static final long MAX_DATA_BYTES = 1_900_000_000L; // stay below RIFF uint32
    private static final long HEADER_PATCH_INTERVAL_MS = 2000L;
    static final long MIN_FREE_BYTES = 32L * 1024 * 1024;

    interface Listener {
        void onRecordingError(String message);
    }

    /** File currently being written by this process; repair must never touch it. */
    private static volatile File ACTIVE_FILE;

    private final File dir;
    private final Listener listener;
    private FileOutputStream fos;
    private BufferedOutputStream bos;
    private File currentFile;
    private long dataBytes;
    private int sampleRate;
    private long createdAtMs;
    private long lastHeaderPatchMs;
    private boolean closed = true;
    private boolean hwAnchors;
    private long lastHwFrame = -1L;
    private static final Pattern NAME_TS = Pattern.compile("dB_(\\d{8})_(\\d{6})(?:_(\\d{3}))?");
    /** Wall-clock anchor points: {frameIndex, unixEpochMs}. Sampled every ~0.5 s. */
    private final ArrayList<long[]> stamps = new ArrayList<>();
    private long lastStampFrame;
    private long stampIntervalFrames;

    WavRecorder(Context context) {
        this(context, null);
    }

    WavRecorder(Context context, Listener listener) {
        this.listener = listener;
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
        long free = dir.getUsableSpace();
        if (free > 0 && free < MIN_FREE_BYTES) {
            throw new IOException("存储空间不足，仅剩 " + (free / (1024 * 1024)) + " MB，无法录音");
        }
        sampleRate = rate;
        createdAtMs = System.currentTimeMillis();
        lastHeaderPatchMs = createdAtMs;
        hwAnchors = false;
        lastHwFrame = -1L;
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
        ACTIVE_FILE = file;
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
            maybePatchHeader();
        } catch (IOException e) {
            markFailed(e);
        }
    }
    // NOTE: writeFloat below has the identical tail; keep both in sync.

    /** Fallback anchors from the block write-completion clock; disabled once hardware timestamps work. */
    private void noteTimestamp() {
        if (hwAnchors) return;
        long frames = dataBytes / 2;
        if (frames - lastStampFrame >= stampIntervalFrames) {
            stamps.add(new long[]{frames, System.currentTimeMillis()});
            lastStampFrame = frames;
        }
    }

    /**
     * Hardware-timed anchor: frame index in the current file mapped to wall-clock.
     * Fed from AudioRecord.getTimestamp() once per ~100 ms; stored at ~0.5 s cadence.
     */
    synchronized void noteAnchor(long frame, long unixMs) {
        if (closed || currentFile == null || frame < 0) return;
        if (frame <= lastStampFrame && hwAnchors) return;
        hwAnchors = true;
        if (frame <= lastHwFrame) return;
        lastHwFrame = frame;
        if (stamps.size() <= 1 || frame - lastStampFrame >= stampIntervalFrames) {
            stamps.add(new long[]{frame, unixMs});
            if (frame > lastStampFrame) lastStampFrame = frame;
        }
    }

    /** Keeps the WAV header consistent while recording so a crash loses at most ~2 s of length info. */
    private void maybePatchHeader() {
        long now = System.currentTimeMillis();
        if (now - lastHeaderPatchMs < HEADER_PATCH_INTERVAL_MS) return;
        lastHeaderPatchMs = now;
        if (currentFile == null) return;
        try (RandomAccessFile raf = new RandomAccessFile(currentFile, "rw")) {
            raf.seek(4);
            raf.writeInt(LE(36 + (int) dataBytes));
            raf.seek(40);
            raf.writeInt(LE((int) dataBytes));
        } catch (IOException ignored) { }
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
            maybePatchHeader();
        } catch (IOException e) {
            markFailed(e);
        }
    }

    private void markFailed(IOException e) {
        android.util.Log.w("DecibelMeter", "WAV write failed: " + e);
        close();
        Listener l = listener;
        if (l != null) {
            l.onRecordingError(e.getMessage() == null ? "写入失败" : e.getMessage());
        }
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
            long maxFrame = finishedBytes / 2;
            ArrayList<long[]> kept = new ArrayList<>();
            for (long[] e : stamps) {
                if (e[0] >= 0 && e[0] <= maxFrame) kept.add(e);
            }
            byte[] info = buildInfoChunk(stampMs);
            byte[] tstm = buildTimestampChunk(sampleRate, kept);
            int riffSize = 36 + (int) finishedBytes + info.length + tstm.length;
            try (RandomAccessFile raf = new RandomAccessFile(finished, "rw")) {
                raf.seek(4);
                raf.writeInt(LE(riffSize));
                raf.seek(40);
                raf.writeInt(LE((int) finishedBytes));
                // Trailing metadata chunks go after the data chunk so the PCM
                // offset stays at byte 44 and players that read `data` by its
                // declared size simply skip them; playback is unaffected.
                raf.setLength(HEADER_BYTES + finishedBytes);
                raf.seek(HEADER_BYTES + finishedBytes);
                raf.write(info);
                raf.write(tstm);
            } catch (IOException ignored) { }
        }
        if (finished != null && finished.equals(ACTIVE_FILE)) ACTIVE_FILE = null;
        currentFile = null;
        dataBytes = 0;
        stamps.clear();
        hwAnchors = false;
        lastHwFrame = -1L;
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

    /** Recording start time (epoch ms) from the filename; falls back to file mtime. */
    static long startTimeMs(File file) {
        if (file != null) {
            Matcher m = NAME_TS.matcher(file.getName());
            if (m.find()) {
                try {
                    Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA)
                            .parse(m.group(1) + "_" + m.group(2));
                    if (d != null) {
                        long ms = d.getTime();
                        if (m.group(3) != null) ms += Integer.parseInt(m.group(3));
                        return ms;
                    }
                } catch (java.text.ParseException ignored) { }
            }
            return file.lastModified();
        }
        return System.currentTimeMillis();
    }

    /** Human-readable wall-clock time of a recording (from its filename, fallback mtime). */
    static String timestampLabel(File file) {
        if (file == null) return "--";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(new Date(startTimeMs(file)));
    }

    /**
     * Repairs a WAV left incomplete by a crash/kill: fixes the header sizes and
     * appends LIST/INFO + synthetic tstm anchors (derived from the filename
     * start time and sample rate) when they are missing.
     * Returns true when the file was modified. Never touches the active file.
     */
    static boolean repairIfNeeded(File file) {
        if (file == null || !file.isFile()) return false;
        File active = ACTIVE_FILE;
        if (active != null && active.equals(file)) return false;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            long len = raf.length();
            if (len < HEADER_BYTES) return false;
            byte[] header = new byte[HEADER_BYTES];
            raf.readFully(header);
            ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt(0) != 0x46464952 || bb.getInt(8) != 0x45564157) return false;
            if ((bb.getShort(20) & 0xFFFF) != 1) return false;              // PCM
            int channels = bb.getShort(22) & 0xFFFF;
            int rate = bb.getInt(24);
            int bits = bb.getShort(34) & 0xFFFF;
            if (channels != 1 || bits != 16 || rate <= 0) return false;
            if (bb.getInt(36) != 0x61746164) return false;                   // "data"
            long declared = bb.getInt(40) & 0xFFFFFFFFL;

            long dataLen;
            boolean cleanTail = false;
            if (declared > 0 && HEADER_BYTES + declared + 8 <= len
                    && startsWith(raf, HEADER_BYTES + declared, "LIST")) {
                dataLen = declared;
                cleanTail = hasChunkAfterList(raf, len, HEADER_BYTES + declared);
            } else {
                dataLen = len - HEADER_BYTES;
            }
            if (cleanTail && declared == dataLen) return false;

            long startMs = startTimeMs(file);
            long dataFrames = dataLen / 2;
            ArrayList<long[]> anchors = new ArrayList<>();
            long frame = 0;
            long interval = Math.max(1L, rate / 2L);
            while (frame < dataFrames) {
                anchors.add(new long[]{frame, startMs + frame * 1000L / rate});
                frame += interval;
            }
            byte[] info = buildInfoChunk(startMs);
            byte[] tstm = buildTimestampChunk(rate, anchors);
            int riffSize = 36 + (int) dataLen + info.length + tstm.length;
            raf.setLength(HEADER_BYTES + dataLen);
            raf.seek(4);
            raf.writeInt(LE(riffSize));
            raf.seek(40);
            raf.writeInt(LE((int) dataLen));
            raf.seek(HEADER_BYTES + dataLen);
            raf.write(info);
            raf.write(tstm);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean startsWith(RandomAccessFile raf, long offset, String tag) throws IOException {
        if (offset < 0 || offset + tag.length() > raf.length()) return false;
        byte[] b = new byte[tag.length()];
        raf.seek(offset);
        raf.readFully(b);
        for (int i = 0; i < b.length; i++) {
            if (b[i] != (byte) tag.charAt(i)) return false;
        }
        return true;
    }

    /** True when the LIST chunk at offset is followed by a complete tstm chunk to EOF. */
    private static boolean hasChunkAfterList(RandomAccessFile raf, long len, long listOffset) throws IOException {
        raf.seek(listOffset + 4);
        long listSize = Integer.reverseBytes(raf.readInt()) & 0xFFFFFFFFL;
        long next = listOffset + 8 + listSize + (listSize & 1L);
        if (next + 8 > len) return false;
        if (!startsWith(raf, next, "tstm")) return false;
        raf.seek(next + 4);
        long tstmSize = Integer.reverseBytes(raf.readInt()) & 0xFFFFFFFFL;
        long end = next + 8 + tstmSize + (tstmSize & 1L);
        return end == len;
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
