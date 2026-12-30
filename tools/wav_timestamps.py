#!/usr/bin/env python3
"""Analyze DecibelMeter WAV recordings: embedded timestamp anchors.

WAV layout written by the app (16-bit mono PCM):
  44-byte canonical header -> PCM `data` chunk -> `LIST`/`INFO` chunk
  (ICRD creation time, ISFT software) -> `tstm` chunk (wall-clock anchors).

`tstm` chunk (little-endian):
  "tstm" | uint32 chunkSize | uint32 version=1 | uint32 sampleRate
  | uint32 entryCount | entryCount * (uint64 frameIndex, uint64 unixMs)

Because `tstm` lives after `data` and `data` is self-sized, any standard
player/DAW ignores it; playback is unaffected.

Usage:
  python wav_timestamps.py file.wav              # summary + anchors
  python wav_timestamps.py file.wav --csv out.csv
  python wav_timestamps.py file.wav --at 1.5     # wall-clock at 1.5 s
"""
import argparse
import datetime as dt
import struct
import sys


def find_chunks(buf):
    """Walk top-level RIFF chunks, tolerate trailing/padding bytes."""
    if buf[:4] != b"RIFF" or buf[8:12] != b"WAVE":
        raise ValueError("not a RIFF/WAVE file")
    pos = 12
    chunks = []
    while pos + 8 <= len(buf):
        cid = buf[pos:pos + 4]
        size = struct.unpack_from("<I", buf, pos + 4)[0]
        body = buf[pos + 8:pos + 8 + size]
        chunks.append((cid, body))
        pos += 8 + size + (size & 1)
    return chunks


def parse_info(body):
    """LIST chunk: "INFO" + sub-chunks (ICRD, ISFT, ...)."""
    info = {}
    if body[:4] != b"INFO":
        return info
    pos = 4
    while pos + 8 <= len(body):
        fid = body[pos:pos + 4].decode("ascii", "replace")
        size = struct.unpack_from("<I", body, pos + 4)[0]
        raw = body[pos + 8:pos + 8 + size].rstrip(b"\x00")
        info[fid] = raw.decode("utf-8", "replace")
        pos += 8 + size + (size & 1)
    return info


def parse_tstm(body):
    version, rate, count = struct.unpack_from("<III", body, 0)
    entries = []
    pos = 12
    for _ in range(count):
        frame, unix_ms = struct.unpack_from("<QQ", body, pos)
        entries.append((frame, unix_ms))
        pos += 16
    return version, rate, entries


def wall_at(entries, sample_rate, sample_index, unix_ms_to_dt=True):
    """Interpolate wall-clock for a frame index from the nearest anchors."""
    lo = None
    for frame, unix_ms in entries:
        if frame <= sample_index:
            lo = (frame, unix_ms)
        else:
            break
    if lo is None:
        lo = entries[0]
    delta_ms = (sample_index - lo[0]) * 1000.0 / sample_rate
    return lo[1] + delta_ms


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("wav")
    ap.add_argument("--csv", help="write anchors to CSV")
    ap.add_argument("--at", type=float, help="print wall-clock at this time offset (seconds)")
    args = ap.parse_args()

    with open(args.wav, "rb") as f:
        buf = f.read()
    chunks = find_chunks(buf)

    info = {}
    tstm = None
    data_size = None
    sample_rate = None
    bits = None
    channels = None
    for cid, body in chunks:
        if cid == b"LIST":
            info.update(parse_info(body))
        elif cid == b"tstm":
            tstm = parse_tstm(body)
        elif cid == b"fmt ":
            _, channels, sample_rate, _, _, bits = struct.unpack_from("<HHIIHH", body, 0)
        elif cid == b"data":
            data_size = len(body)

    dur = data_size / (sample_rate * channels * (bits // 8)) if data_size is not None else -1
    print(f"file       : {args.wav}")
    print(f"format     : {sample_rate} Hz / {channels} ch / {bits} bit, {dur:.2f} s")
    print(f"recording  : {info.get('ICRD', '(no ICRD)')}")
    print(f"software   : {info.get('ISFT', '(no ISFT)')}")
    if tstm is None:
        print("tstm       : (none — recording predates timestamp anchors)")
        return
    version, rate, entries = tstm
    print(f"tstm       : v{version}, rate={rate}, anchors={len(entries)}")
    first = entries[0]
    last = entries[-1]
    first_dt = dt.datetime.fromtimestamp(first[1] / 1000.0)
    last_dt = dt.datetime.fromtimestamp(last[1] / 1000.0)
    print(f"first      : frame {first[0]} -> {first_dt.isoformat(timespec='milliseconds')}")
    print(f"last       : frame {last[0]} -> {last_dt.isoformat(timespec='milliseconds')}")

    if args.at is not None:
        frame = int(round(args.at * rate))
        ms = wall_at(entries, rate, frame)
        print(f"at {args.at:.3f}s: frame {frame} -> "
              f"{dt.datetime.fromtimestamp(ms / 1000.0).isoformat(timespec='milliseconds')}")

    if args.csv:
        with open(args.csv, "w", encoding="utf-8") as f:
            f.write("frame,seconds,unix_ms,iso_time\n")
            for frame, unix_ms in entries:
                iso = dt.datetime.fromtimestamp(unix_ms / 1000.0).isoformat(timespec="milliseconds")
                f.write(f"{frame},{frame / rate:.6f},{unix_ms},{iso}\n")
        print(f"csv        : {args.csv}")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print(f"error: {e}", file=sys.stderr)
        sys.exit(1)
