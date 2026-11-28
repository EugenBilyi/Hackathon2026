# Watch baseline

Source: local ADB only, device `192.168.0.230:36441`. Read-only commands: `getprop ro.product.model`, `getprop ro.build.version.release`, `getprop ro.build.version.sdk`, `dumpsys battery`, `df -h /data`.

| Parameter                          | Value                                  |
| ---------------------------------- | -------------------------------------- |
| Model                              | SM-R875F                               |
| Android version                    | 16                                     |
| API level                          | 36                                     |
| Charge at the time of the query    | 94%                                    |
| Temperature from `dumpsys battery` | 285 tenths of a degree C (28.5 C)      |
| `/data/user/0` partition           | 8.3 GB, 1.0 GB used, 7.2 GB available  |

`adb devices -l` showed two entries with the same model `SM-R875F`, including a connection via a local network address; do not treat them as two independent devices without a separate check. The phone is not in the ADB list.

This is not a measurement of power consumption during recording. The previously stated 20–25% per day refers to the owner's observation in standby; the 10-minute active test will start once a working recording prototype exists. The available partition space is not the same as space guaranteed to be available to the app in the future.

The original documents assume Wear OS 4 / Android 14 (API 34); the build actually connected reports API 36. Permissions, microphone foreground service rules, notifications and BLE must be designed and verified against the actual firmware. The Wear OS version was not determined separately.

The stage 0 diagnostic app is installed and running on the watch. It reports `BLE present: true`, a minimum buffer `AudioRecord.getMinBufferSize(16000, mono, PCM 16-bit)` of 1280 bytes and the system encoder `c2.android.opus.encoder`. The encoder was successfully configured and started for 16 kHz, mono and 16 kbit/s; a `MediaMuxer` for Ogg can be created. The microphone permission, actual capture, 20-millisecond Opus frames and a decodable Ogg file are **not yet verified**. The phone APK is built, but the phone device is not connected to ADB.

The Android modules build on JDK 17 with Gradle 8.13, AGP 8.13.1 and Kotlin 2.2.10; the server health test passes on Python 3.14.3. The active 10-minute battery measurement has not been performed, because the recording code is not yet implemented.
