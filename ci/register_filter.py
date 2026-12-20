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


def guard_remote_queue(mpv):
    # mpv maps both negative reads and zero bytes to EOF. Retain the error on
    # the specific stream (never globally: the next episode can be prefetched).
    insert(mpv / "stream/stream.h", "typedef struct stream {",
           "    _Atomic bool fg_read_failed;")
    insert(mpv / "stream/stream.c", "        res = s->fill_buffer(s, buf, len);",
           "    if (res < 0)\n        s->fg_read_failed = true;")
    insert(mpv / "player/loadfile.c", "terminate_playback:", """
    // A failed remote open or exhausted read retries must not consume the queue.
    // Preserve explicit playlist commands, cancellation and ordinary zero-byte EOF.
    if ((!mpctx->stop_play || mpctx->stop_play == AT_END_OF_FILE ||
         mpctx->stop_play == PT_ERROR) && mpctx->filename &&
        strncmp(mpctx->filename, "fgvideo://net-", sizeof("fgvideo://net-") - 1) == 0)
    {
        struct stream *fg_stream = mpctx->demuxer ? mpctx->demuxer->stream : NULL;
        if ((fg_stream && fg_stream->fg_read_failed) ||
            (!mpctx->demuxer && mpctx->error_playing == MPV_ERROR_LOADING_FAILED)) {
            MP_ERR(mpctx, "FrameGen: remote queue read failed\\n");
            mpctx->stop_play = PT_STOP;
        }
    }""")


def instrument(mpv):
    guard_remote_queue(mpv)
    decoder = mpv / "filters/f_decoder_wrapper.c"
    insert(decoder, '#include "osdep/timer.h"', '#include "video/filter/fg_counters.h"')
    insert(decoder, "        mpi->nominal_fps = p->fps;",
           "        atomic_fetch_add_explicit(&fg_stats.decoded, 1, memory_order_relaxed);")
    insert(decoder, "struct priv {", "    unsigned fg_phase;")
    # Upgrade previously instrumented 3x-only checkouts in place.
    old = decoder.read_text()
    if "p->fg_phase++ % 3" in old:
        decoder.write_text(old.replace("if (!atomic_load(&fg_stats.fast)) {",
                                       "int stride = atomic_load(&fg_stats.fast);\n        if (stride <= 1) {")
                              .replace("p->fg_phase++ % 3", "p->fg_phase++ % stride"))
    insert(decoder, "    process_output_frame(p, frame);", """    if (frame.type == MP_FRAME_VIDEO) {
        int stride = atomic_load(&fg_stats.fast);
        if (stride <= 1) {
            p->fg_phase = 0;
        } else if (p->fg_phase++ % stride) {
            mp_frame_unref(&frame);
            mp_filter_internal_mark_progress(p->decf);
            return;
        }
    }""")
    egl = mpv / "video/out/opengl/context_android.c"
    insert(egl, '#include "context.h"', '#include "video/filter/fg_display.h"')
    insert(egl, "    EGLSurface egl_surface;", "    struct fg_display display;")
    swap = "    eglSwapBuffers(p->egl_display, p->egl_surface);"
    wrapped = "    fg_swap(&p->display, p->egl_display, p->egl_surface);"
    text = egl.read_text()
    if wrapped not in text:
        if text.count(swap) != 1:
            raise ValueError("Unexpected EGL swap implementation")
        egl.write_text(text.replace(swap, wrapped))
    cmd = mpv / "player/command.c"
    insert(cmd, '#include "common/common.h"', '#include "video/filter/fg_counters.h"')
    insert(cmd, '    {"frame-drop-count", mp_property_frame_drop_vo},',
           '    {"framegen-stats", mp_property_framegen_stats},\n    {"framegen-fast", mp_property_framegen_fast},')
    marker = "static int mp_property_frame_drop_vo("
    function = """struct fg_counters fg_stats;

static int mp_property_framegen_fast(void *ctx, struct m_property *prop,
                                     int action, void *arg)
{
    if (action == M_PROPERTY_SET) {
        int stride = *(int *)arg;
        if (stride < 0 || stride > 16)
            return M_PROPERTY_ERROR;
        atomic_store(&fg_stats.fast, stride);
        return M_PROPERTY_OK;
    }
    return m_property_int_ro(action, arg, atomic_load(&fg_stats.fast));
}

static int mp_property_framegen_stats(void *ctx, struct m_property *prop,
                                      int action, void *arg)
{
    if (action == M_PROPERTY_GET)
        atomic_store(&fg_stats.until, mp_time_ns() + 2500000000LL);
    char data[96];
    snprintf(data, sizeof(data), "%u %u %u %d", atomic_load(&fg_stats.decoded),
             atomic_load(&fg_stats.submitted), atomic_load(&fg_stats.presented),
             (int)atomic_load(&fg_stats.verified));
    return m_property_strdup_ro(action, arg, data);
}

"""
    text = cmd.read_text()
    if "atomic_store(&fg_stats.fast, *(bool *)arg);" in text:
        start = text.index("struct fg_counters fg_stats;")
        text = text[:start] + text[text.index(marker, start):]
    if function not in text:
        if text.count(marker) != 1:
            raise ValueError("Unexpected mpv command implementation")
        cmd.write_text(text.replace(marker, function + marker))


