# Castflow update catalog

The in-app manual check uses the fixed HTTPS static catalog first; GitHub Releases API is only a fallback when the catalog cannot be fetched or validated. No background checks or installation. The existing stable/preview rules and validation of official release/APK URLs apply to both sources.

Release sequence: publish and verify the signed APK first, then run `python3 tools/build_update_catalog.py --require-tag vVERSION --output releases.json`. Review the generated file and update only `releases.json` on the separate `build-status` ref (normal fast-forward update; stop on a conflict). Verify the raw HTTPS JSON after update. Do not publish a feed on candidate builds or on failure. The tool is intentionally write-free on GitHub: it emits the verified catalog for the authorized release owner, never creates/releases tags, changes permissions or signs an APK. An optional `--input` permits an offline dry run.
