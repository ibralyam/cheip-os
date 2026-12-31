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
| `cheip-android` binary (PC x86_64) | Tested: setup wizard, unlock, home screen, Settings, Detox, back button |
| APK build and CI workflow | Untested |
| Alpine ARM64 rootfs | Untested |
| `install.sh` and `start.sh` on device | Untested |
| Linux apps and performance | Untested |

## Limitations

This version does not yet support:

- audio, camera, and telephony;
- Wi-Fi and Bluetooth settings;
- GPU acceleration;
- pinch gestures;
- app installation via Store.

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

`broker.sh` (root) answers the shell's `doas` and `waydroid` calls with a fixed list of actions. No Waydroid is needed.

| Action | How |
|---|---|
| Store: Android app | `pm install`; opens full screen on Android |
| Home icons | your own Android apps are listed with name and icon |
| Uninstall | user apps only, never this app or a root manager |
| Store: Linux app | `apk` in the chroot, curated list only |

Not tested on a device yet. Android apps are installed on the phone itself, not in a sandbox. Any program inside Cheip OS can ask the broker to install an APK. Linux apps are lost when an app update replaces the system.
