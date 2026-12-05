"""回归打包产物中的原生断言路径与 UTF-16 元数据泄露；样本均为虚构。"""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).resolve().parents[1] / "scripts/check_apk_privacy.py"


class ApkPrivacyTest(unittest.TestCase):
    def check_content(self, content):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "sample.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("lib/arm64-v8a/libsample.so", content)
            return subprocess.run([sys.executable, str(SCRIPT), str(apk)], capture_output=True, text=True)

    def test_relative_build_paths_are_accepted(self):
        self.assertEqual(self.check_content(b"assertion /src/ultimateims/crypto/file.cc").returncode, 0)

    def test_native_user_directory_is_rejected_without_echoing_it(self):
        result = self.check_content(b"assertion /Users/example/build/crypto/file.cc")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("libsample.so", result.stderr)
        self.assertNotIn("/Users/example", result.stderr)

    def test_utf16_home_path_is_rejected(self):
        self.assertNotEqual(self.check_content("/home/example/build/file.cc".encode("utf-16-le")).returncode, 0)

    def test_windows_user_directory_is_rejected(self):
        self.assertNotEqual(self.check_content(b"C:\\Users\\example\\build\\file.cc").returncode, 0)


if __name__ == "__main__":
    unittest.main()
