"""Reject a build missing the actual registered filter, model or matching HTP libraries."""
import sys
import zipfile
from model import TARGETS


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
        for name in required:
            if apk.getinfo(name).file_size == 0:
                raise ValueError(f"Empty file: {name}")
        if b"ANVIL VFI frame-doubler" not in apk.read(native + "libmpv.so"):
            raise ValueError("ANVIL was not linked into libmpv")
        if len({a for a, _ in TARGETS.values()}) > 1 and len({
            apk.read(f"assets/anvil/{m}/context.serialized.bin") for m in TARGETS
        }) < len(TARGETS):
            raise ValueError("Duplicate HTP contexts")
    print("APK passed static packaging checks")


if __name__ == "__main__":
    check(sys.argv[1])
