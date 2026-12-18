"""Host-side checks independent of Qualcomm binaries and Android hardware."""
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import check_apk
import model
import register_filter


class BuildTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def test_target_configs_and_package_contract(self):
        for group, targets in model.GROUPS.items():
            entries = {}
            for chip, (arch, soc) in targets.items():
                folder = self.root / chip
                model.config(folder, arch, soc)
                cfg = json.loads((folder / "htp_backend.json").read_text())
                self.assertEqual(cfg["devices"][0]["soc_id"], soc)
                self.assertEqual(cfg["devices"][0]["dsp_arch"], arch.lower())
                entries[f"assets/anvil/{chip}/context.serialized.bin"] = chip.encode()
                entries[f"assets/anvil/{chip}/libQnnHtp{arch}Skel.so"] = b"test"
                entries[f"lib/arm64-v8a/libQnnHtp{arch}Stub.so"] = b"test"
            for lib in ("mpv", "avcodec", "player", "QnnSystem", "QnnHtp", "QnnHtpPrepare"):
                entries[f"lib/arm64-v8a/lib{lib}.so"] = b"ANVIL VFI LSFG Tier 2"
            entries["assets/lsfg/libthorflow_skel.so"] = b"dsp"
            apk = self.root / f"{group}.apk"
            with patch.object(check_apk, "TARGETS", targets):
                for missing in (False, True):
                    if missing:
                        entries.pop("lib/arm64-v8a/libQnnHtp.so")
                    with zipfile.ZipFile(apk, "w") as z:
                        for name, data in entries.items():
                            z.writestr(name, data)
                    if missing:
                        with self.assertRaises(KeyError):
                            check_apk.check(apk)
                    else:
                        check_apk.check(apk)

    def test_registration_is_idempotent(self):
        mpv = self.root / "mpv"
        sdk = self.root / "sdk"
        (sdk / "include/QNN").mkdir(parents=True)
        (sdk / "include/QNN/QnnInterface.h").touch()
        (mpv / "video/filter").mkdir(parents=True)
        (mpv / "filters").mkdir()
        (mpv / "filters/user_filters.h").write_text("extern const struct mp_user_filter_entry vf_format;")
        (mpv / "filters/user_filters.c").write_text("    &vf_format,")
        (mpv / "meson.build").write_text(
            "    'video/filter/vf_format.c',\n    dependencies += cc.find_library('android')\n")
        host = self.root / "host"
        host.mkdir()
        (host / "lsfg_npu_local.c").touch()
        for _ in range(2):
            register_filter.register(mpv, sdk, host)
        self.assertEqual((mpv / "meson.build").read_text().count("lsfg_npu_local.c"), 1)
        self.assertEqual((mpv / "filters/user_filters.c").read_text().count("&vf_anvil,"), 1)
        self.assertEqual((mpv / "meson.build").read_text().count("vf_anvil.c"), 1)
        self.assertEqual(len(list((mpv / "video/filter").glob("*_spv.h"))), 5)


if __name__ == "__main__":
    unittest.main()
