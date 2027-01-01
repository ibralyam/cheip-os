# Cheip OS for Android (root mode)

An Android app that runs the [Cheip OS](https://github.com/cheipstudio-cmyk/cheip-os) interface locally on rooted devices, without flashing or replacing the Android system.

> **Status: experimental.** The display bridge has been tested on PC. The Android app and root scripts have not been tested on device.

## Requirements

- Android 11 or newer
- ARM64 processor
- Root access via Magisk, KernelSU, or APatch

## How it works

```
Android app
  └─ su → start.sh (private mount namespace)
            └─ chroot Alpine Linux
                 └─ cheip-android (Cheip OS shell)
```

The `cheip-android` binary renders the interface on the CPU without needing a display server. Changed screen regions are sent to the app over `stdout`, while touch and button events are sent back over `stdin`.

## Building the APK

The APK is built with GitHub Actions.

1. Fork the [cheip-os](https://github.com/cheipstudio-cmyk/cheip-os) repository. These changes are based on commit `4a2dca9`.
2. Copy this project's files into the fork, then commit and push.
3. Open the **Actions** tab, select the **android-apk** workflow, and run it.
4. Download the `cheipos-android-apk` artifact.

## Installation

1. Install the APK.
2. Grant root permission. On KernelSU and APatch, permissions must be enabled manually in the manager app.
3. Open **Cheip OS**. First-time setup takes time to extract the system.

CI-built APKs are signed with a debug key that can differ between builds. If an update fails to install, uninstall the old version first. User data remains in `/data/local/cheipos`.

## Test status

| Component | Status |
|---|---|
| APK build in CI | Passed for earlier versions |
| Boot on a rooted phone | Works |
| Store installs, in-window apps, separate profile, sound | Not tested on device |
| `broker.sh` with stand-in `pm`/`am` (PC) | Tested |

## Limitations

- Cheip OS's own apps have no camera, motion sensors, location, microphone or telephony yet.
- Android apps inside the engine use the phone's hardware themselves; not tested on a device.
- The engine is arm64 only: 32-bit-only Android apps do not run.
- No GPU acceleration for the Cheip OS shell.

## Security

This app runs scripts as root. Review `android/scripts/` before using it.

- The Cheip OS shell runs as a regular user (UID 7777), not root.
- The shell runs as an unprivileged user with `no_new_privs`, so it cannot write to `/sys`.
- `/dev` inside the chroot does not expose input, audio, GPU, or storage devices.
- Mounts are created in a private namespace so they are not visible to the Android system.

## Uninstalling

Uninstall the app, reboot the device, then delete the data:

```sh
su -c 'rm -rf /data/local/cheipos'
```

This permanently deletes all Cheip OS data.

## Troubleshooting

Collect logs with:

```sh
adb logcat -s CheipOS
```

Include these logs, device model, Android version, and root method when reporting issues.

## License and credits

Cheip OS is developed by [Cheip Studio](https://github.com/cheipstudio-cmyk) and licensed under GPL-3.0-or-later. This project is an unofficial derivative and uses the same license.
## Android and Linux apps

Android apps live inside the **engine**, a second APK (`org.cheipos.android.apps`) that Cheip OS installs by itself. It has no launcher icon. Apps from the Store are stored inside it and are not installed on the phone. The engine is [Black's BlackBox](https://github.com/Black00Z/Blacks-BlackBox) (Apache-2.0) at a fixed commit, with its crash log upload removed (`engine/build.sh`).

The engine is separate because Android apps inside it share its user id. **Do not grant root to "Cheip OS apps"**, or every app inside gets root.

| Action | How |
|---|---|
| Store: Android app | installed inside the engine |
| Open an Android app | inside the Cheip OS window, on a virtual display |
| Store: Linux app | `apk` in the chroot, curated list only |
| Sound from Cheip OS and Linux apps | PulseAudio pipe, played by the app |
| Wi-Fi, mobile data, Bluetooth, airplane mode, torch | the phone's own switches |
| Wi-Fi networks, Bluetooth devices | listed, joined and paired through Android |
| Pictures, DCIM, Movies, Music, Documents, Downloads | the phone's own folders, shared with Cheip OS and its Linux apps |

`broker.sh` (root) answers the shell with a fixed list of actions. If something fails, send `Download/cheipos.log`, and `Download/cheipos-apps.log` for an Android app that stays blank.

Earlier versions made a work profile named `CheipOS`. It is no longer used. Find it with `su -c 'pm list users'`, then remove it with `su -c 'pm remove-user <id>'` (its apps and data are deleted).
