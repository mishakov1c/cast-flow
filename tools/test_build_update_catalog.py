import unittest
from build_update_catalog import WEB, catalog


def release(tag, uploaded=True):
    name = "Castflow-" + tag[1:] + ".apk"
    return dict(tag_name=tag, draft=False, prerelease="-beta." in tag, assets=[
        dict(name=name, browser_download_url=f"{WEB}/download/{tag}/{name}",
             state="uploaded" if uploaded else "new", size=100, digest="sha256:" + "a" * 64)
    ])


class CatalogTest(unittest.TestCase):
    def test_numeric_preview_and_stable_retained(self):
        result = catalog(list(map(release, ("v0.2.0", "v0.3.0-beta.2", "v0.3.0-beta.10"))), "v0.3.0-beta.10")
        self.assertEqual([e["tag_name"] for e in result["releases"]], ["v0.2.0", "v0.3.0-beta.10"])
        self.assertIn("digest", result["releases"][1]["assets"][0])

    def test_first_stable_retains_accepted_preview_and_exact_apk_metadata(self):
        stable = release("v0.3.0")
        preview = release("v0.3.0-beta.2")
        result = catalog([preview, stable, release("v0.3.0-beta.1")], "v0.3.0")
        self.assertEqual([stable, preview], result["releases"])
        stable["prerelease"] = True
        with self.assertRaises(ValueError):
            catalog([stable, preview], "v0.3.0")

    def test_one_replaces_previous_stable_and_retains_accepted_beta(self):
        stable, accepted = release("v1.0.0"), release("v0.4.0-beta.4")
        result = catalog([accepted, release("v0.3.0"), stable], "v1.0.0")
        self.assertEqual([stable, accepted], result["releases"])

    def test_required_asset_must_be_uploaded_and_official(self):
        with self.assertRaises(ValueError):
            catalog([release("v0.3.0-beta.10", False)], "v0.3.0-beta.10")
        row = release("v0.3.0-beta.10")
        row["assets"][0]["browser_download_url"] = "https://example.invalid/opaque.apk"
        with self.assertRaises(ValueError):
            catalog([row], "v0.3.0-beta.10")


if __name__ == "__main__":
    unittest.main()
