#!/usr/bin/env python3
"""Build Droid rc8650 without Android Studio or Gradle.

Uses the portable toolchain in ./toolchain:
  jdk/        Temurin JDK 21
  sdk/        Android SDK: platform-tools, platform-35, build-tools 35, NDK 28

Outputs dist/DroidRC8650-debug.apk (arm64-v8a). Pass --install to also
install it on the connected phone with adb.
"""
import glob
import os
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
TOOLCHAIN = os.path.join(ROOT, "toolchain")
SDK = os.path.join(TOOLCHAIN, "sdk")
APP = os.path.join(ROOT, "app")
BUILD = os.path.join(ROOT, "build")
DIST = os.path.join(ROOT, "dist")
LIB = os.path.join(ROOT, "librc8650")
SIM = os.path.join(ROOT, "gdb-14.2", "sim", "m32c")

NDK_VERSION = "28.2.13676358"
BUILD_TOOLS = "35.0.0"
PLATFORM = "android-35"
MIN_API = 26
TARGET = "aarch64-linux-android26"


def find_jdk():
    hits = sorted(glob.glob(os.path.join(TOOLCHAIN, "jdk", "jdk-*")))
    if not hits:
        sys.exit("JDK not found in toolchain/jdk")
    return hits[-1]


JDK = find_jdk()
JAVA = os.path.join(JDK, "bin", "java.exe" if os.name == "nt" else "java")
JAVAC = os.path.join(JDK, "bin", "javac.exe" if os.name == "nt" else "javac")
KEYTOOL = os.path.join(JDK, "bin", "keytool.exe" if os.name == "nt" else "keytool")
ANDROID_JAR = os.path.join(SDK, "platforms", PLATFORM, "android.jar")
BT = os.path.join(SDK, "build-tools", BUILD_TOOLS)
NDK = os.path.join(SDK, "ndk", NDK_VERSION)
NDK_BIN = os.path.join(NDK, "toolchains", "llvm", "prebuilt",
                       "windows-x86_64" if os.name == "nt" else "linux-x86_64",
                       "bin")
CLANG = os.path.join(NDK_BIN, "clang.exe" if os.name == "nt" else "clang")


def run(cmd, **kw):
    print("+", " ".join(str(c) for c in cmd))
    subprocess.check_call(cmd, **kw)


def build_native():
    out = os.path.join(BUILD, "lib", "arm64-v8a")
    os.makedirs(out, exist_ok=True)
    sources = [
        os.path.join(APP, "src", "main", "cpp", "droidrc8650_jni.c"),
        os.path.join(LIB, "rc8650.c"),
        os.path.join(LIB, "stubs.c"),
        os.path.join(LIB, "rcdict", "rcdict.c"),
        os.path.join(LIB, "rcdict", "rcdict_regex.c"),
        os.path.join(SIM, "mem.c"),
        os.path.join(SIM, "reg.c"),
        os.path.join(SIM, "srcdest.c"),
        os.path.join(SIM, "misc.c"),
        os.path.join(SIM, "int.c"),
        os.path.join(LIB, "build", "gen", "r8c.c"),
        os.path.join(LIB, "build", "gen", "m32c.c"),
    ]
    includes = [
        os.path.join(LIB),
        os.path.join(LIB, "rcdict"),
        SIM,
        os.path.join(LIB, "build", "gen"),
    ]
    so = os.path.join(out, "libdroidrc8650.so")
    cmd = [CLANG, "--target=" + TARGET, "-O2", "-fPIC", "-shared", "-w",
           # The vendored GDB simulator code relies on implicit declarations and
           # implicit pointer conversions; clang 18+ makes those hard errors.
           "-Wno-error=implicit-function-declaration",
           "-Wno-error=implicit-int",
           "-Wno-error=int-conversion",
           "-Wno-error=incompatible-pointer-types",
           "-Wno-error=incompatible-function-pointer-types",
           "-Wl,-z,max-page-size=16384"]
    for inc in includes:
        cmd += ["-I", inc]
    cmd += sources + ["-o", so, "-lm"]
    run(cmd)
    print("native library:", so, os.path.getsize(so), "bytes")
    return so


