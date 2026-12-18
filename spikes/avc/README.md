# Guest AVC round trip

Can a hardware decoder on this Android device return usable video frames to an
iDroid guest? This standalone probe sends a synthetic H.264 clip from an iOS
process to Android and checks the decoded pixels back in a guest IOSurface.
It runs on demand and adds nothing to the APK or kernel.

## Run

Use an arm64 Android device (API 29 or later) with a debuggable iDroid APK
and an iPhone guest already prepared at `files/root`. The probe needs
`run-as`, the APK's extracted `libikernel.so` and a hardware AVC decoder
with readable flexible YUV420 output. Select the device with `ANDROID_SERIAL`
if more than one is attached.

On the computer, use Python 3.9+, a JDK (17+), `adb` on PATH and
`ANDROID_HOME` pointing at an SDK with Platform 36 and Build-Tools.
Building the guest also needs Xcode with the iPhoneOS SDK used by
[`scripts/build-guest.sh`](../../scripts/build-guest.sh) and FFmpeg with libx264.

From the repository root on a Mac, run

```sh
python3 spikes/avc/probe.py
```

To build the guest on a Mac and run the probe from another computer, transfer
only your own build of the executable between these commands.

```sh
python3 spikes/avc/probe.py --build-guest /tmp/avc
python3 spikes/avc/probe.py --guest /path/to/avc
```

The default package is `io.github.xukai1567.idroid`. Use `--package` to select a
different debuggable build. The runner uses temporary directories in
`/data/local/tmp`, the app cache and the guest's `/private/var/tmp`. It
removes them on exit while ADB is connected. It starts a separate kernel
process with its own scratch directory and does not install or restart the app.

A successful run exits with status zero and prints lines like these.
The codec name, strides and output order can vary.

```text
AVC decoder=c2.qti.avc.decoder
guest: 12 frames, 420v strides 320/320, PTS and Y/Cb/Cr OK
ok AVC frames=12
```

## What this exercises

* FFmpeg encodes a moving colored square at 304 × 192 and 25 fps. The guest
  sends SPS, PPS, one IDR and eleven P slices over stdout. The host reads
  the entire bounded request before replying over stdin.
* An ADB shell `app_process` selects a decoder Android identifies as
  hardware accelerated. It checks presentation timestamps and end of stream,
  and uses [CameraYuv](../../app/src/io/github/xukai1567/idroid/CameraYuv.java) to pack
  each decoded image into NV12, respecting the image plane strides.
* The guest runs under the app UID. It writes each row at the reported
  stride of a two-plane `420v` IOSurface, unlocks it and locks it for reading.
  It checks timestamps and samples Y, Cb and Cr on a 12 × 6 grid in every
  frame. Swapped chroma, stale frames and vertically flipped luma should fail.
  The host requires a final acknowledgement and a clean guest exit.

The pipes copy raw pixels. This checks one fixed stream and CPU readback.
It does not exercise the app's MediaCodec permissions, VideoToolbox,
Safari playback, audio sync, GPU presentation or sustained throughput.
