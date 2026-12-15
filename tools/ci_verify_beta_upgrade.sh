#!/usr/bin/env bash
# GitHub Actions only; this never signs a release or attaches a user's phone.
set -euo pipefail
: "${ANDROID_HOME:?}"
: "${RUNNER_TEMP:?}"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = "1"
package=dev.mishakov.podcastprototype
previous="$RUNNER_TEMP/accepted/AwesomeCast-0.1.1-kotlin-test.apk"
candidate=app/build/outputs/apk/debug/app-debug.apk
signer="$ANDROID_HOME/build-tools/36.0.0/apksigner"
proof="$RUNNER_TEMP/upgrade-proof"
mkdir -p "$proof"
echo "a655855a9eb6434ec82c781d73ec290504096bf92cf1186877f195afcd74e9da  $previous" | sha256sum -c
cert() { "$signer" verify --print-certs "$1" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ { print $NF }'; }
old_cert="$(cert "$previous")"
new_cert="$(cert "$candidate")"
test "$old_cert" = 'bad2acfd7aaef98bb7e7d3880845b81ed3edc7cc5c2ada8e7b58b9d537f5a9f8'
test -n "$new_cert"
adb uninstall "$package.test" >/dev/null 2>&1 || true
if adb shell pm path "$package" | grep -F 'package:' >/dev/null; then adb uninstall "$package" > /dev/null; fi
adb install --no-incremental "$previous"
if [ "$old_cert" != "$new_cert" ]; then
    incompatible="$(adb install --no-incremental -r "$candidate" 2>&1 || true)"
    printf '%s\n' "$incompatible" | grep -F 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'
    echo "Different signers correctly blocked installing on top of the accepted APK."
fi
adb uninstall "$package" > /dev/null

# Same-signer migration on the AVD uses a dedicated, disposable key. Android
# Studio/Gradle can use any path for its own debug key; never assume that path.
umask 077
key_dir="$(mktemp -d "$RUNNER_TEMP/awesomecast-ci-sign.XXXXXX")"
trap 'rm -rf "$key_dir"' EXIT
export AC_TEST_KEY_PASSWORD
AC_TEST_KEY_PASSWORD="$(openssl rand -hex 24)"
keytool -genkeypair -storetype PKCS12 -keystore "$key_dir/test.p12" \
    -alias upgrade-fixture -keyalg RSA -keysize 2048 -validity 2 \
    -dname 'CN=AwesomeCast disposable CI' -storepass:env AC_TEST_KEY_PASSWORD
sign_fixture() {
    "$signer" sign --ks "$key_dir/test.p12" --ks-key-alias upgrade-fixture \
        --ks-pass env:AC_TEST_KEY_PASSWORD --out "$2" "$1"
}
sign_fixture "$previous" "$proof/prior-fixture.apk"
sign_fixture "$candidate" "$proof/current-fixture.apk"
test "$(cert "$proof/prior-fixture.apk")" = "$(cert "$proof/current-fixture.apk")"
sign_fixture app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$proof/probe.apk"
test "$(cert "$proof/probe.apk")" = "$(cert "$proof/current-fixture.apk")"
adb install --no-incremental "$proof/prior-fixture.apk"
adb install --no-incremental -t "$proof/probe.apk"
python3 - "$proof/fixture.db" <<'PY'
import sqlite3
import sys

with sqlite3.connect(sys.argv[1]) as db:
    db.executescript("""
    PRAGMA user_version=1;
    CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL);
    CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE,
        audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL,
        lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(channel, audio));
    INSERT INTO podcasts VALUES('https://example.invalid/fixture.xml', 'CI Migration');
    INSERT INTO episodes VALUES('https://example.invalid/fixture.xml',
        'https://example.invalid/fixture.wav','CI PCM',30,1700000000000,8765,1700000001000);
    """)
PY
adb shell run-as "$package" mkdir -p no_backup
adb shell -T "run-as $package sh -c 'cat > no_backup/subscriptions.db'" < "$proof/fixture.db"
verify_fixture_activity() {
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
    adb shell am instrument -w \
        -e class dev.mishakov.podcastprototype.UpgradeLaunchProbe#opensTheSeededSubscription \
        -e upgradeFixture true \
        "$package.test/androidx.test.runner.AndroidJUnitRunner" > "$proof/upgrade-ui.txt"
    cat "$proof/upgrade-ui.txt"
    grep -F 'OK (1 test)' "$proof/upgrade-ui.txt"
}
open_original() {
    adb shell am start -W -n "$package/.MainActivity" | tee "$proof/original-launch.txt"
    grep -F 'Status: ok' "$proof/original-launch.txt"
    grep -F "$package/.MainActivity" "$proof/original-launch.txt"
}
adb shell dumpsys package "$package" | grep -F 'versionName=0.1.1-kotlin-test'
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/seeded.db"
cmp "$proof/fixture.db" "$proof/seeded.db"
verify_fixture_activity
adb install --no-incremental -r "$proof/current-fixture.apk"
adb shell dumpsys package "$package" | grep -F 'versionName=0.2.0-beta.1'
verify_fixture_activity
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/after.db"
python3 - "$proof/after.db" <<'PY'
import pathlib
import sqlite3
import sys

p = pathlib.Path(sys.argv[1])
with sqlite3.connect(p.as_uri() + '?mode=ro', uri=True) as db:
    assert db.execute('PRAGMA user_version').fetchone() == (2,)
    assert db.execute('PRAGMA quick_check').fetchone() == ('ok',)
    assert db.execute('SELECT name FROM podcasts').fetchall() == [('CI Migration',)]
    assert db.execute('SELECT name,lastMs,touched,description FROM episodes').fetchall() == [
        ('CI PCM',8765,1700000001000,'')
    ]
print('PASS version 1 -> 2 kept subscription, episode, position and touched time after signed APK upgrade.')
PY
beta="dev.mishakov.awesomecast"
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
sign_fixture "$unsigned" "$proof/disposable-beta.apk"
test "$(cert "$proof/disposable-beta.apk")" = "$(cert "$proof/current-fixture.apk")"
adb install --no-incremental "$proof/disposable-beta.apk"
open_beta() {
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
    adb shell am start -W -n "$beta/dev.mishakov.podcastprototype.MainActivity" | tee "$proof/beta-launch.txt"
    grep -F 'Status: ok' "$proof/beta-launch.txt"
    grep -F "$beta/dev.mishakov.podcastprototype.MainActivity" "$proof/beta-launch.txt"
}
# The probe targets the actual non-debuggable beta, signed with the same
# disposable certificate solely in this compatibility fixture.
sign_fixture app/build-ci-beta-probe/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$proof/beta-probe.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
if ! timeout 75s adb shell am instrument -w \
    -e class dev.mishakov.podcastprototype.BetaLaunchProbe \
    -e upgradeFixture true \
    "$beta.test/androidx.test.runner.AndroidJUnitRunner" > "$proof/beta-ui.txt" ||
    ! grep -F 'OK (1 test)' "$proof/beta-ui.txt"; then
    cat "$proof/beta-ui.txt"
    adb logcat -d -b crash > "$proof/beta-crash-diagnostics.txt" 2>&1 || true
    adb shell dumpsys activity activities > "$proof/beta-activity-diagnostics.txt" 2>&1 || true
    exit 1
fi
cat "$proof/beta-ui.txt"
adb uninstall "$beta.test" >/dev/null
echo 'PASS separate beta displays a new private profile.'

# Also prove the previously accepted original signature and package can stay
# installed. Restore a synthetic v1 profile in that exact original.
adb uninstall "$package.test" >/dev/null
adb uninstall "$package" >/dev/null
adb install --no-incremental "$previous"
adb shell run-as "$package" mkdir -p no_backup
adb shell -T "run-as $package sh -c 'cat > no_backup/subscriptions.db'" < "$proof/fixture.db"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/original-before-beta.db"
cmp "$proof/fixture.db" "$proof/original-before-beta.db"
adb shell pm path "$package"
adb shell pm path "$beta"
open_beta
# Compare before the prototype opens SQLite itself. A normal first open can
# change SQLite's header/journal mode without changing any user rows.
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/original-after-beta.db"
cmp "$proof/original-before-beta.db" "$proof/original-after-beta.db"
open_original
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/reopened-original.db"
python3 - "$proof/reopened-original.db" <<'PYDB'
import pathlib
import sqlite3
import sys

with sqlite3.connect(pathlib.Path(sys.argv[1]).as_uri() + '?mode=ro', uri=True) as db:
    assert db.execute('PRAGMA user_version').fetchone() == (1,)
    assert db.execute('PRAGMA quick_check').fetchone() == ('ok',)
    assert db.execute('SELECT name FROM podcasts').fetchall() == [('CI Migration',)]
    assert db.execute('SELECT name,lastMs,touched FROM episodes').fetchall() == [
        ('CI PCM',8765,1700000001000)
    ]
PYDB
echo 'PASS the original signed prototype and its private DB are unchanged by the separate beta.'
adb uninstall "$beta" >/dev/null
adb uninstall "$package" >/dev/null
