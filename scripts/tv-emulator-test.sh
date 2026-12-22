#!/usr/bin/env bash
set -u
out=tv-shots
mkdir -p "$out"
apk=$(ls android/app/build/outputs/apk/debug/*.apk | head -1)
adb install -r "$apk"
adb shell pm list features | grep -i leanback > "$out/features.txt" || true
adb shell wm size > "$out/wm.txt"
adb shell cmd package resolve-activity --brief -c android.intent.category.LEANBACK_LAUNCHER de.iptvplayer.app > "$out/leanback-resolve.txt" 2>&1 || true
adb shell monkey -p de.iptvplayer.app -c android.intent.category.LEANBACK_LAUNCHER 1 > "$out/monkey.txt" 2>&1
sleep 15
shot() { adb exec-out screencap -p > "$out/$1.png"; }
key() { adb shell input keyevent "$1"; sleep 1.5; }
shot 01-start
for i in 1 2 3 4; do key KEYCODE_DPAD_DOWN; done
shot 02-fokus-unten
for i in 1 2 3; do key KEYCODE_DPAD_RIGHT; done
shot 03-fokus-rechts
key KEYCODE_DPAD_CENTER
shot 04-ok
key KEYCODE_BACK
shot 05-zurueck
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "$out/focus.txt" || true
adb logcat -d -b crash > "$out/crash.txt" 2>&1 || true
adb logcat -d -s AndroidRuntime:E > "$out/runtime.txt" 2>&1 || true
pidof_out=$(adb shell pidof de.iptvplayer.app || true)
echo "pid=$pidof_out" > "$out/alive.txt"
[ -n "$pidof_out" ]