def register(mpv, sdk, lsfg=None, dxbc=None):
    include = sdk.resolve() / "include"
    if not (include / "QNN/QnnInterface.h").is_file():
        raise FileNotFoundError(f"QAIRT SDK missing under {include}")
    target = mpv / "video/filter"
    for src in [SOURCE / "vf_anvil.c", *SOURCE.glob("*.h")]:
        shutil.copy2(src, target / src.name)
    instrument(mpv)
    host = lsfg or SOURCE.parents[1] / ".local/ci/lsfg-host"
    if not (host / "lsfg_npu_local.c").is_file():
        raise FileNotFoundError("Run bash ci/lsfg.sh first")
    shutil.copytree(host, target / "lsfg", dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns("*.o", "test_npu"))
    gpu = SOURCE.parent / "lsfg_gpu"
    shutil.copytree(gpu, mpv / "video/lsfg_gpu", dirs_exist_ok=True)
    gpu_sources = ", ".join(f"'video/lsfg_gpu/{p.name}'" for p in sorted(gpu.glob("*.cpp")))
    dxbc = dxbc or SOURCE.parents[1] / ".local/ci/droiddeck/app/src/main/cpp/thirdparty/dxbc"
    if not (dxbc / "src/dxbc/dxbc_module.cpp").is_file():
        raise FileNotFoundError("Run bash ci/lsfg.sh to prepare the DXBC translator")
    shutil.copytree(dxbc, mpv / "video/dxbc", dirs_exist_ok=True)
    dxbc_sources = ", ".join(f"'video/dxbc/{p.relative_to(dxbc).as_posix()}'"
                             for p in sorted((dxbc / "src").glob("*/*.cpp")))
    sources = ", ".join(f"'video/filter/lsfg/{p.name}'" for p in sorted(host.glob("*.c")))
    insert(mpv / "filters/user_filters.h", "extern const struct mp_user_filter_entry vf_format;",
           "extern const struct mp_user_filter_entry vf_anvil;")
    insert(mpv / "filters/user_filters.c", "    &vf_format,", "    &vf_anvil,")
    insert(mpv / "meson.build", "    'video/filter/vf_format.c',", "    'video/filter/vf_anvil.c',")
    insert(mpv / "meson.build", "    'video/filter/vf_anvil.c',", f"    {sources},")
    insert(mpv / "meson.build", "    'video/filter/vf_anvil.c',", f"    {gpu_sources},")
    insert(mpv / "meson.build", "    'video/filter/vf_anvil.c',", f"    {dxbc_sources},")
    insert(mpv / "meson.build", "    dependencies += cc.find_library('android')",
           "    add_languages('cpp', native: false)\n"
           "    add_project_arguments('-I' + meson.project_source_root() + '/video/filter/lsfg', language: 'cpp')\n"
           "    foreach sub : ['dxbc', 'dxvk', 'spirv', 'util']\n"
           "        add_project_arguments('-isystem' + meson.project_source_root() + '/video/dxbc/include/' + sub, language: 'cpp')\n"
           "    endforeach\n"
           "    add_project_link_arguments('-static-libstdc++', language: 'cpp')\n"
           "    dependencies += cc.find_library('log')")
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
