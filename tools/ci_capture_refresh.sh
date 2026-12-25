#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=dev.mishakov.podcastprototype
dest="$RUNNER_TEMP/castflow-refresh/candidate"
mkdir -p "$dest"
adb install --no-incremental -r app/build/outputs/apk/debug/app-debug.apk
adb install --no-incremental -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear "$pkg" | grep -F Success
adb shell wm density 160
adb shell wm size 320x760
adb shell cmd uimode night yes
trap 'adb shell wm size reset; adb shell wm density reset; adb shell cmd uimode night auto' EXIT
adb shell am instrument -w -e class 'dev.mishakov.podcastprototype.ManualRefreshDeviceTest#actualFeedRefreshParallelConditionalCancelAndRetry' "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$dest/diagnostics.txt"
grep -F 'OK (1 test)' "$dest/diagnostics.txt"
for shot in progress-dark partial-dark unchanged-dark canceled-dark; do
    adb pull "/sdcard/Android/data/$pkg/files/ac020-refresh/$shot.png" "$dest/$shot.png"
    test -s "$dest/$shot.png"
done
adb pull "/sdcard/Android/data/$pkg/files/ac020-refresh/metrics.csv" "$dest/metrics.csv"
test -s "$dest/metrics.csv"
