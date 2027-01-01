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
# a second display, like the window inside cheipOS
adb shell settings put global overlay_display_devices 720x1280/320
sleep 5
d=$(adb shell dumpsys display | grep -oE 'mDisplayId=[0-9]+' | grep -v '=0$' | head -1 | cut -d= -f2)
echo "--- display ${d:-0}"
adb logcat -G 8M
adb logcat -c
adb shell am start -W --display "${d:-0}" -n org.cheipos.android.apps/.Open --es pkg "$3"
sleep 40
adb exec-out screencap -p > "$out/default.png"
adb shell dumpsys activity activities > "$out/activities.txt"
adb logcat -d > "$out/logcat.txt"
echo '--- on screen'
grep -E 'mResumedActivity|topResumedActivity|ResumedActivity:|\* Hist' "$out/activities.txt" | head -20
echo '--- problems'
grep -E 'FATAL|AndroidRuntime|SecurityException|Permission Denial|ActivityTaskManager: |Open|ActivityStack|Fatal signal|has died' "$out/logcat.txt" | head -150
echo '--- crashes inside apps'
# warnings and errors of the engine's own processes, stacks included
for p in $(grep -oE 'Start proc [0-9]+:org\.cheipos\.android\.apps' "$out/logcat.txt" | grep -oE '[0-9]+' | sort -u | head -8); do
  echo "--- pid $p"
  awk -v p="$p" '$3 == p && !/hidden method|OpenGL|Davey/' "$out/logcat.txt" |
    grep -E -A45 'SecurityException|FATAL|ACRA|does not belong|Fatal signal' | cut -c32-330 | head -120
done

# Aurora Store opened blank on a phone: put it inside too and look
echo '=== Aurora Store'
v=$(curl -fsS https://f-droid.org/api/v1/packages/com.aurora.store | grep -oE '"suggestedVersionCode":[0-9]+' | grep -oE '[0-9]+')
if curl -fsSL -o "$out/aurora.apk" "https://f-droid.org/repo/com.aurora.store_$v.apk"; then
	adb exec-in content write --uri $C/apk < "$out/aurora.apk"
	rm "$out/aurora.apk"
	adb shell content call --uri $C --method install
	adb shell am force-stop org.cheipos.android.apps
	adb logcat -c
	adb shell am start -W --display "${d:-0}" -n org.cheipos.android.apps/.Open --es pkg com.aurora.store
	sleep 40
	adb logcat -d > "$out/aurora.txt"
	adb shell dumpsys activity activities | grep -E 'ResumedActivity|\* Hist' | head -8
	grep -E -A30 'FATAL|SecurityException|does not belong|Fatal signal|ACRA' "$out/aurora.txt" | cut -c32-330 | head -120
fi
