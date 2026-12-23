"""Host-side checks independent of Qualcomm binaries and Android hardware."""
import json
import tempfile
import unittest
import zipfile
import xml.etree.ElementTree as ET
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
                entries[f"lib/arm64-v8a/lib{lib}.so"] = (
                    b"ANVIL VFI LSFG Tier 2 LSFG Vulkan ANVIL[GPU-only] fgvideo framegen-stats framegen-fast "
                    b"eglGetFrameTimestampsANDROID Java_is_xyz_mpv_MPVLib_probeLsfg dxbc-translated")
            entries["assets/lsfg/DXVK-LICENSE.md"] = b"test"
            entries["assets/lsfg/libthorflow_skel.so"] = b"dsp"
            for look in check_apk.GRADES:
                path = f"assets/grades/{look}.rgb"
                entries[path] = (Path(__file__).resolve().parents[1] / "app/src/main" / path).read_bytes()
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
        (mpv / "video/out/opengl").mkdir(parents=True)
        (mpv / "player").mkdir()
        (mpv / "stream").mkdir()
        (mpv / "stream/stream.h").write_text("typedef struct stream {")
        (mpv / "stream/stream.c").write_text("        res = s->fill_buffer(s, buf, len);")
        (mpv / "player/loadfile.c").write_text("terminate_playback:")
        (mpv / "filters/f_decoder_wrapper.c").write_text(
            '#include "osdep/timer.h"\nstruct priv {\n        mpi->nominal_fps = p->fps;\n    process_output_frame(p, frame);')
        (mpv / "video/out/opengl/context_android.c").write_text(
            '#include "context.h"\n    EGLSurface egl_surface;\n    eglSwapBuffers(p->egl_display, p->egl_surface);')
        (mpv / "player/command.c").write_text(
            '#include "common/common.h"\nstatic int mp_property_frame_drop_vo(\n    {"frame-drop-count", mp_property_frame_drop_vo},')
        (mpv / "filters/user_filters.h").write_text("extern const struct mp_user_filter_entry vf_format;")
        (mpv / "filters/user_filters.c").write_text("    &vf_format,")
        (mpv / "meson.build").write_text(
            "    'video/filter/vf_format.c',\n    dependencies += cc.find_library('android')\n")
        host = self.root / "host"
        host.mkdir()
        (host / "lsfg_npu_local.c").touch()
        (host / "dxbc.inc").touch()
        (host / "lsfg_npu_params_model.o").touch()
        (host / "test_npu").touch()
        dxbc = self.root / "dxbc"
        (dxbc / "src/dxbc").mkdir(parents=True)
        (dxbc / "src/dxbc/dxbc_module.cpp").touch()
        for _ in range(2):
            register_filter.register(mpv, sdk, host, dxbc)
        self.assertEqual((mpv / "meson.build").read_text().count("video/dxbc/src/dxbc/dxbc_module.cpp"), 1)
        self.assertTrue((mpv / "video/dxbc/src/dxbc/dxbc_module.cpp").is_file())
        self.assertEqual((mpv / "meson.build").read_text().count("lsfg_npu_local.c"), 1)
        self.assertEqual((mpv / "meson.build").read_text().count("'/video/filter/lsfg', language: 'cpp'"), 1)
        self.assertTrue((mpv / "video/filter/lsfg/dxbc.inc").is_file())
        self.assertFalse((mpv / "video/filter/lsfg/lsfg_npu_params_model.o").exists())
        self.assertFalse((mpv / "video/filter/lsfg/test_npu").exists())
        self.assertEqual((mpv / "player/command.c").read_text().count('"framegen-stats"'), 1)
        self.assertEqual((mpv / "player/command.c").read_text().count("atomic_store(&fg_stats.fast, stride)"), 1)
        self.assertEqual((mpv / "filters/f_decoder_wrapper.c").read_text().count("p->fg_phase++ % stride"), 1)
        self.assertEqual((mpv / "stream/stream.h").read_text().count("fg_read_failed"), 1)
        self.assertEqual((mpv / "stream/stream.c").read_text().count("fg_read_failed = true"), 1)
        self.assertEqual((mpv / "player/loadfile.c").read_text().count("mpctx->stop_play = PT_STOP"), 1)
        self.assertEqual((mpv / "video/out/opengl/context_android.c").read_text().count('fg_swap('), 1)
        self.assertEqual((mpv / "filters/user_filters.c").read_text().count("&vf_anvil,"), 1)
        self.assertEqual((mpv / "meson.build").read_text().count("vf_anvil.c"), 1)
        self.assertEqual((mpv / "video/filter/fg_input.h").read_bytes(),
                         (register_filter.SOURCE / "fg_input.h").read_bytes())
        self.assertEqual(len(list((mpv / "video/filter").glob("*_spv.h"))), 6)
        self.assertTrue((mpv / "video/filter/lsfg_pipeline.h").is_file())
        for header in ("lsfg_queue.h", "lsfg_color.h", "lsfg_convert.h", "lsfg_hold.h", "lsfg_hybrid.h"):
            self.assertEqual((mpv / "video/filter" / header).read_bytes(),
                             (register_filter.SOURCE / header).read_bytes())
        for name in ("video.cpp", "lsfg_chain.cpp", "lsfg_generate.cpp", "lsfg_dll.cpp", "lsfg_four_chain.cpp"):
            self.assertEqual((mpv / "meson.build").read_text().count("video/lsfg_gpu/" + name), 1)
            self.assertTrue((mpv / "video/lsfg_gpu" / name).is_file())

    def test_project_page_uses_internal_navigation(self):
        root = Path(__file__).resolve().parents[1] / "app/src/main/res/xml"
        app = "{http://schemas.android.com/apk/res-auto}"
        prefs = ET.parse(root / "preferences_root.xml").getroot()
        about = next(p for p in prefs if p.get(app + "title") == "@string/project_about")
        self.assertEqual(about.get(app + "fragment"),
                         "is.xyz.mpv.preferences.PreferenceActivity$ProjectPreference")
        self.assertIsNone(about.find("intent"))
        keys = {p.get(app + "key") for p in ET.parse(root / "pref_project.xml").getroot()}
        self.assertTrue({"project_version", "project_source"} <= keys)

    def test_home_sliders_and_video_controls(self):
        res = Path(__file__).resolve().parents[1] / "app/src/main/res"
        android = "{http://schemas.android.com/apk/res/android}"

        def controls(name):
            return {n.get(android + "key"): n for n in ET.parse(res / "xml" / name).iter()}

        framegen = controls("pref_framegen.xml")
        self.assertNotIn("hardware_matrix", framegen)
        self.assertEqual(framegen["framegen_lsfg_hybrid"].get(android + "defaultValue"), "false")
        self.assertEqual(framegen["framegen_lsfg_flow"].get(android + "defaultValue"), "1280")
        arrays = ET.parse(res / "values/arrays.xml").getroot()
        values = arrays.find("./string-array[@name='lsfg_flow_values']")
        self.assertEqual([v.text for v in values], ["1024", "1280", "1536", "native"])
        for folder in ("values", "values-zh-rCN"):
            labels = ET.parse(res / folder / "arrays.xml").find("./string-array[@name='lsfg_flow_entries']")
            self.assertEqual(len(labels), len(values))
        for engine in ("anvil", "lsfg"):
            self.assertEqual(framegen[f"framegen_{engine}_auto_gpu"].get(android + "defaultValue"), "true")
        home = ET.parse(res / "layout/fragment_main_screen.xml").getroot()
        ids = [v.get(android + "id") for v in home.iter()]
        self.assertLess(ids.index("@+id/engine"), ids.index("@+id/rates"))
        self.assertLess(ids.index("@+id/rates"), ids.index("@+id/hardware"))
        sliders = list(home.iter("is.xyz.mpv.HomeSlider"))
        self.assertEqual([[v.get(android + "text") for v in slider] for slider in sliders],
                         [["关闭", "2×", "3×", "4×"], ["NPU", "@string/hardware_hybrid", "GPU"]])
        self.assertEqual(sliders[1][1].get(android + "visibility"), "gone")
        self.assertFalse({"补帧倍率", "硬件偏好"} & {v.get(android + "text") for v in home.iter()})
        self.assertEqual(controls("pref_general.xml")["save_position"].get(android + "defaultValue"), "true")
        self.assertEqual(set(controls("pref_video.xml")) - {None},
                         {"hardware_decoding", "video_grade", "picture_upscale", "picture_deband"})

    def test_statistics_labels_and_modes_match(self):
        res = Path(__file__).resolve().parents[1] / "app/src/main/res"
        for folder in ("values", "values-zh-rCN"):
            arrays = ET.parse(res / folder / "arrays.xml").getroot()
            labels = arrays.find("./string-array[@name='playback_stats_entries']")
            self.assertEqual(len(labels), 5)
        arrays = ET.parse(res / "values/arrays.xml").getroot()
        modes = arrays.find("./string-array[@name='stats_values']")
        self.assertEqual([n.text or "" for n in modes], ["", "native_fps", "video", "timing", "buffer"])


if __name__ == "__main__":
    unittest.main()
