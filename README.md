# Droid rc8650

Droid rc8650 is an Android port of the DoubleTalk RC8650 speech synthesizer.
It runs the real RC8650 firmware on an emulated M16C CPU by using
[librc8650](https://github.com/guilevi/librc8650). The app is an Android
text-to-speech (TTS) engine: other apps, TalkBack and the lock screen can use
it as a voice.

The app has a settings screen:

- **Voice** picker (8 voices). Changing the voice snaps pitch, articulation,
  formant, tone, expression, reverb and word delay to the voice preset.
- Sliders for speed, pitch, articulation, formant, tone, expression, reverb,
  volume and word delay.
- Text options: punctuation, numbers, leading zeros, years.
- Output filter and resampling modes: Smooth, D/A staircase, BookPort.
- Speak and Stop buttons to try the current settings.

## Firmware image is not included

The RC8650 firmware image is copyrighted and is **not** in this repo. You must
supply your own `.srec` firmware file (for example, a DoubleTalk RC8650 image).

On first start, the app asks you to pick the firmware file with the Android file
picker. The app accepts a raw `.srec` image or a gzip-compressed `.srec.gz`
image. It copies the unpacked image to its own device-protected storage
(`firmware.srec`), so it is available early at boot, before the phone is
unlocked. To replace the firmware, pick a new file in the app. A bad pick does
not replace the saved image.

## Requirements

- An Android phone with a 64-bit ARM CPU (arm64-v8a) and Android 8.0 or later
  (API 26).
- Python 3 on the build computer.
- The folders below, which are not part of this repo (see `.gitignore`).

## Prepare the folders that are not in the repo

`build.py` expects these folders next to it:

### 1. `toolchain/`

A portable build toolchain:

- `toolchain/jdk/jdk-21*` — Temurin JDK 21
- `toolchain/sdk/platform-tools` — Android SDK platform-tools (adb)
- `toolchain/sdk/platforms/android-35` — Android platform 35
- `toolchain/sdk/build-tools/35.0.0` — Android build-tools 35.0.0
- `toolchain/sdk/ndk/28.2.13676358` — Android NDK 28.2.13676358

You can install these with the Android SDK command-line tools, or copy them
from an existing Android SDK. `build.py` reads the JDK from `toolchain/jdk` and
the SDK from `toolchain/sdk`.

### 2. `librc8650/`

The RC8650 library, from <https://github.com/guilevi/librc8650> (GPL-3.0):

```
git clone https://github.com/guilevi/librc8650 librc8650
```

`build.py` compiles `rc8650.c`, `stubs.c`, `rcdict/rcdict.c`,
`rcdict/rcdict_regex.c` and the generated decoders `build/gen/r8c.c` and
`build/gen/m32c.c`. The decoders are made by librc8650's own build:

```
make -C librc8650
```

### 3. `gdb-14.2/`

The emulator core is GDB's M32C/R8C simulator (`sim/m32c`). Take it from the
GNU GDB 14.2 source release and apply librc8650's patch:

```
curl -LO https://ftp.gnu.org/gnu/gdb/gdb-14.2.tar.xz
tar xf gdb-14.2.tar.xz
(cd gdb-14.2 && patch -p1 < ../librc8650/sim/rc865x-sim.patch)
```

`build.py` compiles `gdb-14.2/sim/m32c/{mem,reg,srcdest,misc,int}.c`.
Building GDB itself is not needed.

## Build

From the project folder:

```
python build.py
```

This builds the native library with the NDK clang, compiles the Java code,
and makes a signed debug APK:

```
dist/DroidRC8650-debug.apk
```

If `debug.keystore` does not exist, `build.py` creates one.

To also install the APK on a connected phone and open the app:

```
python build.py --install
```

This uses `toolchain/sdk/platform-tools/adb`.

## Test client

`tests/` has a small TTS client app. Build it with:

```
python tests/build_ttsclient.py
```

It asks the Android TTS service to write a WAV file, so you can check that
Droid rc8650 speaks.

## Source layout

```
app/src/main/AndroidManifest.xml          app manifest
app/src/main/java/com/droidrc8650/        MainActivity (settings),
                                          Rc8650TtsService (TTS engine),
                                          Rc8650TtsDataActivity,
                                          Rc8650BootReceiver (Direct Boot)
app/src/main/cpp/droidrc8650_jni.c        JNI bridge and output stage
build.py                                  build script (no Gradle)
tests/                                    TTS test client
```

Settings are shared between the app and the TTS service (process `:tts`)
through small files in the app's device-protected storage. The service is
`directBootAware`, so it can speak on the lock screen after a restart, before
first unlock.

## License

GPL-3.0. See `LICENSE`.
