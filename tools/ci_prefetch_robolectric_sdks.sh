#!/usr/bin/env bash
# CI only: Robolectric 4.16.1 pulls instrumented SDKs outside Gradle's normal cache.
# Fetch and verify the three APIs used in @Config before starting Robolectric workers.
set -euo pipefail
base="$HOME/.m2/repository/org/robolectric/android-all-instrumented"
for sdk in 8.1.0-robolectric-4611349-i7 9-robolectric-4913185-2-i7 15-robolectric-13954326-i7; do
    dir="$base/$sdk"
    file="android-all-instrumented-$sdk.jar"
    mkdir -p "$dir"
    check() {
        local sha
        read -r sha < <(tr -d '\r\n' < "$2"; printf '\n')
        [[ "$sha" =~ ^[[:xdigit:]]{128}$ ]] &&
          printf '%s  %s\n' "$sha" "$1" | sha512sum --check
    }
    if [[ -s "$dir/$file" && -s "$dir/$file.sha512" ]] &&
        check "$dir/$file" "$dir/$file.sha512"; then
        continue
    fi
    # Includes the Google-hosted mirror of Maven Central and both Central endpoints.
    ok=false
    for host in https://maven-central.storage-download.googleapis.com/maven2 \
        https://repo.maven.apache.org/maven2 https://repo1.maven.org/maven2; do
        url="$host/org/robolectric/android-all-instrumented/$sdk/$file"
        args=(--proto '=https' --proto-redir '=https' --fail --silent --show-error --location
            --retry 2 --retry-all-errors --retry-max-time 65 --connect-timeout 16)
        if curl "${args[@]}" --max-time 35 "$url.sha512" -o "$dir/hash.tmp" &&
           curl "${args[@]}" --max-time 150 "$url" -o "$dir/artifact.tmp" &&
           check "$dir/artifact.tmp" "$dir/hash.tmp"; then
            mv "$dir/artifact.tmp" "$dir/$file"
            mv "$dir/hash.tmp" "$dir/$file.sha512"
            ok=true
            break
        fi
        rm -f "$dir/artifact.tmp" "$dir/hash.tmp"
    done
    test "$ok" = true
    check "$dir/$file" "$dir/$file.sha512"
done
