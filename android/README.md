# cheipOS for Android (root mode)

An Android app that runs the [cheipOS](https://github.com/cheipstudio-cmyk/cheip-os) interface locally on rooted devices, without flashing or replacing the Android system.

> **Status: experimental.** Tested on one rooted phone; see [Test status](#test-status).

## Requirements

- Android 11 or newer
- ARM64 processor
- Root access via Magisk, KernelSU, or APatch

## How it works

```
Android app
  └─ su → start.sh (private mount namespace)
            └─ chroot Alpine Linux
                 └─ cheip-android (cheipOS shell)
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
3. Open **cheipOS**. First-time setup takes time to extract the system.

CI-built APKs are signed with a debug key that can differ between builds. If an update fails to install, uninstall the old version first. Installing after an uninstall starts from zero: earlier data is deleted.

## Test status

Phone report of 2027-01-02 (one rooted phone, KernelSU):

| Component | On the phone | Since then |
|---|---|---|
| Boot, Linux apps, storage | works | |
| Brightness, torch, speaker | works | |
| F-Droid inside | force closes after a moment | open; crash log added to the report |
| APK install from Files | works, some app features fail | native programs made executable; untested |
| Browser | froze cheipOS ("bad frame tag") | fixed in code; untested |
| Bluetooth search | keeps searching | asks to turn Location on; untested |
| Wi-Fi list | only the current network | asks Android directly; untested |
| Back gesture on the lock screen | went to home (PIN bypass) | fixed in code; untested |
| Reinstall | old data and lock stayed | a new install removes the old one; untested |

## Limitations

- cheipOS's own apps have no camera, auto-rotate, location, microphone or telephony yet.
- Apps inside run in one shared sandbox (BlackBox, no root). They are not system apps: features that need their own Android identity (some logins, notifications, background services) can fail.
- The engine is arm64 only: 32-bit-only Android apps do not run.
- No GPU acceleration for the cheipOS shell.
- The first start downloads the system image (needs internet).

## Tested on a phone (SM-A528B, Android 16, 2027-01-02)

Works: volume panel, light, accelerometer, display size, the three sound modes, SIM and mobile data, microphone, video recording (played from Files).

Changed after that test, not yet tested: ultrawide and macro lenses, opening and swiping captures from the camera, cheipOS gestures in place of Android's (gesture phones; Android's work on cheipOS's home screen), holding power for cheipOS's menu, boot and screen in all four orientations, boot art, memory widget, bars under Android apps, Wi-Fi list, calls, SMS and GPS.

Known limits: calls use the phone's own call screen. Only SMS that arrive after the first start are shown, and none are deleted from Android. Android apps inside cheipOS do not turn with the phone.

The package is now `io.github.ibralyam.cheipos`. Uninstall the old `org.cheipos.android` app first.

While cheipOS is open it may turn Location on to search for Wi-Fi and Bluetooth. Leaving it puts Bluetooth and Location back as they were.

## Security

This app runs scripts as root. Review `android/scripts/` before using it.

- The cheipOS shell runs as a regular user (UID 7777), not root.
- The shell runs as an unprivileged user with `no_new_privs`, so it cannot write to `/sys`.
- `/dev` inside the chroot does not expose input, audio, GPU, or storage devices.
- Mounts are created in a private namespace so they are not visible to the Android system.

## Uninstalling

Uninstalling leaves `/data/local/cheipos` until cheipOS is installed again; that new install deletes it, together with the apps inside. To delete it now (reboot first):

```sh
su -c 'rm -rf /data/local/cheipos; pm uninstall io.github.ibralyam.cheipos.apps'
```

## Troubleshooting

Collect logs with:

```sh
adb logcat -s CheipOS
```

Include these logs, device model, Android version, and root method when reporting issues.

## License and credits

cheipOS is developed by [Cheip Studio](https://github.com/cheipstudio-cmyk) and licensed under GPL-3.0-or-later. This project is an unofficial derivative and uses the same license.
## Android and Linux apps

Android apps live inside the **engine**, a second APK (`io.github.ibralyam.cheipos.apps`) that cheipOS installs by itself. It has no launcher icon. Apps from the Store are stored inside it and are not installed on the phone. The engine is [Black's BlackBox](https://github.com/Black00Z/Blacks-BlackBox) (Apache-2.0) at a fixed commit, with its crash log upload removed (`engine/build.sh`).

The engine is separate because Android apps inside it share its user id. **Do not grant root to "cheipOS apps"**, or every app inside gets root.

| Action | How |
|---|---|
| Store: Android app | installed inside the engine |
| Open an Android app | inside the cheipOS window, on a virtual display |
| Store: Linux app | `apk` in the chroot, curated list only |
| Sound from cheipOS and Linux apps | PulseAudio pipe, played by the app |
| Wi-Fi, mobile data, Bluetooth, airplane mode, torch | the phone's own switches |
| Wi-Fi networks, Bluetooth devices | listed, joined and paired through Android |
| Pictures, DCIM, Movies, Music, Documents, Downloads | the phone's own folders, shared with cheipOS and its Linux apps |

`broker.sh` (root) answers the shell with a fixed list of actions. If something fails, send `Download/cheipos-diag.log`, and `Download/cheipos-apps.log` for an Android app that stays blank.

Earlier versions made a work profile named `CheipOS`. It is no longer used. Find it with `su -c 'pm list users'`, then remove it with `su -c 'pm remove-user <id>'` (its apps and data are deleted).
