"""Build Castflow's public update catalog from verified GitHub release metadata."""
import argparse
import json
import re
import urllib.request
from pathlib import Path

REPO = "mishakov1c/cast-flow"
WEB = f"https://github.com/{REPO}/releases"
API = f"https://api.github.com/repos/{REPO}/releases"
VERSION = re.compile(r"v?(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})(?:-beta\.([1-9][0-9]{0,8}))?")


def catalog(rows, required):
    channels = {}
    required_row = None
    for row in rows:
        tag = row.get("tag_name", "")
        m = VERSION.fullmatch(tag)
        if row.get("draft") is not False or not m:
            continue
        beta = m[4] is not None
        if row.get("prerelease") is not beta:
            continue
        version = tag.removeprefix("v")
        names = (f"Castflow-{version}.apk",)
        if version == "0.2.0-beta.1":
            names += (f"AwesomeCast-{version}.apk",)
        assets = []
        for a in row.get("assets", []):
            leaf = a.get("name")
            expected = f"{WEB}/download/{tag}/{leaf}"
            if (leaf not in names or a.get("browser_download_url") != expected or
                    a.get("state") != "uploaded" or not isinstance(a.get("size"), int) or a["size"] <= 0):
                continue
            keep = {k: a[k] for k in ("name", "browser_download_url", "state", "size")}
            if re.fullmatch(r"sha256:[0-9a-f]{64}", a.get("digest") or ""):
                keep["digest"] = a["digest"]
            assets.append(keep)
        entry = dict(tag_name=tag, draft=False, prerelease=beta, assets=assets)
        rank = tuple(map(int, m.groups()[:3])) + (int(m[4]) if beta else 2147483647,)
        if beta not in channels or channels[beta][0] < rank:
            channels[beta] = (rank, entry)
        if tag == required:
            required_row = entry
    if required_row is None or not required_row["assets"]:
        raise ValueError("Required published release has no official uploaded APK")
    result = {entry["tag_name"]: entry for _, entry in channels.values()}
    result[required] = required_row
    return dict(schemaVersion=1, repository=REPO, releases=sorted(result.values(), key=lambda e:e["tag_name"]))


def fetch():
    rows = []
    for page in range(1, 5):
        req = urllib.request.Request(f"{API}?per_page=30&page={page}",
            headers={"Accept": "application/vnd.github+json", "User-Agent": "Castflow-catalog"})
        with urllib.request.urlopen(req, timeout=15) as response:
            body = response.read(2_097_153)
            if len(body) > 2_097_152:
                raise ValueError("Oversized releases page")
            batch = json.loads(body)
        if not isinstance(batch, list):
            raise ValueError("Invalid releases response")
        rows.extend(batch)
        if len(batch) < 30:
            return rows
    raise ValueError("Incomplete release inventory")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--require-tag", required=True)
    p.add_argument("--output", required=True, type=Path)
    p.add_argument("--input", type=Path, help="Use local captured release metadata for a dry run")
    args = p.parse_args()
    rows = json.loads(args.input.read_text()) if args.input else fetch()
    manifest = catalog(rows, args.require_tag)
    args.output.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
