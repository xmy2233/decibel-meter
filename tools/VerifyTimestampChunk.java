package com.redmi.decibelmeter;

import java.util.ArrayList;
import java.util.List;

/** JVM-side sanity check for WavRecorder.buildTimestampChunk byte layout. */
public class VerifyTimestampChunk {
    public static void main(String[] args) {
        List<long[]> entries = new ArrayList<>();
        entries.add(new long[]{0L, 1798473600000L});
        entries.add(new long[]{24000L, 1798473600500L});
        byte[] chunk = WavRecorder.buildTimestampChunk(48000, entries);

        int ok = 0, bad = 0;
        int size = chunk.length;
        String id = new String(chunk, 0, 4, java.nio.charset.StandardCharsets.US_ASCII);
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(chunk).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int chunkSize = bb.getInt(4);
        int version = bb.getInt(8);
        int rate = bb.getInt(12);
        int count = bb.getInt(16);
        long f0 = bb.getLong(20), t0 = bb.getLong(28);
        long f1 = bb.getLong(36), t1 = bb.getLong(44);

        System.out.println("id=" + id + " size=" + size + " chunkSize=" + chunkSize
                + " version=" + version + " rate=" + rate + " count=" + count);
        System.out.println("entry0 frame=" + f0 + " time=" + t0);
        System.out.println("entry1 frame=" + f1 + " time=" + t1);

        boolean[] cond = {
                id.equals("tstm"),
                chunkSize == size - 8,
                version == 1,
                rate == 48000,
                count == 2,
                f0 == 0L && t0 == 1798473600000L,
                f1 == 24000L && t1 == 1798473600500L,
                size % 2 == 0
        };
        String[] names = {"magic", "chunkSize", "version", "sampleRate", "entryCount",
                "entry0", "entry1", "word-aligned"};
        for (int i = 0; i < cond.length; i++) {
            if (cond[i]) ok++;
            else { bad++; System.out.println("FAIL: " + names[i]); }
        }
        System.out.println("PASS " + ok + "/" + cond.length + (bad == 0 ? "  ALL OK" : "  FAILURES=" + bad));
        if (bad != 0) System.exit(1);
    }
}
