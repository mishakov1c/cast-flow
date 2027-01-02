#!/usr/bin/env bash
# GitHub Actions / isolated Android emulator only. Never touches a user device or the owner key.
set -euo pipefail
: "${ANDROID_HOME:?}"
: "${RUNNER_TEMP:?}"
test "${GITHUB_ACTIONS:-}" = 'true'
test "${RUNNER_ENVIRONMENT:-}" = 'github-hosted'
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = '1'
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = '35'
package=dev.mishakov.podcastprototype
beta=dev.mishakov.awesomecast
previous1="$RUNNER_TEMP/accepted-beta/AwesomeCast-0.2.0-beta.1.apk"
previous2="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.2.apk"
previous3="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.3.apk"
previous4="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.4.apk"
previous5="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.5.apk"
previous6="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.6.apk"
previous7="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.7.apk"
previous8="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.8.apk"
previous9="$RUNNER_TEMP/accepted-beta/Castflow-0.2.0-beta.9.apk"
previous10="$RUNNER_TEMP/accepted-beta/Castflow-0.3.0-beta.1.apk"
previous11="$RUNNER_TEMP/accepted-beta/Castflow-0.3.0-beta.2.apk"
previous12="$RUNNER_TEMP/accepted-beta/Castflow-0.3.0.apk"
previous13="$RUNNER_TEMP/accepted-beta/Castflow-0.4.0-beta.1.apk"
previous14="$RUNNER_TEMP/accepted-beta/Castflow-0.4.0-beta.2.apk"
previous15="$RUNNER_TEMP/accepted-beta/Castflow-0.4.0-beta.3.apk"
previous16="$RUNNER_TEMP/accepted-beta/Castflow-0.4.0-beta.4.apk"
previous17="$RUNNER_TEMP/accepted-beta/Castflow-1.0.0.apk"
previous18="$RUNNER_TEMP/accepted-beta/Castflow-1.1.0-beta.1.apk"
previous19="$RUNNER_TEMP/accepted-beta/Castflow-1.2.0-beta.1.apk"
previous20="$RUNNER_TEMP/accepted-beta/Castflow-1.2.0.apk"
previous21="$RUNNER_TEMP/accepted-beta/Castflow-1.2.1-beta.1.apk"
previous22="$RUNNER_TEMP/accepted-beta/Castflow-1.2.1-beta.2.apk"
previous23="$RUNNER_TEMP/accepted-beta/Castflow-1.2.1.apk"
previous24="$RUNNER_TEMP/accepted-beta/Castflow-1.2.2-beta.1.apk"
previous25="$RUNNER_TEMP/accepted-beta/Castflow-1.2.2.apk"
previous26="$RUNNER_TEMP/accepted-beta/Castflow-1.2.3-beta.1.apk"
previous27="$RUNNER_TEMP/accepted-beta/Castflow-1.2.3-beta.2.apk"
previous28="$RUNNER_TEMP/accepted-beta/Castflow-1.2.3.apk"
candidate=app/build/outputs/apk/debug/app-debug.apk
debug_test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
build_tools="$ANDROID_HOME/build-tools/36.0.0"
signer="$build_tools/apksigner"
proof="$RUNNER_TEMP/upgrade-proof"
mkdir -p "$proof"

