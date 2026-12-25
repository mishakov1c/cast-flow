#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=dev.mishakov.podcastprototype
dest="$RUNNER_TEMP/castflow-native-compact/ac021"
mkdir -p "$dest"
adb install --no-incremental -r app/build/outputs/apk/debug/app-debug.apk
adb install --no-incremental -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
font_original="$(adb shell settings get system font_scale | tr -d '\r')"
restore_ui() {
  adb shell wm size reset; adb shell wm density reset; adb shell cmd uimode night auto
  if [[ "$font_original" == null || -z "$font_original" ]]; then adb shell settings delete system font_scale; else adb shell settings put system font_scale "$font_original"; fi
}
trap restore_ui EXIT
for variant in 320-dark 320-light 430-dark 430-light 320-dark-large; do
  adb shell pm clear "$pkg" | grep -F Success
  adb shell wm density 160
  if [[ "$variant" == 320* ]]; then adb shell wm size 320x760; else adb shell wm size 430x900; fi
  if [[ "$variant" == *dark* ]]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
  if [[ "$variant" == *large ]]; then adb shell settings put system font_scale 1.8; else adb shell settings put system font_scale 1.0; fi
  adb shell am instrument -w -e episodeVariant "$variant" -e class 'dev.mishakov.podcastprototype.EpisodeDownloadDeviceTest#actualEpisodeActionsAndNativeScreens' "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$dest/$variant-diagnostics.txt"
  grep -F 'OK (1 test)' "$dest/$variant-diagnostics.txt"
  for state in none queued progress failed unknown ready deleted mini-paused; do
    adb pull "/sdcard/Android/data/$pkg/files/ac021-episode-screens/$variant-$state.png" "$dest/$variant-$state.png"
    test -s "$dest/$variant-$state.png"
  done
done
