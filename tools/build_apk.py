"""Offline APK builder using only the Android SDK build-tools + JDK (no Gradle).

Pipeline: aapt2 compile -> aapt2 link -> javac -> d8 -> inject classes.dex
          -> zipalign -> apksigner sign -> apksigner verify
"""
import os
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SDK = (os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
       or r"C:\Users\juyg2\AppData\Local\Android\Sdk")
BT = os.path.join(SDK, "build-tools", "35.0.0")
ANDROID_JAR = os.path.join(SDK, "platforms", "android-35", "android.jar")
JDK = os.path.join(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-21.0.10"), "bin")
OUT = os.path.join(ROOT, "build_manual")
KEYSTORE = os.path.join(ROOT, "keystore", "decibel.jks")
VERSION_CODE = os.environ.get("DECIBEL_VERSION_CODE", "10")
VERSION_NAME = os.environ.get("DECIBEL_VERSION_NAME", "1.1.4")
FINAL_APK = os.path.join(os.path.dirname(ROOT),
                         f"DecibelMeter_K90Max_{VERSION_NAME}.apk")
KS_ALIAS = os.environ.get("DECIBEL_KS_ALIAS", "decibel")
KS_PASS = os.environ.get("DECIBEL_KS_PASSWORD", "")


def run(cmd, label):
    print(f"[{label}]", flush=True)
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.stdout.strip():
        print(res.stdout.strip()[-2000:])
    if res.stderr.strip():
        print(res.stderr.strip()[-2000:], file=sys.stderr)
    if res.returncode != 0:
        raise SystemExit(f"FAILED at {label}: exit {res.returncode}")


def main():
    if os.path.isdir(OUT):
        shutil.rmtree(OUT)
    os.makedirs(OUT, exist_ok=True)
    for sub in ("gen", "classes", "dex"):
        os.makedirs(os.path.join(OUT, sub), exist_ok=True)

    res_zip = os.path.join(OUT, "res.zip")
    linked = os.path.join(OUT, "linked.apk")
    dex_dir = os.path.join(OUT, "dex")
    aligned = os.path.join(OUT, "aligned.apk")

    run([os.path.join(BT, "aapt2.exe"), "compile", "--dir",
         os.path.join(ROOT, "app", "src", "main", "res"), "-o", res_zip], "aapt2 compile")

    run([os.path.join(BT, "aapt2.exe"), "link",
         "-o", linked,
         "-I", ANDROID_JAR,
         "--manifest", os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"),
         "--java", os.path.join(OUT, "gen"),
         "--min-sdk-version", "26",
         "--target-sdk-version", "33",
         "--version-code", VERSION_CODE,
         "--version-name", VERSION_NAME,
         "--auto-add-overlay",
         res_zip], "aapt2 link")

    r_java = os.path.join(OUT, "gen", "com", "redmi", "decibelmeter", "R.java")
    java_srcs = [r_java] + [
        os.path.join(ROOT, "app", "src", "main", "java", "com", "redmi", "decibelmeter", f)
        for f in sorted(os.listdir(os.path.join(ROOT, "app", "src", "main", "java", "com", "redmi", "decibelmeter")))
        if f.endswith(".java")
    ]
    run([os.path.join(JDK, "javac.exe"), "-encoding", "UTF-8",
         "-source", "17", "-target", "17", "-Xlint:-options",
         "-cp", ANDROID_JAR, "-d", os.path.join(OUT, "classes")] + java_srcs, "javac")

    class_files = []
    for dirpath, _, filenames in os.walk(os.path.join(OUT, "classes")):
        for f in filenames:
            if f.endswith(".class"):
                class_files.append(os.path.join(dirpath, f))
    run([os.path.join(BT, "d8.bat"), "--lib", ANDROID_JAR, "--min-api", "26",
         "--output", dex_dir] + class_files, "d8")

    # classes.dex must be stored uncompressed for ART mmap.
    with zipfile.ZipFile(linked, "a") as zf:
        zf.write(os.path.join(dex_dir, "classes.dex"), "classes.dex",
                 compress_type=zipfile.ZIP_STORED)

    run([os.path.join(BT, "zipalign.exe"), "-p", "-f", "4", linked, aligned], "zipalign")

    if not KS_PASS:
        raise SystemExit("set DECIBEL_KS_PASSWORD (keystore password) before signing")
    if not os.path.isfile(KEYSTORE):
        raise SystemExit(f"keystore not found: {KEYSTORE}")
    run([os.path.join(BT, "apksigner.bat"), "sign",
         "--ks", KEYSTORE,
         "--ks-key-alias", KS_ALIAS,
         "--ks-pass", f"pass:{KS_PASS}",
         "--key-pass", f"pass:{KS_PASS}",
         "--v2-signing-enabled", "true",
         "--out", FINAL_APK, aligned], "apksigner sign")

    run([os.path.join(BT, "apksigner.bat"), "verify", "--verbose", FINAL_APK], "apksigner verify")
    print(f"\nOK: {FINAL_APK} ({os.path.getsize(FINAL_APK)} bytes)")


if __name__ == "__main__":
    main()
