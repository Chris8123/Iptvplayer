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
n=0
shot() { n=$((n+1)); adb exec-out screencap -p > "$out/$(printf %02d $n)-$1.png"; }
key() { adb shell input keyevent "$1"; sleep "${2:-1.5}"; }
tap() { adb shell input tap "$1" "$2"; sleep 1.5; }
shot start
tap 1300 408
rest="$TEST_M3U_URL"
while [ -n "$rest" ]; do
  adb shell input text "${rest:0:12}"
  rest="${rest:12}"
  sleep 0.7
done
sleep 1
dump() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*"' | head -40; }
dump > "$out/ui-url-eingegeben.txt" || true
key KEYCODE_BACK
shot url-eingegeben
tap 868 528
sleep 45
shot nach-import
dump > "$out/ui-nach-import.txt" || true
fdump() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb shell cat /sdcard/ui.xml | grep -o '<node[^>]*focused="true"[^>]*>' | grep -o 'class="[^"]*"\|bounds="[^"]*"\|text="[^"]*"' | tr '\n' ' '; echo; }
fdump > "$out/fokus-0-start.txt"
key KEYCODE_DPAD_DOWN
fdump > "$out/fokus-1-nach-down-1.txt"
shot nach-down-1
key KEYCODE_DPAD_DOWN
fdump > "$out/fokus-2-nach-down-2.txt"
shot senderliste-fokus
key KEYCODE_DPAD_RIGHT
fdump > "$out/fokus-3-nach-right.txt"
shot kanalliste-fokus
key KEYCODE_DPAD_CENTER 25
shot player-erste-wiedergabe
key KEYCODE_DPAD_UP 8
shot player-nach-umschalten
key KEYCODE_INFO 2
shot player-info
key KEYCODE_BACK 2
shot player-nach-zurueck-1
key KEYCODE_BACK 2
shot player-nach-zurueck-2
key KEYCODE_GUIDE 5
shot guide
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_RIGHT
shot guide-fokus
key KEYCODE_BACK 2
shot nach-guide
key KEYCODE_MENU 3
shot einstellungen
for i in 1 2 3; do key KEYCODE_DPAD_DOWN; done
shot einstellungen-fokus
key KEYCODE_DPAD_CENTER 2
shot einstellungen-untermenue
key KEYCODE_BACK 2
shot einstellungen-zurueck-1
key KEYCODE_BACK 2
shot ende
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" > "$out/focus.txt" || true
adb logcat -d -b crash > "$out/crash.txt" 2>&1 || true
adb logcat -d -s AndroidRuntime:E > "$out/runtime.txt" 2>&1 || true
pid=$(adb shell pidof de.iptvplayer.app || true)
echo "pid=$pid" > "$out/alive.txt"
[ -n "$pid" ]
