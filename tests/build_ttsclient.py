#!/usr/bin/env python3
"""Build and install the throwaway TextToSpeech client used to test the engine."""
import glob
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, ROOT)
import build  # reuse toolchain paths and run()

OUT = os.path.join(HERE, "out")
SRC = os.path.join(HERE, "ttsclient")


def main():
    os.makedirs(OUT, exist_ok=True)
    classes = os.path.join(OUT, "classes")
    shutil.rmtree(classes, ignore_errors=True)
    os.makedirs(classes, exist_ok=True)
    build.run([build.JAVAC, "--release", "8", "-Xlint:-options",
               "-classpath", build.ANDROID_JAR, "-d", classes,
               os.path.join(SRC, "TtsClientActivity.java")])
    dexdir = os.path.join(OUT, "dex")
    shutil.rmtree(dexdir, ignore_errors=True)
    os.makedirs(dexdir, exist_ok=True)
    files = glob.glob(os.path.join(classes, "**", "*.class"), recursive=True)
    build.run([build.JAVA, "-cp", os.path.join(build.BT, "lib", "d8.jar"),
               "com.android.tools.r8.D8", "--release", "--min-api", "26",
               "--lib", build.ANDROID_JAR, "--output", dexdir] + files)

    base = os.path.join(OUT, "base.apk")
    aapt2 = os.path.join(build.BT, "aapt2.exe" if os.name == "nt" else "aapt2")
    build.run([aapt2, "link", "-o", base, "--manifest",
               os.path.join(SRC, "AndroidManifest.xml"), "-I", build.ANDROID_JAR])
    apk = os.path.join(OUT, "TtsClient.apk")
    with zipfile.ZipFile(base, "r") as zin, \
            zipfile.ZipFile(apk, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            zout.writestr(item, zin.read(item.filename))
        zout.write(os.path.join(dexdir, "classes.dex"), "classes.dex")

    ks = os.path.join(ROOT, "debug.keystore")
    build.run([build.JAVA, "-cp", os.path.join(build.BT, "lib", "apksigner.jar"),
               "com.android.apksigner.ApkSignerTool", "sign",
               "--ks", ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
               "--ks-key-alias", "androiddebugkey", "--min-sdk-version", "26",
               "--out", apk, apk])
    print("client APK:", apk)
    if "--install" in sys.argv:
        adb = os.path.join(build.SDK, "platform-tools", "adb.exe" if os.name == "nt" else "adb")
        build.run([adb, "install", "-r", apk])
        build.run([adb, "shell", "am", "start", "-n",
                   "com.droidrc8650.ttsclient/.TtsClientActivity"])


if __name__ == "__main__":
    main()
