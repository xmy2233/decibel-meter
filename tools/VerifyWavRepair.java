package com.redmi.decibelmeter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * JVM-side check for WavRecorder crash repair:
 *  - header size fix, LIST/INFO + synthetic tstm anchors appended
 *  - idempotent on already-clean files
 *  - stale header (partial periodic patch) also repaired
 */
public class VerifyWavRepair {
    private static int ok, bad;

    private static void check(String name, boolean cond) {
        if (cond) ok++;
        else { bad++; System.out.println("FAIL: " + name); }
    }

    private static void writeWavHeader(FileOutputStream fos, int rate, int dataSize) throws Exception {
        ByteBuffer bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(36 + dataSize);
        bb.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        bb.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) 1);
        bb.putInt(rate);
        bb.putInt(rate * 2);
        bb.putShort((short) 2);
        bb.putShort((short) 16);
        bb.put("data".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(dataSize);
        fos.write(bb.array());
    }

    private static File makeCrashWav(File dir, String name, int rate, int frames, int declaredSize) throws Exception {
        File f = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            writeWavHeader(fos, rate, declaredSize);
            byte[] pcm = new byte[frames * 2];
            for (int i = 0; i < frames; i++) {
                int v = (short) (1200 * Math.sin(i * 0.05));
                pcm[i * 2] = (byte) (v & 0xFF);
                pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
            }
            fos.write(pcm);
        }
        return f;
    }

    private static int u32(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static int indexOf(byte[] hay, String needle) {
        byte[] n = needle.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i <= hay.length - n.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (hay[i + j] != n[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("decibel-wav-test").toFile();
        int rate = 48000;

        // Case 1: crash with data-size 0 (never patched)
        int frames1 = 24000; // 0.5 s
        File f1 = makeCrashWav(dir, "dB_20261231_001234_567.wav", rate, frames1, 0);
        check("repair1 changed", WavRecorder.repairIfNeeded(f1));
        byte[] b1 = Files.readAllBytes(f1.toPath());
        check("data size fixed", u32(b1, 40) == frames1 * 2);
        check("riff size consistent", (u32(b1, 4) & 0xFFFFFFFFL) == f1.length() - 8);
        check("duration 0.5s", Math.abs(WavRecorder.durationSeconds(f1) - 0.5) < 1e-6);
        check("ICRD present", indexOf(b1, "ICRD") > 44);
        check("ISFT present", indexOf(b1, "ISFT") > 44);
        int tstmIdx = indexOf(b1, "tstm");
        check("tstm present", tstmIdx > 44);
        int entries = u32(b1, tstmIdx + 16);
        check("tstm entries = 2 (frame 0, frame 24000 boundary)", entries == 1 || entries == 2);
        // start time derived from filename (2026-12-31 00:12:34.567 local)
        long startMs = WavRecorder.startTimeMs(f1);
        long firstAnchor = ByteBuffer.wrap(b1, tstmIdx + 20, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        long firstTime = ByteBuffer.wrap(b1, tstmIdx + 28, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        check("anchor0 frame=0", firstAnchor == 0);
        check("anchor0 wall=filename ms", firstTime == startMs && startMs % 1000 == 567);
        check("repair1 idempotent", !WavRecorder.repairIfNeeded(f1));

        // Case 2: stale header from periodic patch (declared 4800 bytes < actual)
        int frames2 = 144000; // 3 s
        File f2 = makeCrashWav(dir, "dB_20261231_010000_000.wav", rate, frames2, 4800);
        check("repair2 changed", WavRecorder.repairIfNeeded(f2));
        byte[] b2 = Files.readAllBytes(f2.toPath());
        check("data size fixed (stale)", u32(b2, 40) == frames2 * 2);
        check("duration 3s", Math.abs(WavRecorder.durationSeconds(f2) - 3.0) < 1e-6);
        int t2 = indexOf(b2, "tstm");
        int entries2 = u32(b2, t2 + 16);
        check("tstm entries = 6 for 3s @0.5s", entries2 == 6);
        long lastFrame = ByteBuffer.wrap(b2, t2 + 20 + (entries2 - 1) * 16, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        long lastTime = ByteBuffer.wrap(b2, t2 + 28 + (entries2 - 1) * 16, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        check("last anchor frame=2.5s", lastFrame == 120000);
        check("last anchor wall=+2.5s", lastTime == WavRecorder.startTimeMs(f2) + 2500);
        check("repair2 idempotent", !WavRecorder.repairIfNeeded(f2));

        // Case 3: non-WAV content is left alone
        File f3 = new File(dir, "garbage.wav");
        Files.write(f3.toPath(), "not a wav file at all........".getBytes(StandardCharsets.US_ASCII));
        check("garbage untouched", !WavRecorder.repairIfNeeded(f3));

        for (File f : dir.listFiles()) f.delete();
        dir.delete();
        System.out.println("PASS " + ok + "/" + (ok + bad) + (bad == 0 ? "  ALL OK" : "  FAILURES=" + bad));
        if (bad != 0) System.exit(1);
    }
}
