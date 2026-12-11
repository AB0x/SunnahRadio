#!/usr/bin/env bash
# Runs inside the booted emulator job. Plays a local HLS stream, records (muted for part of it), stops.
set -x
APK="$1"; OUT=out; PKG=com.ab0x.sunnahradio
mkdir -p $OUT
adb install -r "$APK" || exit 1
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
adb logcat -c
adb shell am start -n $PKG/.MainActivity --es test_url http://10.0.2.2:8765/live.m3u8 --ez test_record true
sleep 25
adb exec-out screencap -p > $OUT/1_playing.png
adb shell am start -n $PKG/.MainActivity --ez test_mute true
sleep 25
adb exec-out screencap -p > $OUT/2_muted_recording.png
adb shell am start -n $PKG/.MainActivity --ez test_stop true
sleep 10
adb exec-out screencap -p > $OUT/3_stopped.png
adb logcat -d > $OUT/logcat.txt
adb pull /sdcard/Android/data/$PKG/files/sunnahradio.log $OUT/ || true
adb shell ls -l /sdcard/Music/SunnahRadio/ || true
adb pull /sdcard/Music/SunnahRadio $OUT/rec || true
exit 0
