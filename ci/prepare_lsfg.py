"""Integrate the LSFG 3 DXBC front end into a copy of the pinned Hexagon host."""
from pathlib import Path
import shutil
import sys


def prepare(source, dest):
    shutil.copytree(source, dest, dirs_exist_ok=True)
    extra = Path(__file__).resolve().parents[1] / "anvil/lsfg_npu"
    for f in extra.glob("*.inc"):
        shutil.copy2(f, dest / f.name)
    # Keep the original symbolic algebra, shape checks, quantizer and packer.
    # The two front ends share node construction helpers private to this TU.
    with (dest / "lsfg_npu_params_spv.c").open("a") as f:
        f.write('\n#include "dxbc.inc"\n')
    path = dest / "lsfg_npu_params_model.c"
    model = path.read_text()
    changes = [
        ("int mid; } dec;", 'int mid; unsigned offset; } dec;\n#include "variant.inc"'),
        ("(uint32_t)mid + 49, &p, &len, d->e);   /* the native-FP16 twin */",
         "(uint32_t)mid + d->offset, &p, &len, d->e);"),
        ("rc = lnp_spv_analyse(p, len,", "rc = (d->offset ? lnp_spv_analyse : fg_dxbc_analyse)(p, len,"),
        ("dll_len, &in, m, flags, 0};", """dll_len, &in, m, flags, 0, 0};
    if (!fg_select_modules(&d)) {
        free(m);
        return lnp_fail(&e, ERR_FMT, "no complete LSFG 3 FP16, FP32 or DXBC module set");
    }"""),
    ]
    for before, after in changes:
        if model.count(before) != 1:
            raise ValueError(f"Unexpected lsfg-hexagon host revision at {before}")
        model = model.replace(before, after)
    path.write_text(model)


if __name__ == "__main__":
    prepare(Path(sys.argv[1]), Path(sys.argv[2]))
