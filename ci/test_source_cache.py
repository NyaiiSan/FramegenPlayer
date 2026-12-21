"""Exercise cold and warm builds using only local fixtures."""
import hashlib
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zipfile

import source_cache


class SourceCacheTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.cache = self.root / "cache"
        self.cache.mkdir()
        env = patch.dict(os.environ, GIT_CONFIG_COUNT="0", FRAMEGEN_SOURCE_CACHE=str(self.cache),
                         FRAMEGEN_REFRESH_DOWNLOADS="false")
        env.start()
        self.addCleanup(env.stop)
        output = patch("builtins.print")
        output.start()
        self.addCleanup(output.stop)

    def test_verified_download_repair_and_failed_refresh(self):
        payload = b"model"
        expected = hashlib.sha256(payload).hexdigest()
        dest = self.root / "model.onnx"

        def fetch(args, check):
            args[-2].write_bytes(payload)

        with patch("source_cache.subprocess.run", side_effect=fetch) as curl:
            def download():
                source_cache.download("https://example.invalid/model", dest, expected)

            download()
            dest.write_bytes(b"modified by build")
            download()
            self.assertEqual(dest.read_bytes(), payload)
            self.assertEqual(curl.call_count, 1)
            next(self.cache.glob("*.sha256")).with_suffix("").write_bytes(b"bad")
            download()
            self.assertEqual(curl.call_count, 2)
            with patch.dict(os.environ, FRAMEGEN_REFRESH_DOWNLOADS="true"):
                payload = b"truncated"
                with self.assertRaises(ValueError):
                    download()
            download()
            self.assertEqual(curl.call_count, 3)
            self.assertEqual(dest.read_bytes(), b"model")
            self.assertFalse(list(self.cache.glob("*.part")))

    def test_sdk_versions_do_not_collide(self):
        dest = self.root / "qairt.zip"

        def fetch(args, check):
            with zipfile.ZipFile(args[-2], "w") as package:
                package.writestr("version", args[-1])

        with patch("source_cache.subprocess.run", side_effect=fetch) as curl:
            for url in ("elite.zip", "gen6.zip", "elite.zip"):
                source_cache.download(url, dest)
                with zipfile.ZipFile(dest) as package:
                    self.assertEqual(package.read("version"), url.encode())
            self.assertEqual(curl.call_count, 2)

    def test_invalid_archive_is_not_published(self):
        def fetch(args, check):
            args[-2].write_bytes(b"<html>server error</html>")

        with patch("source_cache.subprocess.run", side_effect=fetch):
            with self.assertRaises(zipfile.BadZipFile):
                source_cache.download("elite.zip", self.root / "qairt.zip")
        self.assertEqual(list(self.cache.iterdir()), [])

    def test_pinned_checkout_is_clean_and_floating_ref_tracks_updates(self):
        repo = self.root / "upstream"
        subprocess.run(["git", "init", "-q", repo], check=True)

        def commit(value):
            (repo / "code").write_text(value)
            git = ["git", "-C", repo]
            subprocess.run([*git, "add", "code"], check=True)
            subprocess.run([*git, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                            "-c", "commit.gpgsign=false", "commit", "-qm", value], check=True)
            return subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip()

        first = commit("one")
        source_cache.checkout(str(repo), self.root / "cold", first)
        (self.root / "cold/code").write_text("patched")
        source_cache.checkout(str(repo), self.root / "head", "HEAD")
        commit("two")
        source_cache.checkout(str(repo), self.root / "updated", "HEAD")
        self.assertEqual((self.root / "updated/code").read_text(), "two")
        repo.rename(self.root / "offline")
        source_cache.checkout(str(repo), self.root / "warm", first)
        self.assertEqual((self.root / "warm/code").read_text(), "one")
