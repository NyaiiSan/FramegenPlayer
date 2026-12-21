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

    # Only the in-process video client opts into persistent HVX workers.
    # Probes and 2x keep the upstream per-dispatch lease policy.
    def patch(name, before, after):
        path = dest / name
        text = path.read_text()
        if text.count(before) != 1:
            raise ValueError(f"Unexpected {name} revision at {before}")
        path.write_text(text.replace(before, after))

    host = "lsfg_npu_local.c"
    patch("lsfg_npu_local.h", "    int corner;", "    int hold_hvx;\n    int corner;")
    patch(host, "int corner, map_static, allow_sleep;", "int corner, map_static, allow_sleep, hold_hvx;")
    patch(host, "s->corner = c->corner;", "s->hold_hvx = c->hold_hvx; s->corner = c->corner;")
    patch(host, "fo.threads = 0;", "fo.hold_hvx = s->hold_hvx;\n    fo.threads = 0;")
    # A guessed worker count is unsafe with persistent leases.
    patch("lsfg_npu_engine.c", "else\n            o.threads = 4;",
          "else {\n            o.hold_hvx = 0;\n            o.threads = 4;\n        }")
    # The pinned DSP aliases n-2 to n-1 on the first pair (tf_flow.cpp).
    patch(host, "s->history < 3 || prev_slot < 0", "s->history < 2 || prev_slot < 0")
    # DONE has unused t2 fields. Report 19.2 MHz counters separately from
    # host wait time, including the extra timestamps of 3x/4x.
    marker = "d->has_motion = (st[TFR_ST_RAN] && (flags & TFG_DO_GENERATE)) ? 1 : 0;"
    patch(host, marker, marker + """
    d->t2[0] = (int32_t)st[1];  // TFG_ST_FLOW_TICKS in tf_engine_abi.h
    d->t2[1] = (int32_t)st[TFG_ST_GEN_TICKS];
    d->t2[2] = (int32_t)st[TFG_ST_CACHE_TICKS];
    d->t2[3] = (int32_t)st[TFG_ST_MIP_TICKS];""")


if __name__ == "__main__":
    prepare(Path(sys.argv[1]), Path(sys.argv[2]))
