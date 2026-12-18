"""Install ANVIL into a fresh or previously patched mpv 0.41 checkout."""
from pathlib import Path
import shutil
import sys

SOURCE = Path(__file__).resolve().parents[1] / "anvil/filter"


def insert(path, anchor, line):
    s = path.read_text()
    if s.count(line) == 1:
        return
    if s.count(anchor) != 1:
        raise ValueError(f"Unexpected mpv revision in {path}: {anchor}")
    path.write_text(s.replace(anchor, anchor + "\n" + line))


def register(mpv, sdk, lsfg=None):
    include = sdk.resolve() / "include"
    if not (include / "QNN/QnnInterface.h").is_file():
        raise FileNotFoundError(f"QAIRT SDK missing under {include}")
    target = mpv / "video/filter"
    for src in [SOURCE / "vf_anvil.c", *SOURCE.glob("*.h")]:
        shutil.copy2(src, target / src.name)
    host = lsfg or SOURCE.parents[1] / ".local/ci/lsfg/host"
    if not (host / "lsfg_npu_local.c").is_file():
        raise FileNotFoundError("Run bash ci/lsfg.sh first")
    shutil.copytree(host, target / "lsfg", dirs_exist_ok=True)
    sources = ", ".join(f"'video/filter/lsfg/{p.name}'" for p in sorted(host.glob("*.c")))
    insert(mpv / "filters/user_filters.h", "extern const struct mp_user_filter_entry vf_format;",
           "extern const struct mp_user_filter_entry vf_anvil;")
    insert(mpv / "filters/user_filters.c", "    &vf_format,", "    &vf_anvil,")
    insert(mpv / "meson.build", "    'video/filter/vf_format.c',", "    'video/filter/vf_anvil.c',")
    insert(mpv / "meson.build", "    'video/filter/vf_anvil.c',", f"    {sources},")
    # mpv uses GLES for display. ANVIL links the NDK Vulkan loader independently.
    insert(mpv / "meson.build", "    dependencies += cc.find_library('android')",
           "    dependencies += [cc.find_library('vulkan'), cc.find_library('dl')]")
    # QAIRT headers include both QNN/... and paths relative to include/QNN.
    shutil.copytree(include / "QNN", target / "QNN", dirs_exist_ok=True)
    insert(mpv / "meson.build", "    dependencies += [cc.find_library('vulkan'), cc.find_library('dl')]",
           "    add_project_arguments('-I' + meson.project_source_root() + '/video/filter/QNN', language: 'c')")
    # The LSFG parameter packer requires reproducible floating-point evaluation.
    insert(mpv / "meson.build", "    dependencies += [cc.find_library('vulkan'), cc.find_library('dl')]",
           "    add_project_arguments('-ffp-contract=off', language: 'c')")


if __name__ == "__main__":
    register(Path(sys.argv[1]), Path(sys.argv[2]))