def build_java():
    classes = os.path.join(BUILD, "classes")
    shutil.rmtree(classes, ignore_errors=True)
    os.makedirs(classes, exist_ok=True)
    sources = sorted(glob.glob(os.path.join(APP, "src", "main", "java", "**", "*.java"), recursive=True))
    run([JAVAC, "--release", "8", "-Xlint:-options", "-classpath", ANDROID_JAR,
         "-d", classes] + sources)

    dexdir = os.path.join(BUILD, "dex")
    shutil.rmtree(dexdir, ignore_errors=True)
    os.makedirs(dexdir, exist_ok=True)
    class_files = glob.glob(os.path.join(classes, "**", "*.class"), recursive=True)
    run([JAVA, "-cp", os.path.join(BT, "lib", "d8.jar"), "com.android.tools.r8.D8",
         "--release", "--min-api", str(MIN_API), "--lib", ANDROID_JAR,
         "--output", dexdir] + class_files)
    return os.path.join(dexdir, "classes.dex")


def build_apk(so, dex):
    base = os.path.join(BUILD, "base.apk")
    manifest = os.path.join(APP, "src", "main", "AndroidManifest.xml")
    aapt2 = os.path.join(BT, "aapt2.exe" if os.name == "nt" else "aapt2")
    run([aapt2, "link", "-o", base, "--manifest", manifest, "-I", ANDROID_JAR])

    unaligned = os.path.join(BUILD, "unaligned.apk")
    with zipfile.ZipFile(base, "r") as zin, \
            zipfile.ZipFile(unaligned, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            zout.writestr(item, zin.read(item.filename))
        zout.write(dex, "classes.dex")
        zout.write(so, "lib/arm64-v8a/libdroidrc8650.so")
    # aapt2's own entries should stay uncompressed/aligned by zipalign.
    aligned = os.path.join(BUILD, "aligned.apk")
    zipalign = os.path.join(BT, "zipalign.exe" if os.name == "nt" else "zipalign")
    try:
        run([zipalign, "-f", "-P", "16", "4", unaligned, aligned])
    except subprocess.CalledProcessError:
        run([zipalign, "-f", "4", unaligned, aligned])

    ks = os.path.join(ROOT, "debug.keystore")
    if not os.path.exists(ks):
        run([KEYTOOL, "-genkeypair", "-keystore", ks, "-storepass", "android",
             "-keypass", "android", "-alias", "androiddebugkey", "-keyalg", "RSA",
             "-keysize", "2048", "-validity", "10000",
             "-dname", "CN=Android Debug,O=Android,C=US"])
    os.makedirs(DIST, exist_ok=True)
    apk = os.path.join(DIST, "DroidRC8650-debug.apk")
    run([JAVA, "-cp", os.path.join(BT, "lib", "apksigner.jar"),
         "com.android.apksigner.ApkSignerTool", "sign",
         "--ks", ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
         "--ks-key-alias", "androiddebugkey", "--min-sdk-version", str(MIN_API),
         "--out", apk, aligned])
    print("APK:", apk, os.path.getsize(apk), "bytes")
    return apk


def install(apk):
    adb = os.path.join(SDK, "platform-tools", "adb.exe" if os.name == "nt" else "adb")
    run([adb, "install", "-r", apk])
    run([adb, "shell", "am", "start", "-n", "com.droidrc8650/.MainActivity"])


def main():
    os.makedirs(BUILD, exist_ok=True)
    for d in (ANDROID_JAR, CLANG):
        if not os.path.exists(d):
            sys.exit("Missing toolchain file: " + d)
    so = build_native()
    dex = build_java()
    apk = build_apk(so, dex)
    if "--install" in sys.argv:
        install(apk)


if __name__ == "__main__":
    main()
