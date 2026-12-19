// Host test with FFmpeg 8. Optional argument: a raw 1920x1080 yuv420p10le clip.
#undef NDEBUG
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <libavutil/mem.h>
#include "../anvil/filter/fg_input.h"

static void test_format(SwsContext **cache, enum AVPixelFormat fmt, bool full)
{
    const int w = 1280, h = 720;
    uint8_t *src[4] = {0}, *dst[4] = {0};
    int ss[4], ds[4];
    int size = av_image_alloc(src, ss, w, h, fmt, 64);
    assert(size > 0);
    assert(av_image_alloc(dst, ds, w, h, AV_PIX_FMT_YUV420P, 64) > 0);
    memset(src[0], 0, size);
    assert(fg_input_valid(fmt, w, src, ss));
    int stride = ss[1];
    ss[1] = 1;
    assert(!fg_input_valid(fmt, w, src, ss));
    ss[1] = stride;
    bool ten = fmt == AV_PIX_FMT_YUV420P10LE || fmt == AV_PIX_FMT_YUV422P10LE ||
               fmt == AV_PIX_FMT_YUV444P10LE || fmt == AV_PIX_FMT_P010LE;
    bool interleaved = fmt == AV_PIX_FMT_NV12 || fmt == AV_PIX_FMT_NV21 || fmt == AV_PIX_FMT_P010LE;
    const int levels[3] = {100, 96, 160};
    for (int c = 0; c < 3; c++) {
        int plane = interleaved && c ? 1 : c;
        int count = interleaved && c ? 2 : 1;
        int offset = interleaved && c ? ((c - 1) ^ (fmt == AV_PIX_FMT_NV21)) : 0;
        int rows = c && (interleaved || fmt == AV_PIX_FMT_YUV420P10LE) ? h / 2 : h;
        int cols = c && fmt != AV_PIX_FMT_YUV444P && fmt != AV_PIX_FMT_YUV444P10LE ? w / 2 : w;
        for (int y = 0; y < rows; y++) {
            uint8_t *row = src[plane] + y * ss[plane];
            for (int x = 0; x < cols; x++) {
                int i = x * count + offset;
                if (ten)
                    ((uint16_t *)row)[i] = (levels[c] * 4 + 2) << (fmt == AV_PIX_FMT_P010LE ? 6 : 0);
                else
                    row[i] = levels[c];
            }
        }
    }
    assert(fg_convert_420(cache, fmt, w, h, full, src, ss, dst, ds));
    SwsContext *first = *cache;
    assert(fg_convert_420(cache, fmt, w, h, full, src, ss, dst, ds) && first == *cache);
    for (int c = 0; c < 3; c++) {
        int higher = 0;
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                int delta = dst[c][y * ds[c] + x] - levels[c];
                assert(delta == 0 || (ten && delta == 1));
                higher += delta;
            }
        }
        if (fmt == AV_PIX_FMT_YUV420P10LE)
            assert(higher > 0 && higher < 1024);
    }
    av_free(src[0]);
    av_free(dst[0]);
}

static void test_clip(SwsContext **cache, const char *path)
{
    FILE *in = fopen(path, "rb");
    assert(in);
    const int w = 1920, h = 1080;
    uint8_t *src[4], *dst[4];
    int ss[4], ds[4];
    int size = av_image_alloc(src, ss, w, h, AV_PIX_FMT_YUV420P10LE, 1);
    assert(size == w * h * 3);
    assert(av_image_alloc(dst, ds, w, h, AV_PIX_FMT_YUV420P, 64) > 0);
    int frames = 0;
    while (fread(src[0], 1, size, in) == (size_t)size) {
        assert(fg_convert_420(cache, AV_PIX_FMT_YUV420P10LE, w, h, false, src, ss, dst, ds));
        for (int c = 0; c < 3; c++) {
            for (int y = 0; y < (c ? h / 2 : h); y++) {
                const uint16_t *row = (const uint16_t *)(src[c] + y * ss[c]);
                for (int x = 0; x < (c ? w / 2 : w); x++)
                    assert(abs(4 * dst[c][y * ds[c] + x] - row[x]) <= 3);
            }
        }
        frames++;
    }
    assert(frames > 0);
    printf("Checked all samples in %d decoded 1080p Main 10 frames\n", frames);
    fclose(in);
    av_free(src[0]);
    av_free(dst[0]);
}

int main(int argc, char **argv)
{
    SwsContext *cache = NULL;
    assert(!fg_input_supported(AV_PIX_FMT_MEDIACODEC));
    assert(!fg_input_supported(AV_PIX_FMT_YUV420P12LE));
    const enum AVPixelFormat formats[] = {
        AV_PIX_FMT_YUV420P10LE, AV_PIX_FMT_P010LE, AV_PIX_FMT_NV12, AV_PIX_FMT_NV21,
        AV_PIX_FMT_YUV422P, AV_PIX_FMT_YUV444P, AV_PIX_FMT_YUV422P10LE, AV_PIX_FMT_YUV444P10LE,
    };
    for (unsigned i = 0; i < sizeof(formats) / sizeof(formats[0]); i++) {
        test_format(&cache, formats[i], false);
        test_format(&cache, formats[i], true);
    }
    if (argc == 2) test_clip(&cache, argv[1]);
    sws_freeContext(cache);
    puts("SDR conversion tests passed");
}
