#!/usr/bin/env bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
pkg=dev.mishakov.podcastprototype
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb install --no-incremental app/build/outputs/apk/debug/app-debug.apk
adb install --no-incremental -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
font_original="$(adb shell settings get system font_scale | tr -d '\r')"
restore_ui() {
  adb shell wm size reset; adb shell wm density reset; adb shell cmd uimode night auto
  if [[ "$font_original" == null || -z "$font_original" ]]; then adb shell settings delete system font_scale; else adb shell settings put system font_scale "$font_original"; fi
}
trap restore_ui EXIT
adb shell settings put system font_scale 1.0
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
done

# Catalog: full real UI acceptance at both widths and both system themes; original tests retained above.
for mode in narrow wide narrow-light wide-dark; do
  adb shell wm density 160
  if [[ "$mode" == narrow || "$mode" == narrow-light ]]; then
    adb shell wm size 320x720; width=320
  else
    adb shell wm size 430x900; width=430
  fi
  if [[ "$mode" == narrow || "$mode" == wide-dark ]]; then
    adb shell cmd uimode night yes; theme=dark
  else
    adb shell cmd uimode night no; theme=light
  fi
  variant="$([[ $width == 320 ]] && echo narrow || echo wide)-$theme-${width}dp"
  adb shell pm clear "$pkg" | grep -F Success
  adb shell am instrument -w -e compactVariant "$variant" -e class 'dev.mishakov.podcastprototype.CatalogDeviceScreenshots#captureCatalog' "$runner" | tee "$dest/$mode-catalog.txt"
  grep -F 'OK (1 test)' "$dest/$mode-catalog.txt"
  mkdir -p "$dest/$mode"
  adb pull "/sdcard/Android/data/$pkg/files/castflow-catalog-screens/" "$dest/$mode/catalog"
  test "$(find "$dest/$mode/catalog" -name "$mode-*.png" | wc -l)" -eq 10
  for shot in popular-subscription countries category search detail subscribed-detail subscribed-search empty error cache-stale; do
    test -n "$(find "$dest/$mode/catalog" -name "$mode-*-$shot.png" -size +0c -print -quit)"
  done
done

# Separate gesture/coordinate probe: actual edge taps, long selected category, compact CTA in each state.
for variant in narrow-dark-320dp narrow-light-320dp wide-dark-430dp wide-light-430dp narrow-dark-large-320dp wide-light-large-430dp; do
  adb shell wm density 160
  if [[ "$variant" == narrow* ]]; then adb shell wm size 320x760; else adb shell wm size 430x900; fi
  if [[ "$variant" == *-dark-* ]]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
  if [[ "$variant" == *-large-* ]]; then adb shell settings put system font_scale 1.8; expected_screens=4; else adb shell settings put system font_scale 1.0; expected_screens=2; fi
  adb shell pm clear "$pkg" | grep -F Success
  adb shell am instrument -w -e compactVariant "$variant" -e class 'dev.mishakov.podcastprototype.CatalogDeviceScreenshots#compactGeometryAndTouch' "$runner" | tee "$dest/$variant-geometry.txt"
  grep -F 'OK (1 test)' "$dest/$variant-geometry.txt"
  mkdir -p "$dest/$variant-geometry"
  adb pull "/sdcard/Android/data/$pkg/files/castflow-catalog-screens/" "$dest/$variant-geometry"
  test "$(find "$dest/$variant-geometry" -name "$variant-*.png" | wc -l)" -eq "$expected_screens"
  grep -R -F 'PASS actual edge taps, long category, both CTAs, direct + and distinct row navigation' "$dest/$variant-geometry" --include='*-geometry.txt'
done
