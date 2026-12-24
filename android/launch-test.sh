#!/bin/bash
# Opens each entry point on an emulator and fails if the app crashes.
set -u; mkdir -p /tmp/shots; P=app.flash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk; adb logcat -c
shot() { sleep "${2:-4}"; adb exec-out screencap -p > "/tmp/shots/$1.png"; }
adb shell am start -W -n $P/.MainActivity; shot 1-open 6
for x in BLUETOOTH_SCAN BLUETOOTH_CONNECT NEARBY_WIFI_DEVICES POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$x; done
adb shell dumpsys deviceidle whitelist +$P
adb shell am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT hello -n $P/.SendActivity; shot 2-share-unpaired
W=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); H=${W#*x}; W=${W%x*}
adb shell input tap $((W/2)) $((H*93/100)); shot 3-look-for-mac 5
adb shell am broadcast -n $P/.WakeReceiver; adb shell am force-stop $P; adb shell am start -W -n $P/.MainActivity; shot 4-reopened
echo "SHARE TARGETS:"; adb shell cmd package query-activities --brief -a android.intent.action.SEND -t image/png | grep $P
echo "TEXT MENU:"; adb shell cmd package query-activities --brief -a android.intent.action.PROCESS_TEXT -t text/plain | grep $P
echo "NOTIFICATIONS WHILE IDLE: $(adb shell dumpsys notification --noredact | grep -c "pkg=$P ")"
if adb logcat -d -b crash | grep -A25 "FATAL EXCEPTION"; then echo "CRASHED"; exit 1; fi
echo "LAUNCH PASS"
