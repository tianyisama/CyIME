"""Run with: python scripts/test_verify_installable_apk.py"""
import unittest
from verify_installable_apk import manifest_identity


class InstallableApkTest(unittest.TestCase):
    badging = "package: name='com.cyletix.cyime.preview' versionCode='20261609' versionName='1.16.8-preview.1'\nnative-code: 'arm64-v8a'\n"

    def check(self, manifest="", badging=None):
        return manifest_identity(badging or self.badging, manifest, "com.cyletix.cyime.preview", "arm64-v8a")

    def test_normal_apk_and_explicit_false_are_accepted(self):
        for manifest in ("", "A: android:testOnly(0x01010272)=false", "A: android:testOnly(0x01010272)=(type 0x12)0x0"):
            self.assertEqual(self.check(manifest)["version_name"], "1.16.8-preview.1")

    def test_test_only_cannot_be_delivered(self):
        for manifest in ("A: android:testOnly(0x01010272)=true", "A: android:testOnly(0x01010272)=(type 0x12)0xffffffff"):
            with self.assertRaisesRegex(ValueError, "testOnly"):
                self.check(manifest)

    def test_split_apk_cannot_be_delivered_alone(self):
        for badging, manifest in ((self.badging.replace(" versionCode=", " split='config.arm64_v8a' versionCode="), ""),
                (self.badging, "A: android:isSplitRequired(0x0101064e)=true")):
            with self.assertRaises(ValueError):
                self.check(manifest, badging)

    def test_wrong_identity_or_architecture_is_rejected(self):
        for badging in (self.badging.replace(".preview", ""), self.badging.replace("'arm64-v8a'", "'x86_64'")):
            with self.assertRaises(ValueError):
                self.check(badging=badging)


if __name__ == "__main__":
    unittest.main()
