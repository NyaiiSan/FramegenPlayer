// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only. The optional local input, weights and packed blobs never leave memory.
#include "lsfg_npu_params_int.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int fg_dxbc_analyse(const uint8_t*, size_t, const lnp_set*, int, int, lnp_spv*, lnp_err*);

static void synthetic_pass(void) {
    // A synthetic compute pass with a single store of (1,1,1,1) to out[gid].
    uint32_t cs[] = {
        0x43425844,0,0,0,0,1,0,1,36,0x58454853,0,0x50050,0,
        0x0400009b,8,8,1,
        0x0400189c,0x11e000,0,0x5555, // dcl_uav_typed
        0x060000a4,0x11e0f2,0,0x20246,0x4001,0x3f800000,
        0x0100003e,
    };
    cs[6] = sizeof cs;
    cs[10] = sizeof cs - 44;
    cs[12] = cs[10] / 4;
    lnp_spv s;
    char why[128];
    lnp_err e = {why, sizeof why};
    assert(!fg_dxbc_analyse((const uint8_t*)cs, sizeof cs, NULL, 0, 0, &s, &e));
    assert(s.nstore == 1 && s.store[0].nval == 4);
    assert(s.node[s.store[0].x].op == OP_GID && s.node[s.store[0].y].iv[0] == 1);
    assert(s.node[s.store[0].val[2]].fv == 1);
    lnp_spv_free(&s);
    cs[23] = 99; // invalid output slot
    assert(fg_dxbc_analyse((const uint8_t*)cs, sizeof cs, NULL, 0, 0, &s, &e));
}

static unsigned word(const uint8_t* p) {
    uint32_t value;
    memcpy(&value, p, sizeof value);
    return value;
}

// A synthetic PE with a shared, deliberately incomplete test program. A full
// set should reach the shader reader, a partial or mixed set must stop earlier.
static void check_variants(void) {
    uint8_t image[1024] = {'M','Z'};
    lnp_wr32(image + 60, 64);
    lnp_wr32(image + 64, 0x4550);
    lnp_wr16(image + 70, 1);
    lnp_wr16(image + 84, 240);
    lnp_wr16(image + 88, 0x20b);
    lnp_wr32(image + 216, 400);
    lnp_wr32(image + 336, sizeof image);
    uint8_t* root = image + 400;
    lnp_wr16(root + 14, 1);
    lnp_wr32(root + 16, 10);
    lnp_wr32(root + 20, 0x80000018u);
    lnp_wr16(root + 38, 23);
    lnp_wr16(root + 224 + 14, 1);
    lnp_wr32(root + 224 + 20, 248);
    lnp_wr32(root + 248, 720);
    lnp_wr32(root + 252, 20);
    const unsigned offsets[] = {49, 98, 0};
    for (int i = 0; i < 3; ++i) {
        lnp_wr32(image + 720, offsets[i] ? 0x07230203 : 0x43425844);
        for (int k = 0; k < 23; ++k) {
            lnp_wr32(root + 40 + k * 8, 280 + k + offsets[i]);
            lnp_wr32(root + 44 + k * 8, 0x800000e0u);
        }
        lsfg_npu_model* model = NULL;
        char why[128];
        assert(lsfg_npu_model_decode(image, sizeof image, 1, &model, why, sizeof why));
        assert(!model && strstr(why, "module 280:"));
        lnp_wr32(root + 40, 280 + offsets[(i+1)%3]);
        assert(lsfg_npu_model_decode(image, sizeof image, 1, &model, why, sizeof why));
        assert(!model && strstr(why, "no complete"));
    }
}

static void check_pack(const uint8_t* data, size_t len, unsigned w) {
    assert(len >= 72 && !memcmp(data, "TFP2", 4) && word(data + 4) == 2);
    assert(word(data + 8) == w && word(data + 12) == w*9/16);
    unsigned levels = word(data + 16), count = word(data + 20);
    size_t off = 72 + levels * 8;
    unsigned times = 0, chains = 0;
    for (unsigned i = 0; i < count; ++i) {
        assert(off + 16 <= len);
        unsigned tag = word(data + off), n = word(data + off + 8);
        off += 16;
        assert(n && n <= len - off);
        if (tag == 10) ++chains; // x2 and x4 midpoint use the ordinary motion chain.
        if (tag == 34) {
            assert(n >= 16 && word(data + off + 8) == levels);
            unsigned num = word(data + off), den = word(data + off + 4);
            if (den == 3 && num == 1) times |= 1;
            if (den == 3 && num == 2) times |= 2;
            if (den == 4 && num == 1) times |= 4;
            if (den == 4 && num == 3) times |= 8;
        }
        off += (n + 7u) & ~7u;
    }
    assert(off == len && chains >= levels && times == 15);
}

int main(int argc, char** argv) {
    synthetic_pass();
    check_variants();
    char why[240] = {0};
    lnp_err e = {why, sizeof why};
    lnp_spv s;
    uint32_t dummy[] = {0x43425844,0,0,0,0,1,64,1,36,0x58454853,20,0x50050,5,0,0,0};
    assert(fg_dxbc_analyse((uint8_t*)dummy, sizeof dummy, NULL, 0, 0, &s, &e) == LSFG_NPU_PARAMS_ESHADER);
    dummy[8] = 63;
    assert(fg_dxbc_analyse((uint8_t*)dummy, sizeof dummy, NULL, 0, 0, &s, &e) == LSFG_NPU_PARAMS_EFORMAT);
    if (argc < 2) return 0;
    FILE* f = fopen(argv[1], "rb");
    if (!f || fseek(f, 0, SEEK_END)) return 2;
    long n = ftell(f);
    if (n < 1024 || n > 64 * 1024 * 1024) return 2;
    rewind(f);
    uint8_t* dll = malloc(n);
    if (!dll || fread(dll, 1, n, f) != (size_t)n) return 2;
    fclose(f);
    lsfg_npu_model* model = NULL;
    unsigned flags = argc > 2 ? LSFG_NPU_PARAMS_NEAREST : 0;
    int rc = lsfg_npu_model_decode(dll, n, flags, &model, why, sizeof why);
    if (!rc) {
        uint8_t* saved = NULL;
        size_t size = 0;
        assert(!lsfg_npu_model_save(model, &saved, &size));
        lsfg_npu_model* restored = NULL;
        assert(!lsfg_npu_model_load(saved, size, dll, n, flags, &restored, why, sizeof why));
        assert(!memcmp(restored, model, sizeof(*model)));
        lsfg_npu_model_free(restored);
        free(saved);
    }
    free(dll);
    printf("model decode: rc=%d %s\n", rc, why);
    const int times[] = {1,3, 2,3, 1,4, 3,4};
    for (int w = 1024; !rc && w <= 1536; w += 256) {
        uint8_t* blob = NULL;
        size_t len = 0;
        rc = lsfg_npu_model_pack(model, w, w*9/16, times, 4, &blob, &len, why, sizeof why);
        if (!rc) check_pack(blob, len, w);
        printf("flow %dx%d: rc=%d bytes=%zu %s\n", w, w*9/16, rc, len, why);
        free(blob);
    }
    lsfg_npu_model_free(model);
    return rc;
}
