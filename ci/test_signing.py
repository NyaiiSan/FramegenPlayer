"""Offline checks. Never contact GitHub or use a signing key."""
from copy import deepcopy
from contextlib import nullcontext
import hashlib
import io
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import build_linux
import signing


def response(status, data=b"", **headers):
    return nullcontext(Mock(status=status, getheader=headers.get, read=io.BytesIO(data).read))


def resolved(ip):
    return [(None, None, None, None, (ip, 443))]


class HandoffTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        output = patch("builtins.print")
        output.start()
        self.addCleanup(output.stop)
        self.file = self.root / "unsigned.apk"
        self.data = b"unsigned test input"
        self.digest = hashlib.sha256(self.data).hexdigest()
        owner = {"id": signing.OWNER_ID, "type": "User"}
        self.repo = {"id": signing.REPO_ID, "owner": owner, "default_branch": "main"}
        self.asset = {"state": "uploaded", "name": signing.name("elite"), "uploader": owner,
                      "digest": "sha256:" + self.digest, "id": 42, "size": len(self.data)}
        self.draft = {"draft": True, "author": owner, "assets": [self.asset]}

    def test_upload_uses_repository_default_branch(self):
        repo = {**self.repo, "default_branch": "release/android"}
        path = self.root / "build/out" / signing.name("elite")
        path.parent.mkdir(parents=True)
        path.write_bytes(self.data)
        path.with_suffix(".apk.sha256").write_text(f"{self.digest}  {path.name}")
        with patch.object(signing, "ROOT", self.root), \
                patch.object(signing, "api", side_effect=[repo["owner"], repo]), \
                patch.object(signing, "gh") as gh:
            signing.upload("elite")
        draft, dispatch = gh.call_args_list
        for call, flag in ((draft, "--target"), (dispatch, "--ref")):
            self.assertEqual(call.args[call.args.index(flag) + 1], repo["default_branch"])

    def test_reject_wrong_draft_or_asset(self):
        other = {"id": 17, "type": "User", "login": "NyaiiSan"}
        for change in ({"draft": False}, {"author": other}, {"uploader": other},
                       {"uploader": None}, {"digest": None}, {"digest": "sha256:" + "a"*64},
                       {"state": "new"}, {"size": signing.MAX_BYTES+1}, {"id": "../1"},
                       {"name": signing.name("gen6")}):
            draft = deepcopy(self.draft)
            if "draft" in change or "author" in change:
                draft.update(change)
            else:
                draft["assets"][0].update(change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                signing.find_asset([draft], self.asset["name"], self.digest)

    def test_reject_invalid_input_before_api(self):
        with patch.object(signing, "api") as api:
            for target, digest in (("../elite", self.digest), ("elite", ""), ("elite", "a"*64 + "\n")):
                with self.assertRaises(ValueError):
                    signing.fetch(target, digest, self.file)
            api.assert_not_called()

    def test_recheck_repository_and_uploader(self):
        for responses in ([{**self.repo, "id": 2}], [self.repo, [self.draft], {**self.asset, "id": 99}],
                          [self.repo, [self.draft], {**self.asset, "uploader": None}]):
            with patch.object(signing, "api", side_effect=responses), patch.object(signing, "gh") as gh:
                with self.assertRaises(ValueError):
                    signing.fetch("elite", self.digest, self.file)
                gh.assert_not_called()

    @patch("signing.socket.getaddrinfo", return_value=resolved("1.1.1.1"))
    def test_url_download_and_redirect(self, dns):
        replies = [response(302, Location="https://cdn.example.org/asset?raw=1"),
                   response(200, self.data, **{"Content-Length": str(len(self.data))})]
        with patch.object(signing, "open_https", side_effect=replies) as download, \
                patch.object(signing, "gh") as gh:
            signing.fetch_url("https://files.example.org/video.apk", self.digest, self.file)
            gh.assert_not_called()
            self.assertEqual(dns.call_count, 2)
            download.assert_called_with("cdn.example.org", ("1.1.1.1", 443), "/asset?raw=1")
            self.assertEqual(self.file.read_bytes(), self.data)

    def test_reject_bad_url_before_network(self):
        with patch("signing.socket.getaddrinfo") as dns:
            for url in ("http://example.org", "file:///etc/passwd", "https://user:p@host",
                        "https://host:8080/file", "https://[::1]/file", "https://host/\n"):
                with self.subTest(url=url), self.assertRaises(ValueError):
                    signing.fetch_url(url, self.digest, self.file)
            with self.assertRaises(ValueError):
                signing.fetch_url("https://example.org/file", "", self.file)
            dns.assert_not_called()

    def test_reject_nonpublic_redirects(self):
        for ip in ("127.0.0.1", "10.0.0.2", "169.254.169.254", "168.63.129.16", "224.0.0.1"):
            with self.subTest(ip=ip), \
                    patch("signing.socket.getaddrinfo", side_effect=[resolved("1.1.1.1"), resolved(ip)]), \
                    patch.object(signing, "open_https", return_value=response(307, Location="/next")) as get:
                with self.assertRaises(ValueError):
                    signing.fetch_url("https://example.org/file", self.digest, self.file)
                get.assert_called_once()

    @patch("signing.socket.getaddrinfo", return_value=resolved("1.1.1.1"))
    def test_reject_wrong_url_payload(self, dns):
        for reply in (response(404), response(200, b"wrong"), response(200, self.data + b"x"),
                      response(200, self.data, **{"Content-Length": "2"}), response(200, b""),
                      response(301, Location="http://example.org/download"), response(302, Location="/loop")):
            with patch.object(signing, "open_https", return_value=reply), \
                    patch.object(signing, "MAX_BYTES", len(self.data)), self.assertRaises(ValueError):
                signing.fetch_url("https://example.org/file", self.digest, self.file)
            self.file.unlink(missing_ok=True)

    def test_download_checks_bytes(self):
        for data in (b"X" + self.data[1:], self.data):
            def download(*args, stdout):
                self.assertEqual(args[-1], f"repos/{signing.REPO}/releases/assets/42")
                stdout.write(data)
            with patch.object(signing, "api", side_effect=[self.repo, [self.draft], self.asset]), \
                    patch.object(signing, "gh", side_effect=download):
                if data != self.data:
                    with self.assertRaises(ValueError):
                        signing.fetch("elite", self.digest, self.file)
                    self.file.unlink()
                else:
                    signing.fetch("elite", self.digest, self.file)
                    self.assertEqual(self.file.read_bytes(), self.data)

    def test_upload_only_owner_and_matching_checksum(self):
        path = self.root / "build/out" / self.asset["name"]
        path.parent.mkdir(parents=True)
        path.write_bytes(self.data)
        path.with_suffix(".apk.sha256").write_text(f"{self.digest}  {path.name}\n")
        with patch.object(signing, "ROOT", self.root), patch.object(signing, "gh") as gh, \
                patch.object(signing, "api", side_effect=[{"id": 2}, self.repo["owner"], self.repo]):
            with self.assertRaises(ValueError):
                signing.upload("elite")
            gh.assert_not_called()
            signing.upload("elite")
            self.assertIn("--draft", gh.call_args_list[0].args)
            self.assertIn("sign-only.yml", gh.call_args_list[1].args)
            self.assertIn(f"sha256={self.digest}", gh.call_args_list[1].args)
            path.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                signing.upload("elite")
            self.assertEqual(gh.call_count, 2)

    def test_native_cache_key_and_contents(self):
        archive = self.root / "elite.zip"
        for folder in build_linux.GENERATED:
            src = self.root / "main" / folder
            src.mkdir(parents=True)
            (src / "file").write_bytes(self.data)
        build_linux.save_native(self.root / "main", archive, b"elite:v1")
        out = self.root / "out"
        for key in (b"gen6:v1", b"elite:v2"):
            self.assertFalse(build_linux.restore_native(out, archive, key))
        self.assertTrue(build_linux.restore_native(out, archive, b"elite:v1"))
        for folder in build_linux.GENERATED:
            self.assertEqual((out / folder / "file").read_bytes(), self.data)

    def test_local_build_cold_warm_and_forced(self):
        with patch.dict(os.environ, FRAMEGEN_RUNNER_SDK=""):
            self.check_builds(False)

    def test_runner_uses_readonly_sdk_and_leaves_no_native_archive(self):
        sdk = self.root / "runner-sdk"
        (sdk / "licenses").mkdir(parents=True)
        (sdk / "licenses/android-sdk-license").touch()
        with TemporaryDirectory() as runner_root, patch.dict(
                os.environ, FRAMEGEN_RUNNER_SDK=str(sdk), FRAMEGEN_RUNNER_ROOT=runner_root):
            self.check_builds(True)
        self.assertFalse(list((self.root / "cache").glob("*.zip")))

    def check_builds(self, runner):
        cache = self.root / "cache"
        cache.mkdir()
        for attempt, (target, force, cold) in enumerate((
                ("elite", False, True), ("elite", False, False),
                ("elite", True, True), ("gen6", False, True))):
            work = self.root / str(attempt)
            (work / "buildscripts/include").mkdir(parents=True)
            (work / "buildscripts/include/depinfo.sh").write_text("v_sdk=11076708_latest\n")
            (work / "app/src/main").mkdir(parents=True)
            calls = []

            def docker(args, check):
                self.assertEqual(args[:3], ["docker", "run", "--rm"])
                self.assertIn("FRAMEGEN_GROUP=" + target, args)
                self.assertNotIn("KEYSTORE", " ".join(args))
                self.assertEqual("dev.framegen.runner=framegen-debian" in args, runner)
                sources = runner and any(s in args for s in ("ci/lsfg.sh", "ci/prepare.sh", "ci/build.sh"))
                gradle = runner and ("ci/gradle.sh" in args or "ci/build.sh" in args)
                self.assertEqual("FRAMEGEN_SOURCE_CACHE=/cache/sources" in args, sources)
                self.assertEqual("FRAMEGEN_REFRESH_DOWNLOADS=true" in args, sources and force)
                if runner:
                    self.assertIn(f"{self.root / 'runner-sdk'}:/cache/sdk:ro", args)
                    persistent = Path(os.environ["FRAMEGEN_RUNNER_ROOT"]).resolve() / "dependencies-v1"
                    for folder in ("sources", "gradle/wrapper/dists", "gradle/caches/modules-2"):
                        self.assertTrue((persistent / folder).is_dir())
                        self.assertEqual(f"{persistent / folder}:/cache/{folder}" in args,
                                         sources if folder == "sources" else gradle)
                    self.assertNotIn(f"{persistent / 'gradle'}:/cache/gradle", args)
                calls.append(args)
                if "ci/prepare.sh" in args:
                    self.assertIn("--inside-converter", args)
                    (work / ".qairt-env").write_text("QAIRT_SDK_ROOT=/work/.local/ci/qairt/2.42.0\n")
                if "ci/build.sh" in args:
                    self.assertIn("BUILD_UNSIGNED_RELEASE=1", args)
                    for folder in build_linux.GENERATED:
                        dest = work / "app/src/main" / folder
                        dest.mkdir(parents=True)
                        (dest / "model").write_text(target)
                if "ci/build.sh" in args or ":app:assembleDefaultRelease" in args:
                    apk = work / build_linux.APK
                    apk.parent.mkdir(parents=True)
                    apk.write_bytes(self.data)

            with patch.dict(os.environ, FRAMEGEN_REFRESH_DOWNLOADS=str(force).lower()), \
                    patch.object(build_linux, "ROOT", self.root), \
                    patch.object(build_linux, "snapshot", return_value="hash"), \
                    patch.object(build_linux, "image", return_value="image"), \
                    patch.object(os, "getuid", create=True, return_value=1000), \
                    patch.object(os, "getgid", create=True, return_value=1000), \
                    patch.object(build_linux.subprocess, "run", side_effect=docker):
                build_linux.build(work, cache, target, force)
            self.assertEqual(any("ci/prepare.sh" in args for args in calls), runner or cold)
            self.assertIn("ci/check-unsigned.sh", calls[-1])
            self.assertEqual((work / "app/src/main/assets/anvil/model").read_text(), target)
            output = self.root / "build/out" / signing.name(target)
            self.assertEqual(output.with_suffix(".apk.sha256").read_text(), f"{self.digest}  {output.name}\n")


if __name__ == "__main__":
    unittest.main()
