# Phone baseline

Source: local ADB, device `adb-2A251FDH200349-rnjHjY._adb-tls-connect._tcp`. Read-only checks: `adb devices -l`, `getprop ro.product.model`, `getprop ro.build.version.release`, `getprop ro.build.version.sdk`, `dumpsys battery`, `df -h /data`. The diagnostic app was installed separately; it does not scan BLE and does not store audio.

| Parameter                          | Value                                                   |
| ---------------------------------- | ------------------------------------------------------- |
| Model                              | Pixel 7                                                 |
| Android version                    | 17                                                      |
| API level                          | 37                                                      |
| Charge at the time of the query    | 87%                                                     |
| Temperature from `dumpsys battery` | 281 tenths of a degree C (28.1 C)                       |
| `/data/user/0` partition           | 110 GB, 108 GB used, 1.3 GB available (99% full)        |

The diagnostic APK `dev.wearable.phone` was launched on the device and reported `BLE present: true`, `Bluetooth adapter present: true`, `BLE protocol: v1`. Pairing with the watch, background scanning, channel encryption and segment transfer are **not verified**.

The nominal phone queue quota of 500 MB remains an upper bound, but it does not reserve space and does not replace checking the actually free space before accepting a segment. With the initial 1.3 GB of free space, filling the queue up to 500 MB without extra headroom for the system and apps was not acceptable. Do not delete user files automatically.

Repeat measurement after the owner freed up space: `df -h /data` shows 3.7 GB available (97% used); `df -k /data` shows 3 925 316 KiB available. This is enough for initial queue testing within 500 MB with headroom, but checking the actually free space at startup and during recording is mandatory. This is a one-off snapshot, not a guaranteed reserve.

This is a one-off snapshot, not a measurement of battery drain during BLE. The SM-R875F watch runs an API 36 build; verify the permission and background-work rules for the phone against its actual API 37.
