#!/usr/bin/env bash
# Gives the apps on an Android 10 emulator the memory a tablet gives them: up to 96 MB each. Google's plain image leaves them at
# 16 MB, less than Android 10 allows on any tablet, and an encrypted folder's password step alone needs 32. Android restarts once.
set -eu
adb root; sleep 3; adb wait-for-device
adb shell 'setprop dalvik.vm.heapgrowthlimit 96m; setprop dalvik.vm.heapsize 256m; stop; setprop sys.boot_completed 0; start'
for _ in $(seq 1 90); do
  sleep 2
  [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && adb shell pm list packages >/dev/null 2>&1 && break
done
sleep 5
adb shell input keyevent 82
echo "memory limit of an app: $(adb shell getprop dalvik.vm.heapgrowthlimit)"
