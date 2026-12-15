#!/usr/bin/env bash
# GitHub Actions / isolated Android emulator only. Never touches a user device or the owner key.
set -euo pipefail
: "${ANDROID_HOME:?}"
: "${RUNNER_TEMP:?}"
test "${GITHUB_ACTIONS:-}" = 'true'
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = '1'
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = '35'
package=dev.mishakov.podcastprototype
beta=dev.mishakov.awesomecast
previous="$RUNNER_TEMP/accepted-beta/AwesomeCast-0.2.0-beta.1.apk"
candidate=app/build/outputs/apk/debug/app-debug.apk
debug_test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
build_tools="$ANDROID_HOME/build-tools/36.0.0"
signer="$build_tools/apksigner"
proof="$RUNNER_TEMP/upgrade-proof"
mkdir -p "$proof"

cert() { "$signer" verify --print-certs "$1" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ { print $NF }'; }
echo "b8df513782ce8c3a8ec0fa0a3085febd9479c2f26bca66f05622f502d2e96173  $previous" | sha256sum -c
test "$(cert "$previous")" = '8e20355cddd97b21df3379883efc3fa0e153c1a93999f2c32c970fa73ef34ab1'
"$build_tools/aapt2" dump badging "$previous" > "$proof/previous-diagnostics.txt"
grep -F "package: name='$beta' versionCode='3' versionName='0.2.0-beta.1'" "$proof/previous-diagnostics.txt"

wake() {
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
}
probe() {
    local target="$1" case_name="$2" argument="$3" report="$4"
    wake
    if ! timeout 85s adb shell am instrument -w \
        -e class "dev.mishakov.podcastprototype.$case_name" \
        -e "$argument" true "$target.test/androidx.test.runner.AndroidJUnitRunner" > "$proof/$report-diagnostics.txt" ||
        ! grep -F 'OK (1 test)' "$proof/$report-diagnostics.txt"; then
        cat "$proof/$report-diagnostics.txt"
        adb logcat -d -b crash > "$proof/$report-crash-diagnostics.txt" 2>&1 || true
        exit 1
    fi
    cat "$proof/$report-diagnostics.txt"
}

# Keep the independent Java v1 schema regression without requiring the current
# project's read-only token to access an expired artifact in a different repo.
# Seed a disposable v1 file and open it through the installed debug launcher.
test "$(cert "$candidate")" = "$(cert "$debug_test")"
adb install --no-incremental -r "$candidate"
adb install --no-incremental -r -t "$debug_test"
adb shell pm clear "$package" | grep -F Success
python3 - "$proof/fixture.db" <<'PY'
import sqlite3
import sys

with sqlite3.connect(sys.argv[1]) as db:
    db.executescript("""
    PRAGMA user_version=1;
    CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL);
    CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE,
        audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL,
        lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(channel, audio));
    INSERT INTO podcasts VALUES('https://example.invalid/fixture.xml', 'CI Migration');
    INSERT INTO episodes VALUES('https://example.invalid/fixture.xml',
        'https://example.invalid/fixture.wav','CI PCM',30,1700000000000,8765,1700000001000);
    """)
PY
adb shell run-as "$package" mkdir -p no_backup
adb shell -T "run-as $package sh -c 'cat > no_backup/subscriptions.db'" < "$proof/fixture.db"
probe "$package" 'UpgradeLaunchProbe#opensTheSeededSubscription' upgradeFixture legacy-schema
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/after.db"
python3 - "$proof/after.db" <<'PY'
import pathlib
import sqlite3
import sys

with sqlite3.connect(pathlib.Path(sys.argv[1]).as_uri() + '?mode=ro', uri=True) as db:
    assert db.execute('PRAGMA user_version').fetchone() == (4,)
    assert db.execute('PRAGMA quick_check').fetchone() == ('ok',)
    assert db.execute('SELECT name,artwork FROM podcasts').fetchall() == [('CI Migration', '')]
    assert db.execute('SELECT name,lastMs,touched,description,listened,artwork FROM episodes').fetchall() == [
        ('CI PCM', 8765, 1700000001000, '', 0, '')
    ]
print('PASS installed launcher reads the historical v1 schema and migrates position without losing data.')
PY

# Prove the current release identity by running both real APK cores with a
# shared disposable signer; do not store credentials or the CI key in GitHub.
umask 077
key_dir="$(mktemp -d "$RUNNER_TEMP/castflow-ci-sign.XXXXXX")"
trap 'rm -rf "$key_dir"' EXIT
export AC_TEST_KEY_PASSWORD
AC_TEST_KEY_PASSWORD="$(openssl rand -hex 24)"
keytool -genkeypair -storetype PKCS12 -keystore "$key_dir/test.p12" \
    -alias upgrade-fixture -keyalg RSA -keysize 2048 -validity 2 \
    -dname 'CN=Castflow disposable CI' -storepass:env AC_TEST_KEY_PASSWORD
sign_fixture() {
    "$signer" sign --ks "$key_dir/test.p12" --ks-key-alias upgrade-fixture \
        --ks-pass env:AC_TEST_KEY_PASSWORD --out "$2" "$1"
}
sign_fixture "$previous" "$proof/prior-fixture.apk"
sign_fixture "$unsigned" "$proof/current-fixture.apk"
sign_fixture app/build-ci-beta-probe/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$proof/beta-probe.apk"
test "$(cert "$proof/prior-fixture.apk")" = "$(cert "$proof/current-fixture.apk")"
test "$(cert "$proof/beta-probe.apk")" = "$(cert "$proof/current-fixture.apk")"
test "$(cert "$previous")" != "$(cert "$proof/current-fixture.apk")"

# The old signed user build and the candidate must have the same application
# ID. Android must reject a mismatched-signer update, not install a second app.
adb install --no-incremental "$previous"
incompatible="$(adb install --no-incremental -r "$proof/current-fixture.apk" 2>&1 || true)"
printf '%s\n' "$incompatible" | grep -F 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'
adb uninstall "$beta" >/dev/null

# Fresh release opens a clean profile instead of importing the separate debug package.
adb install --no-incremental "$proof/current-fixture.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
probe "$beta" 'BetaLaunchProbe#actualReleaseOpensASeparateEmptyLibrary' upgradeFixture separate-profile
adb uninstall "$beta.test" >/dev/null
adb uninstall "$beta" >/dev/null

# Install the exact previous code (re-signed only on this disposable emulator),
# create a synthetic download and position through its app code, and update in place.
adb install --no-incremental "$proof/prior-fixture.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
probe "$beta" 'PublishedBetaUpgradeProbe#prepareOnActualPreviousBeta' publishedBetaFixture beta1-seeded
adb install --no-incremental -r "$proof/current-fixture.apk"
probe "$beta" 'PublishedBetaUpgradeProbe#updateRetainsOfflineBytesPositionAndSpeedWithoutAutoplay' publishedBetaFixture beta1-upgraded

# The other package, its storage and the synthetic legacy profile still exist independently.
adb shell pm path "$package" | grep -F 'package:'
adb shell pm path "$beta" | grep -F 'package:'
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/debug-unchanged.db"
cmp "$proof/after.db" "$proof/debug-unchanged.db"
echo 'PASS same-ID beta.1 upgrade retained private audio bytes, subscription, position and speed; playback stays off until tapped.'
adb uninstall "$beta.test" >/dev/null
adb uninstall "$beta" >/dev/null
adb uninstall "$package.test" >/dev/null
adb uninstall "$package" >/dev/null
