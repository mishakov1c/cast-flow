#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=dev.mishakov.podcastprototype
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb install --no-incremental app/build/outputs/apk/debug/app-debug.apk
adb install --no-incremental -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
trap 'adb shell wm size reset; adb shell wm density reset; adb shell cmd uimode night auto' EXIT
dest="$RUNNER_TEMP/castflow-native-compact"
mkdir -p "$dest"
for mode in narrow wide; do
  adb shell pm clear "$pkg" | grep -F Success
  adb shell wm density 160
  if [[ "$mode" == narrow ]]; then
    adb shell wm size 320x720
    adb shell cmd uimode night yes
    variant=narrow-dark-320dp
  else
    adb shell wm size 430x900
    adb shell cmd uimode night no
    variant=wide-light-430dp
  fi
  echo "Capturing $variant"
  adb shell am instrument -w -e compactVariant "$variant" -e class dev.mishakov.podcastprototype.CompactUiDeviceScreenshots "$runner" | tee "$dest/$mode.txt"
  grep -F 'OK (1 test)' "$dest/$mode.txt"
  adb pull "/sdcard/Android/data/$pkg/files/castflow-compact-screens/" "$dest/$mode"
  test "$(find "$dest/$mode" -name "$mode-*.png" | wc -l)" -eq 17
  for shot in downloads-sort podcast-search feed-search episode-menu episode-details full-player player-description player-speed; do
    test -n "$(find "$dest/$mode" -name "$mode-*-$shot.png" -size +0c -print -quit)"
  done
  adb shell pm clear "$pkg" | grep -F Success
  adb shell am instrument -w -e compactVariant "$variant" -e class dev.mishakov.podcastprototype.CatalogDeviceScreenshots "$runner" | tee "$dest/$mode-catalog.txt"
  grep -F 'OK (1 test)' "$dest/$mode-catalog.txt"
  adb pull "/sdcard/Android/data/$pkg/files/castflow-catalog-screens/" "$dest/$mode/catalog"
  test "$(find "$dest/$mode/catalog" -name "$mode-*.png" | wc -l)" -eq 10
  for shot in popular-subscription countries category search detail subscribed-detail subscribed-search empty error cache-stale; do
    test -n "$(find "$dest/$mode/catalog" -name "$mode-*-$shot.png" -size +0c -print -quit)"
  done
done
