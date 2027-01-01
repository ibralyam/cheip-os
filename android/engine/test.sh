#!/bin/sh
# On an emulator: install the engine, put an app inside, open it, keep the proof.
# $1 = engine.apk, $2 = a test app, $3 = its package, $4 = output folder
C=content://org.cheipos.android.apps.control
out=$4
mkdir -p "$out"
adb install -r -g --bypass-low-target-sdk-block "$1"
adb shell appops set org.cheipos.android.apps MANAGE_EXTERNAL_STORAGE allow
adb exec-in content write --uri $C/apk < "$2"
adb shell content call --uri $C --method install
adb shell content read --uri $C/apps
adb logcat -c
adb shell am start -W -n org.cheipos.android.apps/.Open --es pkg "$3"
sleep 40
adb exec-out screencap -p > "$out/default.png"
adb shell dumpsys activity activities > "$out/activities.txt"
adb logcat -d > "$out/logcat.txt"
echo '--- on screen'
grep -E 'mResumedActivity|topResumedActivity|ResumedActivity:|\* Hist' "$out/activities.txt" | head -20
echo '--- problems'
grep -E 'FATAL|AndroidRuntime|SecurityException|Permission Denial|ActivityTaskManager: |Open|ActivityStack|Fatal signal|has died' "$out/logcat.txt" | head -150
