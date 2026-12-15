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
adb install "$previous"
if [ "$old_cert" != "$new_cert" ]; then
    incompatible="$(adb install -r "$candidate" 2>&1 || true)"
    printf '%s\n' "$incompatible" | grep -F 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'
    echo "Different signers correctly blocked installing on top of the accepted APK."
    adb uninstall "$package" > /dev/null
    # Use the current workflow's disposable debug certificate for the migration fixture only.
    "$signer" sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
        --ks-pass pass:android --key-pass pass:android --out "$proof/prior-fixture.apk" "$previous"
    test "$(cert "$proof/prior-fixture.apk")" = "$new_cert"
    adb install "$proof/prior-fixture.apk"
fi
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
assert_ui() {
    adb shell am start -W -n "$package/.MainActivity"
    for n in $(seq 1 10); do
        if adb shell uiautomator dump /sdcard/awesomecast-fixture.xml >/dev/null 2>&1 &&
            adb shell cat /sdcard/awesomecast-fixture.xml | grep -F 'CI Migration' >/dev/null; then
            return
        fi
        sleep 1
    done
    return 1
}
adb shell dumpsys package "$package" | grep -F 'versionName=0.1.1-kotlin-test'
assert_ui
adb install -r "$candidate"
adb shell dumpsys package "$package" | grep -F 'versionName=0.2.0-beta.1'
assert_ui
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
# The new beta must not replace the user's previous signed debug installation.
adb uninstall "$package" >/dev/null
adb install "$previous"
adb shell run-as "$package" mkdir -p no_backup
adb shell -T "run-as $package sh -c 'cat > no_backup/subscriptions.db'" < "$proof/fixture.db"
assert_ui
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/original-before-beta.db"
beta="dev.mishakov.awesomecast"
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
"$signer" sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$proof/disposable-beta.apk" "$unsigned"
test "$(cert "$proof/disposable-beta.apk")" = "$new_cert"
adb install "$proof/disposable-beta.apk"
adb shell pm path "$package"
adb shell pm path "$beta"
adb shell am start -W -n "$beta/dev.mishakov.podcastprototype.MainActivity"
for n in $(seq 1 10); do
    if adb shell uiautomator dump /sdcard/awesomecast-fixture.xml >/dev/null 2>&1 &&
        adb shell cat /sdcard/awesomecast-fixture.xml | grep -F 'Ссылка на RSS' >/dev/null; then
        echo 'PASS separate beta launches with a new private profile.'
        launched=1
        break
    fi
    sleep 1
done
test "${launched:-0}" = 1
assert_ui
adb shell am force-stop "$package"
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/original-after-beta.db"
cmp "$proof/original-before-beta.db" "$proof/original-after-beta.db"
echo 'PASS the original signed prototype and its private DB are unchanged by the separate beta.'
adb shell rm -f /sdcard/awesomecast-fixture.xml
adb uninstall "$beta" >/dev/null
adb uninstall "$package" >/dev/null