cert() { "$signer" verify --print-certs "$1" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ { print $NF }'; }
production_fingerprint='8e20355cddd97b21df3379883efc3fa0e153c1a93999f2c32c970fa73ef34ab1'
verify_historical() {
    local apk="$1" version="$2" code="$3" sha="$4"
    printf '%s  %s\n' "$sha" "$apk" | sha256sum -c
    test "$(cert "$apk")" = "$production_fingerprint"
    "$build_tools/aapt2" dump badging "$apk" > "$proof/previous-$code-diagnostics.txt"
    grep -F "package: name='$beta' versionCode='$code' versionName='$version'" "$proof/previous-$code-diagnostics.txt"
}
verify_historical "$previous1" '0.2.0-beta.1' 3 'b8df513782ce8c3a8ec0fa0a3085febd9479c2f26bca66f05622f502d2e96173'
verify_historical "$previous2" '0.2.0-beta.2' 4 '509cc5fa2b8cd8af2af27b3746445c8da4850e2233b19397089723e9619e3cb1'

verify_historical "$previous3" '0.2.0-beta.3' 5 '709525585105c8cc0cddc0bbef6ef6fd9dbc8ebf6a7bfd327c986360fde66cbf'
test "$(wc -c < "$previous3")" -eq 796505

verify_historical "$previous4" '0.2.0-beta.4' 6 '8793a2d30974ed1d29ad44c134137867cdf8eec9e1d145ed80a25d3fac6cadb7'
test "$(wc -c < "$previous4")" -eq 804697

verify_historical "$previous5" '0.2.0-beta.5' 7 'ba44881bd762d8d8f18e173b9719c456be2fc2db8a6d5de007225a5fa3d13606'
test "$(wc -c < "$previous5")" -eq 804697
verify_historical "$previous6" '0.2.0-beta.6' 8 '702911556a12bfdf4ab7de3c2e56c1f836db11a856eab0ff795ff68dc1528d00'

verify_historical "$previous7" '0.2.0-beta.7' 9 '3bf5ba35a8bbf6d76fe68bff29ac369de6ab90753c70df68a903fe98a4af7c6a'
verify_historical "$previous8" '0.2.0-beta.8' 10 '55a46ece53e1754100cde3a33913c770978186460378647f798a5d4511953c6e'
verify_historical "$previous9" '0.2.0-beta.9' 11 'cefb125d8548e3679db00d77e6f818c20d328ecf8158fc3c3e85274ba13811ea'
verify_historical "$previous10" '0.3.0-beta.1' 12 'ae5431e9c8f5708cd4e35dad61fbe082506f96d109aea564daf7e79ba2529570'

verify_historical "$previous11" '0.3.0-beta.2' 13 '968482ba297138a294ec9439b2f8c80cb01e2e44d9b9705e292be547bea7b62f'
verify_historical "$previous12" '0.3.0' 14 'b1f51891bde36b340eba46e0059dbba7b3990e8dfe2af7b64cf52f04e432bdc6'
verify_historical "$previous13" '0.4.0-beta.1' 15 'b3ceb6d35c39e2fdab84a2d639ac5ef6a3bd89c80b849c27de3de24362323001'
verify_historical "$previous14" '0.4.0-beta.2' 16 '69bf0714fed8a4f524042664f466f582133bf41fc9c764590df9693c13566aa1'
test "$(wc -c < "$previous15")" = 1492993
verify_historical "$previous15" '0.4.0-beta.3' 17 'eecfe9c49a3aa0b6ef019e19c0c8e6d3d4bd366669524c4912364f18e69697d7'
verify_historical "$previous16" '0.4.0-beta.4' 18 '7f401bd79c68e9b56365bac104ab29b1dfd9884dcdeaf1c962acdfc12b9754fb'

verify_historical "$previous17" '1.0.0' 19 '34aee04c5584a9d4504c5cd662163bebc2a3abe9991f607e186d446fe140cdf4'

verify_historical "$previous18" '1.1.0-beta.1' 20 'e9feed8d6fbaa0cc783c4b8c770b0355f38c692cb1d7bda080d6250164f14a6f'
verify_historical "$previous19" '1.2.0-beta.1' 21 '9e62d5e78fc8c9be55d3c9f64688127d836eb4fa6ceeb5bbe25a67d2ab73f871'
verify_historical "$previous20" '1.2.0' 22 'dfd1da4881a076cd1340e23b5ea6001698f51be813fb06ead0b94ed0db05ccf0'
verify_historical "$previous21" '1.2.1-beta.1' 23 '55cb41813ff9cff1ba949f1ec01e102d25e1812fbec6f5ccea35c2e46df64277'
verify_historical "$previous22" '1.2.1-beta.2' 24 'de230957a2c4ab3f1961248ae61e9c4a45e056e866b5e5304f8415ea8e748917'
verify_historical "$previous23" '1.2.1' 25 '6f958cb4d9de3784cac68278491d542b0251213180e54f28e58cbcc013fcbddc'
verify_historical "$previous24" '1.2.2-beta.1' 26 'a2549caef17766b7cd574bd5d83076689bb78002ec14d1fbb903cc145e02cfe5'
verify_historical "$previous25" '1.2.2' 27 '96e3bc31ffbcd4f680b3318b282bec59f2ffb7ed308b140405a468e46c74e02e'
verify_historical "$previous26" '1.2.3-beta.1' 28 '33ffbc0d9cf33d7c3d8cf6f7d2cb1e91f1ca2b3026f2a3a84396ccadf5722e8e'
verify_historical "$previous27" '1.2.3-beta.2' 29 'f5172ff1c06ff028494c78045ce8bc26395749a0196c41642631b8ba50dac460'
verify_historical "$previous28" '1.2.3' 30 'df595cbec33f19ca59dfb62732b43ec18920da8032a53d0d4700af4eb8e07586'

wake() {
    adb shell input keyevent KEYCODE_WAKEUP
    adb shell wm dismiss-keyguard
}
probe() {
    local target="$1" case_name="$2" argument="$3" report="$4"
    local extra=()
    if [[ -n "${5:-}" ]]; then extra=(-e previousBetaVersion "$5"); fi
    wake
    if ! timeout 85s adb shell am instrument -w \
        -e class "dev.mishakov.podcastprototype.$case_name" \
        -e "$argument" true "${extra[@]}" "$target.test/androidx.test.runner.AndroidJUnitRunner" > "$proof/$report-diagnostics.txt" ||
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
    assert db.execute('PRAGMA user_version').fetchone() == (6,)
    assert db.execute('PRAGMA quick_check').fetchone() == ('ok',)
    assert db.execute('SELECT name,artwork FROM podcasts').fetchall() == [('CI Migration', '')]
    assert db.execute('SELECT name,lastMs,touched,description,listened,artwork,page FROM episodes').fetchall() == [
        ('CI PCM', 8765, 1700000001000, '', 0, '', '')
    ]
print('PASS installed launcher reads the historical v1 schema and migrates position without losing data.')
PY

# Use only a runner disposable certificate. Never read a production keystore
# or create/sign a publishable release here.
umask 077
report="$RUNNER_TEMP/castflow-debug-signing-report.txt"
debug_field() {
    awk -v key="$1: " '
        /^Variant: / { debug = ($0 == "Variant: debug"); next }
        debug && index($0, key) == 1 { print substr($0, length(key) + 1); exit }
    ' "$report"
}
fixture_key="$(debug_field Store)"
fixture_alias="$(debug_field Alias)"
debug_fingerprint="$(cert "$candidate")"
reported_fingerprint="$(debug_field SHA-256 | tr -d ':\r' | tr '[:upper:]' '[:lower:]')"
[[ "$debug_fingerprint" =~ ^[0-9a-f]{64}$ && "$debug_fingerprint" != "$production_fingerprint" ]] ||
    { echo 'Expected a disposable debug APK certificate, not production'; exit 1; }
if [[ -n "$fixture_key" && -f "$fixture_key" ]]; then
    [[ "$fixture_key" == /* && "${fixture_alias,,}" == androiddebugkey &&
        "$reported_fingerprint" == "$debug_fingerprint" ]] ||
        { echo 'Gradle debug signing report does not match the debug APK'; exit 1; }
    fixture_key="$(realpath -e -- "$fixture_key")"
    [[ "$fixture_key" == "$HOME/"* || "$fixture_key" == "$RUNNER_TEMP/"* || "$fixture_key" == "$GITHUB_WORKSPACE/"* ]] ||
        { echo 'Gradle debug signing store is outside the isolated runner'; exit 1; }
    sign_args=(--ks "$fixture_key" --ks-key-alias "$fixture_alias" --ks-pass pass:android --key-pass pass:android)
    fixture_fingerprint="$debug_fingerprint"
    echo 'PASS reusing the Gradle runner-only test certificate, not production.'
else
    # Some hosted images use a debug signer with no reusable signing store.
    # Create a disposable test key only in this job and never include it in outputs.
    fixture_dir="$(mktemp -d "$RUNNER_TEMP/castflow-upgrade-test.XXXXXX")"
    trap 'rm -f -- "$fixture_dir/lab.p12"; rmdir -- "$fixture_dir"' EXIT
    export CASTFLOW_LAB_PASS
    CASTFLOW_LAB_PASS="$(openssl rand -hex 24)"
    keytool -genkeypair -storetype PKCS12 -keystore "$fixture_dir/lab.p12" \
        -alias upgrade-lab -keyalg RSA -keysize 2048 -validity 2 \
        -dname 'CN=Castflow disposable CI' -storepass:env CASTFLOW_LAB_PASS
    sign_args=(--ks "$fixture_dir/lab.p12" --ks-key-alias upgrade-lab --ks-pass env:CASTFLOW_LAB_PASS)
    fixture_fingerprint=''
    echo 'Using a short-lived upgrade-only signer because Gradle reported no available test store.'
fi
sign_fixture() {
    local actual
    "$signer" sign "${sign_args[@]}" --out "$2" "$1"
    actual="$(cert "$2")"
    [[ "$actual" =~ ^[0-9a-f]{64}$ && "$actual" != "$production_fingerprint" ]]
    if [[ -z "$fixture_fingerprint" ]]; then fixture_fingerprint="$actual"; fi
    test "$actual" = "$fixture_fingerprint"
}
sign_fixture "$previous1" "$proof/prior1-fixture.apk"
sign_fixture "$previous2" "$proof/prior2-fixture.apk"
sign_fixture "$previous3" "$proof/prior3-fixture.apk"
sign_fixture "$previous4" "$proof/prior4-fixture.apk"
sign_fixture "$previous5" "$proof/prior5-fixture.apk"
sign_fixture "$previous6" "$proof/prior6-fixture.apk"
sign_fixture "$previous7" "$proof/prior7-fixture.apk"
sign_fixture "$previous8" "$proof/prior8-fixture.apk"
sign_fixture "$previous9" "$proof/prior9-fixture.apk"
sign_fixture "$previous10" "$proof/prior10-fixture.apk"
sign_fixture "$previous11" "$proof/prior11-fixture.apk"
sign_fixture "$previous12" "$proof/prior12-fixture.apk"
sign_fixture "$previous13" "$proof/prior13-fixture.apk"
sign_fixture "$previous14" "$proof/prior14-fixture.apk"
sign_fixture "$previous15" "$proof/prior15-fixture.apk"
sign_fixture "$previous16" "$proof/prior16-fixture.apk"
sign_fixture "$previous17" "$proof/prior17-fixture.apk"
sign_fixture "$previous18" "$proof/prior18-fixture.apk"
sign_fixture "$previous19" "$proof/prior19-fixture.apk"
sign_fixture "$previous20" "$proof/prior20-fixture.apk"
sign_fixture "$previous21" "$proof/prior21-fixture.apk"
sign_fixture "$previous22" "$proof/prior22-fixture.apk"
sign_fixture "$previous23" "$proof/prior23-fixture.apk"
sign_fixture "$previous24" "$proof/prior24-fixture.apk"
sign_fixture "$previous25" "$proof/prior25-fixture.apk"
sign_fixture "$previous26" "$proof/prior26-fixture.apk"
sign_fixture "$previous27" "$proof/prior27-fixture.apk"
sign_fixture "$previous28" "$proof/prior28-fixture.apk"
sign_fixture "$unsigned" "$proof/current-fixture.apk"
sign_fixture app/build-ci-beta-probe/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$proof/beta-probe.apk"

# Android must reject a wrong-signer update over each untouched production APK.
for published in "$previous1" "$previous2" "$previous3" "$previous4" "$previous5" "$previous6" "$previous7" "$previous8" "$previous9" "$previous10" "$previous11" "$previous12" "$previous13" "$previous14" "$previous15" "$previous16" "$previous17" "$previous18" "$previous19" "$previous20" "$previous21" "$previous22" "$previous23" "$previous24" "$previous25" "$previous26" "$previous27" "$previous28"; do
    adb install --no-incremental "$published"
    incompatible="$(adb install --no-incremental -r "$proof/current-fixture.apk" 2>&1 || true)"
    printf '%s\n' "$incompatible" | grep -F 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'
    adb uninstall "$beta" >/dev/null
done

# Fresh release opens a clean profile instead of importing the separate debug package.
adb install --no-incremental "$proof/current-fixture.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
probe "$beta" 'BetaLaunchProbe#actualReleaseOpensASeparateEmptyLibrary' upgradeFixture separate-profile
adb uninstall "$beta.test" >/dev/null
adb uninstall "$beta" >/dev/null

# Seed all twenty-eight exact historical APKs in separate clean emulator profiles. The
# shared test signature simulates the owner keeping the same production signer;
# package names, APK payloads, version codes and the in-place update are real.
for number in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28; do
    case "$number" in
        10) historical="0.3.0-beta.1" ;;
        11) historical="0.3.0-beta.2" ;;
        12) historical="0.3.0" ;;
        13) historical="0.4.0-beta.1" ;;
        14) historical="0.4.0-beta.2" ;;
        15) historical="0.4.0-beta.3" ;;
        16) historical="0.4.0-beta.4" ;;
        17) historical="1.0.0" ;;
        18) historical="1.1.0-beta.1" ;;
        19) historical="1.2.0-beta.1" ;;
        20) historical="1.2.0" ;;
        21) historical="1.2.1-beta.1" ;;
        22) historical="1.2.1-beta.2" ;;
        23) historical="1.2.1" ;;
        24) historical="1.2.2-beta.1" ;;
        25) historical="1.2.2" ;;
        26) historical="1.2.3-beta.1" ;;
        27) historical="1.2.3-beta.2" ;;
        28) historical="1.2.3" ;;
        *) historical="0.2.0-beta.$number" ;;
    esac
    adb install --no-incremental "$proof/prior$number-fixture.apk"
    adb install --no-incremental -t "$proof/beta-probe.apk"
    probe "$beta" 'PublishedBetaUpgradeProbe#prepareOnActualPreviousBeta' publishedBetaFixture "beta$number-seeded" "$historical"
    adb install --no-incremental -r "$proof/current-fixture.apk"
    probe "$beta" 'PublishedBetaUpgradeProbe#updateRetainsOfflineBytesPositionAndSpeedWithoutAutoplay' publishedBetaFixture "beta$number-upgraded"
    if [[ "$number" = 17 ]]; then
        grep -F 'PASS AC-017 exact 1.0.0 retained two downloaded files, listened status, old manual ranks, beta-channel and RSS preferences' "$proof/beta17-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 18 ]]; then
        grep -F 'PASS AC-018 exact 1.1.0-beta.1 retained two downloaded files, listened status, rank, selected order and settings' "$proof/beta18-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 19 ]]; then
        grep -F 'PASS exact 1.2.0-beta.1 retained catalog country' "$proof/beta19-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 20 ]]; then
        grep -F 'PASS exact 1.2.0 retained catalog country' "$proof/beta20-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 21 ]]; then
        grep -F 'PASS exact 1.2.1-beta.1 retained catalog country' "$proof/beta21-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 22 ]]; then
        grep -F 'PASS exact 1.2.1-beta.2 retained catalog country' "$proof/beta22-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 23 ]]; then
        grep -F 'PASS exact 1.2.1 retained catalog country' "$proof/beta23-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 24 ]]; then
        grep -F 'PASS exact 1.2.2-beta.1 retained catalog country' "$proof/beta24-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 25 ]]; then
        grep -F 'PASS exact 1.2.2 retained catalog country' "$proof/beta25-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 26 ]]; then
        grep -F 'PASS exact 1.2.3-beta.1 retained catalog country' "$proof/beta26-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 27 ]]; then
        grep -F 'PASS exact 1.2.3-beta.2 retained catalog country' "$proof/beta27-upgraded-diagnostics.txt"
    fi
    if [[ "$number" = 28 ]]; then
        grep -F 'PASS exact 1.2.3 retained catalog country' "$proof/beta28-upgraded-diagnostics.txt"
    fi
    adb shell pm path "$beta" | grep -F 'package:'
    echo "PASS same-ID $historical to 1.3.0-beta.1 upgrade retained private audio bytes, subscription, position and speed; playback stays off until tapped."
    adb uninstall "$beta.test" >/dev/null
    adb uninstall "$beta" >/dev/null
done

# Measure the real old release UI on the same emulator, with identical synthetic responses.
adb install --no-incremental "$proof/prior20-fixture.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
adb shell wm density 160
adb shell wm size 320x760
adb shell cmd uimode night yes
probe "$beta" 'ManualRefreshBaselineProbe#actualStableRefreshSequential' ac020Fixture ac020-baseline
mkdir -p "$RUNNER_TEMP/castflow-refresh/baseline"
adb pull "/sdcard/Android/data/$beta/files/ac020-refresh/metrics.csv" "$RUNNER_TEMP/castflow-refresh/baseline/metrics.csv"
adb shell wm size reset
adb shell wm density reset
adb shell cmd uimode night auto
adb uninstall "$beta.test" >/dev/null
adb uninstall "$beta" >/dev/null
python3 - "$RUNNER_TEMP/castflow-refresh" <<'PYMETRICS'
import csv,pathlib,sys
p=pathlib.Path(sys.argv[1])
def get(which):
    return {row['run']: {k:int(v) for k,v in row.items() if k!='run'} for row in csv.DictReader((p/which/'metrics.csv').open())}
before,after=get('baseline'),get('candidate')
assert before['cold']['requests']==after['cold']['requests']==before['warm']['requests']==after['warm']['requests']==7
assert before['cold']['rss_body_bytes']==after['cold']['rss_body_bytes']>0
assert before['warm']['rss_body_bytes']==before['cold']['rss_body_bytes']
assert after['warm']['rss_body_bytes']==0 and after['warm']['not_modified']==6
assert after['cold']['elapsed_ms']<before['cold']['elapsed_ms']
assert after['warm']['elapsed_ms']<before['warm']['elapsed_ms']
print('AC020 actual stable vs candidate:', before, after)
PYMETRICS

# Test-only successor. Installation must come from the candidate's system UI.
sign_fixture app/build-ci-next/outputs/apk/release/app-release-unsigned.apk "$proof/next-fixture.apk"
adb push "$proof/next-fixture.apk" /data/local/tmp/castflow-next.apk
adb install --no-incremental "$proof/current-fixture.apk"
adb install --no-incremental -t "$proof/beta-probe.apk"
wake
timeout 135s adb shell am instrument -w \
    -e class "dev.mishakov.podcastprototype.PublishedBetaUpgradeProbe#installNextVerifiedFixture" \
    -e publishedBetaFixture true "$beta.test/androidx.test.runner.AndroidJUnitRunner" \
    | tee "$proof/installer-diagnostics.txt" || true
grep -F 'AC010 verified download' "$proof/installer-diagnostics.txt"
for attempt in {1..20}; do
    if adb shell dumpsys package "$beta" | grep -E '^[[:space:]]*versionName=1\.3\.0[[:space:]]*$'; then break; fi
    sleep 1
done
adb shell dumpsys package "$beta" | grep -E '^[[:space:]]*versionName=1\.3\.0[[:space:]]*$'
adb shell dumpsys package "$beta" | grep -F 'versionCode=32 '
echo 'PASS AC010 installed the signed successor through Android system confirmation'
adb uninstall "$beta.test" >/dev/null
adb uninstall "$beta" >/dev/null

# The other package, its storage and the synthetic legacy profile still exist independently.
adb shell pm path "$package" | grep -F 'package:'
adb exec-out run-as "$package" cat no_backup/subscriptions.db > "$proof/debug-unchanged.db"
cmp "$proof/after.db" "$proof/debug-unchanged.db"
echo 'PASS standalone debug prototype retained its independent v1 fixture after all twenty-eight upgrades.'
adb uninstall "$package.test" >/dev/null
adb uninstall "$package" >/dev/null
