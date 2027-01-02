#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=dev.mishakov.podcastprototype
dest="$RUNNER_TEMP/castflow-native-compact/ac022"
mkdir -p "$dest"
adb install --no-incremental -r app/build/outputs/apk/debug/app-debug.apk
adb install --no-incremental -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear "$pkg" | grep -F Success
# This fixture exercises identity and playback, not the Android permission sheet.
# Permission-denied and granted notification paths are independently covered.
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
adb shell wm density 160
adb shell wm size 430x900
adb shell cmd uimode night yes
adb logcat -v brief -s CastflowIdentityProbe:I '*:S' > "$dest/stages.txt" &
log_pid=$!
trap 'kill "$log_pid" 2>/dev/null || true; timeout 15s adb shell wm size reset; timeout 15s adb shell wm density reset; timeout 15s adb shell cmd uimode night auto' EXIT
# Fail with stage logs instead of allowing a stuck instrumentation call to consume the job.
if ! timeout --kill-after=10s 6m adb shell am instrument -w -e identityFixture true -e class 'dev.mishakov.podcastprototype.EpisodeIdentityDeviceTest#actualFeedRefreshPreservesDownloadedAliasesAndPlayer' "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$dest/diagnostics.txt"; then
  cat "$dest/stages.txt"
  timeout 30s adb logcat -d -t 400 > "$dest/logcat-tail.txt" || true
  exit 1
fi
cat "$dest/stages.txt"
grep -F 'OK (1 test)' "$dest/diagnostics.txt"
for shot in before after recreated explicit-delete; do
  adb pull "/sdcard/Android/data/$pkg/files/ac022-identity/$shot.png" "$dest/$shot.png"
  test -s "$dest/$shot.png"
done
