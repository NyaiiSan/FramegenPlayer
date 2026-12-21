"""Reject a build missing the actual registered filter, model or matching HTP libraries."""
import sys
import zipfile
from model import TARGETS

GRADES = ("crimson", "silver", "ember", "dusk", "amber", "mist")


def check(file):
    with zipfile.ZipFile(file) as apk:
        native = "lib/arm64-v8a/"
        if any(n.startswith("lib/") and not n.startswith(native) for n in apk.namelist()):
            raise ValueError("Unexpected ABI")
        required = [native + f"lib{name}.so" for name in
                    ("player", "mpv", "avcodec", "QnnSystem", "QnnHtp", "QnnHtpPrepare")]
        for model, (arch, _) in TARGETS.items():
            required += [native + f"libQnnHtp{arch}Stub.so",
                         f"assets/anvil/{model}/libQnnHtp{arch}Skel.so",
                         f"assets/anvil/{model}/context.serialized.bin"]
        required.append("assets/lsfg/libthorflow_skel.so")
        required.append("assets/lsfg/DXVK-LICENSE.md")
        for look in GRADES:
            if apk.getinfo(f"assets/grades/{look}.rgb").file_size != 17**3 * 3:
                raise ValueError(f"Invalid video LUT: {look}")
        if any(n.lower().endswith(".dll") for n in apk.namelist()):
            raise ValueError("Private DLL must not be packaged")
        for name in required:
            if apk.getinfo(name).file_size == 0:
                raise ValueError(f"Empty file: {name}")
        mpv = apk.read(native + "libmpv.so")
        if b"fgvideo" not in apk.read(native + "libplayer.so"):
            raise ValueError("Missing directory stream registration")
        for marker in (b"ANVIL VFI", b"LSFG Tier 2", b"LSFG Vulkan", b"ANVIL[GPU-only]",
                       b"framegen-stats", b"framegen-fast", b"Java_is_xyz_mpv_MPVLib_probeLsfg",
                       b"dxbc-translated",
                       b"eglGetFrameTimestampsANDROID"):
            if marker not in mpv:
                raise ValueError(f"Missing filter in libmpv: {marker!r}")
        if len({a for a, _ in TARGETS.values()}) > 1 and len({
            apk.read(f"assets/anvil/{m}/context.serialized.bin") for m in TARGETS
        }) < len(TARGETS):
            raise ValueError("Duplicate HTP contexts")
    print("APK passed static packaging checks")


if __name__ == "__main__":
    check(sys.argv[1])
