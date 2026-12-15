#!/usr/bin/env bash
# Synthetic emulator CI only. Uses the exact APKs built by this job.
set -euo pipefail
: "${RUNNER_TEMP:?}"
: "${AC_PLAYBACK_SDK:?}"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = '1'
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = "$AC_PLAYBACK_SDK"
out="$RUNNER_TEMP/background"
mkdir -p "$out"
cleanup() {
    adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
    adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
    adb logcat -d -b crash > "$out/crash.txt" 2>&1 || true
    adb logcat -d -b main -b system -t 800 2>&1 |
        grep -Ei 'ForegroundService|Castflow|podcastprototype|Permission Denial|ActivityManager.*(foreground|background)'         > "$out/foreground-diagnostics.txt" || true
    adb shell dumpsys media_session > "$out/media-session.txt" 2>&1 || true
}
trap cleanup EXIT
adb logcat -b crash -c
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Start unlocked. Do not set "stay awake"; dark-screen behavior is under test.
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell am instrument -w -r -e class dev.mishakov.podcastprototype.BackgroundPlaybackTest \
    dev.mishakov.podcastprototype.test/androidx.test.runner.AndroidJUnitRunner | tee "$out/device.txt"
grep -F 'OK (2 tests)' "$out/device.txt"
grep -F 'test=networkPlaybackSurvivesHomeSleepAndSystemControls' "$out/device.txt"
grep -F 'test=offlinePlaybackSurvivesDestroyedActivityAtSelectedSpeed' "$out/device.txt"
echo "PASS playback actually advances on Android API $AC_PLAYBACK_SDK after Home/screen off and Activity teardown."
