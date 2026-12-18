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


def register(mpv, sdk):
    include = sdk.resolve() / "include"
    if not (include / "QNN/QnnInterface.h").is_file():
        raise FileNotFoundError(f"QAIRT SDK missing under {include}")
    target = mpv / "video/filter"
    for src in [SOURCE / "vf_anvil.c", *SOURCE.glob("*_spv.h")]:
        shutil.copy2(src, target / src.name)
    insert(mpv / "filters/user_filters.h", "extern const struct mp_user_filter_entry vf_format;",
           "extern const struct mp_user_filter_entry vf_anvil;")
    insert(mpv / "filters/user_filters.c", "    &vf_format,", "    &vf_anvil,")
    insert(mpv / "meson.build", "    'video/filter/vf_format.c',", "    'video/filter/vf_anvil.c',")
    # mpv uses GLES for display. ANVIL links the NDK Vulkan loader independently.
    insert(mpv / "meson.build", "    dependencies += cc.find_library('android')",
           "    dependencies += [cc.find_library('vulkan'), cc.find_library('dl')]")
    # QAIRT headers include both QNN/... and paths relative to include/QNN.
    shutil.copytree(include / "QNN", target / "QNN", dirs_exist_ok=True)
    insert(mpv / "meson.build", "    dependencies += [cc.find_library('vulkan'), cc.find_library('dl')]",
           "    add_project_arguments('-I' + meson.project_source_root() + '/video/filter/QNN', language: 'c')")


if __name__ == "__main__":
    register(Path(sys.argv[1]), Path(sys.argv[2]))
