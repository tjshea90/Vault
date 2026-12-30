#!/usr/bin/env bash
# Runs the on-device test classes one at a time on the emulator (CI). A class that hangs is stopped after
# 4 minutes, and the app's threads are printed so the hang can be found. Exits non-zero on any failure.
# Only some of them: name the classes, "device_tests.sh EditTest FileStoreTest".
set -u
PKG=com.tjshea.vault
fail=0
[ $# -gt 0 ] || set -- OnDeviceTest SafStoreTest TapToOpenTest CleanCloseTest EncryptedFoldersTest FileStoreTest DataSafetyDeviceTest EditTest
for C in "$@"; do
  echo "::group::$C"
  if [ "$C" = FileStoreTest ]; then
    # Direct storage access, as Tj allows it on the tablet (asked once by the app).
    adb shell pm grant $PKG android.permission.READ_EXTERNAL_STORAGE
    adb shell pm grant $PKG android.permission.WRITE_EXTERNAL_STORAGE
  fi
  out=$(timeout 240 adb shell am instrument -w -e class "$PKG.$C" "$PKG.test/androidx.test.runner.AndroidJUnitRunner" 2>&1)
  rc=$?
  echo "$out"
  echo "::endgroup::"
  if [ $rc -eq 124 ]; then
    echo "::error::$C did not finish within 4 minutes; the app's threads follow"
    pid=$(adb shell pidof $PKG | tr -d '\r')
    adb root >/dev/null 2>&1; sleep 3
    [ -n "$pid" ] && adb shell kill -3 "$pid"; sleep 5
    adb shell 'cat /data/anr/traces.txt 2>/dev/null || cat /data/anr/* 2>/dev/null' | head -600
    adb logcat -d -t 300 | grep -iE "vault|AndroidRuntime|TestRunner" | tail -120
    adb shell am force-stop $PKG
    fail=1
  elif ! echo "$out" | grep -q "^OK ("; then
    adb logcat -d -s TestEditor VaultSpeed | tail -80
    echo "::error::$C failed"
    adb logcat -d -t 400 | grep -iE "AndroidRuntime|TestRunner" | tail -80
    echo "--- app log ---"
    adb logcat -d -t 3000 | grep -iE " Vault|vault|appfuse|FuseAppLoop|BitmapFactory|PdfRenderer|System.err" | grep -viE "TestRunner" | tail -150
    fail=1
  fi
done
exit $fail
