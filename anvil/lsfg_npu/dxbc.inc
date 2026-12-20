// SPDX-License-Identifier: GPL-3.0-or-later
// Symbolically read the SM5 compute subset used by LSFG 3. Included by
// lsfg_npu_params_spv.c, so both front ends use identical expression nodes.
// No shader execution. Reject dynamic addressing, nonconstant branches and
// operations that cannot be represented by the Hexagon model evaluator.

enum fg_opcode {
    FG_ADD = 0, FG_DIV = 14, FG_DP4 = 17, FG_ENDIF = 21, FG_EXP2 = 25,
    FG_GE = 29, FG_IF = 31, FG_IMUL = 38, FG_INE = 39, FG_ITOF = 43,
    FG_MIN = 51, FG_MAX = 52, FG_MOV = 54, FG_MOVC = 55, FG_MUL = 56,
    FG_RESINFO = 61, FG_RET = 62, FG_SAMPLE_L = 72, FG_UTOF = 86,
    FG_DCL_TEXTURE = 88, FG_DCL_CB = 89, FG_DCL_SAMPLER = 90, FG_DCL_INPUT = 95,
    FG_DCL_TEMPS = 104, FG_DCL_FLAGS = 106, FG_DCL_GROUP = 155,
    FG_DCL_UAV = 156, FG_DCL_SHARED = 160, FG_STORE = 164
};
enum fg_kind {
    FG_TEMP = 0, FG_IMM = 4, FG_SAMPLER = 6, FG_TEXTURE = 7, FG_CB = 8,
    FG_NULL = 13, FG_UAV = 30, FG_GID = 32, FG_LID = 34
};

typedef struct {
    unsigned kind, mask, lane[4], neg, index, row;
    uint32_t literal[4];
} fg_operand;

typedef struct {
    ctx expr;
    int temp[64][4];
    unsigned count;
    int x, y;
} fg_dxbc;

// A register is untyped until an instruction reads it. Constant bit patterns
// survive MOV (in particular the integer stride in the two alpha convolutions).
static int fg_reg(const uint32_t** cursor, const uint32_t* end, fg_operand* out) {
    const uint32_t* p = *cursor;
    if (p >= end) return 0;
    uint32_t t = *p++;
    unsigned dims = (t >> 20) & 3, mode = (t >> 2) & 3;
    out->kind = (t >> 12) & 255;
    if ((t & 0x7fc00000u) || dims > 2 || mode == 3 || (t & 3) == 3) return 0;
    if (t >> 31) {
        if (p >= end) return 0;
        unsigned ext = *p++;
        if ((ext & 63) != 1 || (ext >> 31) || ((ext >> 6) & 255) > 1) return 0;
        out->neg = (ext >> 6) & 1;
    }
    if (end - p < dims) return 0;
    if (dims) out->index = *p++;
    if (dims == 2) out->row = *p++;
    if (dims != (out->kind == FG_CB ? 2u :
                 out->kind == FG_TEMP || out->kind == FG_TEXTURE ||
                 out->kind == FG_UAV || out->kind == FG_SAMPLER ? 1u : 0u)) return 0;
    out->mask = (t >> 4) & 15;
    for (unsigned i = 0; i < 4; ++i)
        out->lane[i] = !mode ? i : (t >> (mode == 1 ? 4 + i * 2 : 4)) & 3;
    if (out->kind == FG_IMM) {
        unsigned n = (t & 3) == 1 ? 1 : 4;
        if (end - p < n) return 0;
        for (int i = 0; i < 4; ++i) out->literal[i] = p[n == 1 ? 0 : i];
        p += n;
    }
    *cursor = p;
    return 1;
}

static int fg_read(fg_dxbc* d, const fg_operand* r, int i) {
    lnp_spv* s = d->expr.s;
    int v = -1;
    const unsigned lane = r->lane[i];
    switch (r->kind) {
    case FG_TEMP:
        if (r->index < d->count) v = d->temp[r->index][lane];
        break;
    case FG_IMM: {
        float f;
        memcpy(&f, &r->literal[lane], 4);
        if (isfinite(f)) v = mk_const(s, DT_F32, f, 0, 0);
        break;
    }
    case FG_GID: case FG_LID: {
        lnp_node n = {0};
        n.op = r->kind == FG_GID ? OP_GID : OP_LID;
        n.dt = DT_U32;
        n.iv[0] = lane;
        v = mk(s, n);
        break;
    }
    case FG_CB:
        if (r->index || r->row > 2) return -1;
        // Offsets in the LSFG 3 constant block, also used by LsfgConstants.
        switch (4 * r->row + lane) {
        case 2: v = ufield(&d->expr, "FirstIter", DT_U32); break;
        case 3: v = ufield(&d->expr, "FirstIterS", DT_U32); break;
        case 7: v = ufield(&d->expr, "Timestamp", DT_F32); break;
        case 8: v = ufield(&d->expr, "UiThreshold", DT_F32); break;
        }
        break;
    }
    return v >= 0 && r->neg ? un(s, OP_NEG, v, DT_F32) : v;
}

static int fg_uint(lnp_spv* s, int v) {
    if (v < 0 || s->node[v].dt == DT_U32) return v;
    if (!is_const(s, v) || s->node[v].dt != DT_F32) return -1;
    float f = (float)cval(s, v);
    uint32_t bits;
    memcpy(&bits, &f, 4);
    return mk_const(s, DT_U32, 0, bits, 1);
}

static int fg_image(const lnp_spv* s, const fg_operand* r, unsigned kind) {
    if (r->kind != kind || r->index >= LNP_MAX_IMAGES) return -1;
    int var = (kind == FG_UAV ? 32 : 1) + (int)r->index;
    return lnp_image_index(s, var) < 0 ? -1 : var;
}

static int fg_lane(fg_dxbc* d, unsigned op, const fg_operand* a, int i) {
    lnp_spv* s = d->expr.s;
    if (op == FG_SAMPLE_L || op == FG_RESINFO) {
        int var = fg_image(s, a + 1, FG_TEXTURE);
        if (var < 0) return -1;
        lnp_node n = {0};
        n.iv[0] = var;
        if (op == FG_RESINFO) {
            if (a[1].lane[i] > 1 || a[0].kind != FG_IMM || a[0].literal[0]) return -1;
            n.op = OP_SIZE;
            n.dt = DT_U32;
            n.iv[1] = a[1].lane[i];
            int size = mk(s, n);
            return size < 0 ? -1 : cvt(s, size, DT_F32, OP_U2F);
        }
        int lod = fg_read(d, a + 3, 0);
        if (a[2].kind != FG_SAMPLER || a[2].index > 1 ||
            lod < 0 || !is_const(s, lod) || cval(s, lod) != 0) return -1;
        n.op = OP_SAMPLE;
        n.dt = DT_F32;
        n.na = 2;
        for (int k = 0; k < 2; ++k)
            if ((n.a[k] = fg_read(d, a, k)) < 0) return -1;
        n.iv[1] = 64 + a[2].index;
        n.iv[2] = a[1].lane[i];
        n.iv[3] = d->x;
        n.iv[4] = d->y;
        return mk(s, n);
    }
    if (op == FG_DP4) {
        int sum = mk_const(s, DT_F32, 0, 0, 0);
        for (int k = 0; k < 4; ++k) {
            int x = fg_read(d, a, k), y = fg_read(d, a + 1, k);
            int product = bin(s, OP_MUL, x, y, DT_F32);
            sum = bin(s, OP_ADD, sum, product, DT_F32);
        }
        return sum;
    }
    int x = fg_read(d, a, i);
    if (x < 0 || op == FG_MOV) return x;
    if (op == FG_ITOF || op == FG_UTOF) {
        x = fg_uint(s, x);
        if (x < 0) return -1;
        if (op == FG_ITOF && is_const(s, x))
            return mk_const(s, DT_F32, (int32_t)s->node[x].iv[0], 0, 0);
        return cvt(s, x, DT_F32, OP_U2F);
    }
    if (op == FG_EXP2) {
        // HLSL exp(x) compiles to exp2(x * log2(e)).
        if (s->node[x].op != OP_MUL) return -1;
        for (int k = 0; k < 2; ++k) {
            int arg = s->node[x].a[k];
            if (is_const(s, arg) && cval(s, arg) == (double)1.44269504f)
                return un(s, OP_EXP, s->node[x].a[1-k], DT_F32);
        }
        return -1;
    }
    int y = fg_read(d, a + 1, i);
    if (y < 0) return -1;
    switch (op) {
    case FG_ADD: return bin(s, OP_ADD, x, y, DT_F32);
    case FG_DIV: return bin(s, OP_DIV, x, y, DT_F32);
    case FG_MUL: return bin(s, OP_MUL, x, y, DT_F32);
    case FG_IMUL:
        x = fg_uint(s, x);
        y = fg_uint(s, y);
        return bin(s, OP_IMUL, x, y, DT_U32);
    case FG_INE:
        x = fg_uint(s, x);
        y = fg_uint(s, y);
        if (x < 0 || y < 0 || !is_const(s, x) || !is_const(s, y)) return -1;
        return mk_const(s, DT_B, cval(s, x) != cval(s, y), 0, 0);
    case FG_MAX: case FG_MIN: {
        // Track max(v, lo) until the matching min(hi, ...) completes a clamp.
        if (is_const(s, x)) { int tmp = x; x = y; y = tmp; }
        if (!is_const(s, y)) return -1;
        if (is_const(s, x)) return (cval(s, x) > cval(s, y)) == (op == FG_MAX) ? x : y;
        if (op == FG_MAX) {
            int inf = mk_const(s, DT_F32, INFINITY, 0, 0);
            return inf < 0 ? -1 : mk_op(s, OP_CLAMP, DT_F32, 3, x, y, inf);
        }
        if (s->node[x].op != OP_CLAMP || !is_const(s, s->node[x].a[2]) ||
            cval(s, s->node[x].a[2]) != INFINITY) return -1;
        return mk_op(s, OP_CLAMP, DT_F32, 3, s->node[x].a[0], s->node[x].a[1], y);
    }
    case FG_GE: return bin(s, OP_STEP, y, x, DT_F32);
    case FG_MOVC: {
        int z = fg_read(d, a + 2, i);
        if (z < 0 || s->node[x].op != OP_STEP || !is_const(s, y) || !is_const(s, z) ||
            cval(s, y) != 1 || cval(s, z) != 0) return -1;
        return x;
    }
    default: return -1;
    }
}

static int fg_offset(uint32_t x) { return (int)((x & 15) ^ 8) - 8; }

static int fg_program(fg_dxbc* d, const uint32_t* p, const uint32_t* end, int stop, lnp_err* err) {
    lnp_spv* s = d->expr.s;
    int branch = 0, done = 0, group = 0;
    unsigned pc = 0;
    while (p < end && !done) {
        const uint32_t t = *p;
        unsigned op = t & 2047, len = (t >> 24) & 127;
#define FG_BAD(msg) return lnp_fail(err, LSFG_NPU_PARAMS_ESHADER, "DXBC #%u op %u: " msg, pc, op)
        if (++pc > 2048 || !len || end - p < len || (t & 0x2000 && op != FG_DCL_FLAGS))
            FG_BAD("instruction");
        const uint32_t* q = p + 1;
        p += len;
        if (op == FG_ENDIF) {
            if (!branch) FG_BAD("unmatched endif");
            branch = 0;
            continue;
        }
        if (branch && op == FG_IF) FG_BAD("nested branch");
        if (branch < 0) continue;
        if (op == FG_RET) {
            if (branch || p != end) FG_BAD("early return");
            done = 1;
            continue;
        }
        if (op == FG_DCL_GROUP) {
            unsigned tile = stop ? 32 : 8;
            if (group || len != 4 || q[0] != tile || q[1] != tile || q[2] != 1)
                FG_BAD("workgroup layout");
            group = 1;
            continue;
        }
        if (op == FG_DCL_FLAGS || op == FG_DCL_INPUT ||
            op == FG_DCL_CB || op == FG_DCL_SAMPLER || op == FG_DCL_SHARED) continue;
        if (op == FG_DCL_TEMPS) {
            if (len != 2 || !*q || *q > 64 || d->count) FG_BAD("temporary registers");
            d->count = *q;
            continue;
        }
        if (op == FG_DCL_TEXTURE || op == FG_DCL_UAV) {
            int storage = op == FG_DCL_UAV;
            fg_operand r = {0};
            if (((t >> 11) & 31) != 3 || !fg_reg(&q, p, &r) || r.kind != (storage ? FG_UAV : FG_TEXTURE) ||
                r.index >= LNP_MAX_IMAGES || s->nimg >= LNP_MAX_IMAGES) FG_BAD("image declaration");
            int var = (storage ? 32 : 1) + (int)r.index;
            if (lnp_image_index(s, var) >= 0) FG_BAD("duplicate image");
            s->img[s->nimg++] = (lnp_image){var, (int)r.index, storage};
            continue;
        }
        d->x = d->y = 0;
        for (uint32_t ext = t; ext >> 31;) {
            if (q >= p) FG_BAD("missing extension");
            ext = *q++;
            if ((ext & 63) == 1 && op == FG_SAMPLE_L) {
                d->x = fg_offset(ext >> 9);
                d->y = fg_offset(ext >> 13);
            } else if ((ext & 63) != 2 && (ext & 63) != 3) FG_BAD("extension");
        }
        fg_operand a[5] = {0};
        int na = 0;
        while (q < p) {
            if (na == 5 || !fg_reg(&q, p, &a[na])) FG_BAD("operand");
            ++na;
        }
        if (op == FG_IF) {
            int v = fg_read(d, a, 0);
            if (na != 1 || v < 0 || !is_const(s, v)) FG_BAD("dynamic branch");
            branch = (cval(s, v) != 0) == ((t >> 18) & 1) ? 1 : -1;
            continue;
        }
        if (op == FG_STORE) {
            if (na != 3 || s->nstore >= 8 || a[0].mask != 15) FG_BAD("store");
            lnp_store* st = &s->store[s->nstore++];
            st->image = fg_image(s, a, FG_UAV);
            st->x = fg_read(d, a + 1, 0);
            st->y = fg_read(d, a + 1, 1);
            st->guard = mk_const(s, DT_B, 1, 0, 0);
            if (st->image < 0 || st->x < 0 || st->y < 0 || st->guard < 0) FG_BAD("store target");
            st->nval = 4;
            for (int k = 0; k < 4; ++k)
                if ((st->val[k] = fg_read(d, a + 2, k)) < 0) FG_BAD("store value");
            if (stop && s->nstore == stop) done = 1;
            continue;
        }
        int n = op == FG_SAMPLE_L ? 5 : op == FG_MOVC || op == FG_IMUL ? 4 :
                op == FG_ITOF || op == FG_UTOF || op == FG_EXP2 || op == FG_MOV ? 2 : 3;
        fg_operand* dst = a + (op == FG_IMUL);
        if (na != n || (op == FG_IMUL && a->kind != FG_NULL) ||
            dst->kind != FG_TEMP || dst->index >= d->count || !dst->mask) FG_BAD("destination");
        int result[4] = {0};
        for (int k = 0; k < 4; ++k) {
            if (!(dst->mask & (1u << k))) continue;
            result[k] = fg_lane(d, op, dst + 1, k);
            if (result[k] < 0) FG_BAD("unsupported expression");
        }
        for (int k = 0; k < 4; ++k)
            if (dst->mask & (1u << k)) d->temp[dst->index][k] = result[k];
#undef FG_BAD
    }
    if (!group || !done || !s->nstore || branch)
        return lnp_fail(err, LSFG_NPU_PARAMS_ESHADER, "incomplete DXBC pass");
    s->poly = malloc(sizeof(*s->poly) * (size_t)s->nnode);
    if (!s->poly) return LSFG_NPU_PARAMS_ENOMEM;
    s->cpoly = s->nnode;
    for (int i = 0; i < s->nnode; ++i) s->poly[i].n = -1;
    return 0;
}

int fg_dxbc_analyse(const uint8_t* bytes, size_t size, const lnp_set* sets, int nsets,
                    int stop, lnp_spv* s, lnp_err* err) {
    memset(s, 0, sizeof(*s));
    if (size < 36 || size > MAX_BYTES || size % 4 || memcmp(bytes, "DXBC", 4))
        return lnp_fail(err, LSFG_NPU_PARAMS_EFORMAT, "invalid DXBC size or magic");
    uint32_t* w = malloc(size);
    if (!w) return LSFG_NPU_PARAMS_ENOMEM;
    memcpy(w, bytes, size);
    const uint32_t* code = NULL;
    int rc = LSFG_NPU_PARAMS_EFORMAT;
    if (w[6] != size || w[7] > 32 || w[7] > size / 4 - 8) goto out;
    for (unsigned i = 0; i < w[7]; ++i) {
        unsigned off = w[8+i];
        if (off % 4 || off < 32 + 4*w[7] || off > size - 8) goto out;
        const uint32_t* chunk = w + off / 4;
        if (chunk[1] > size - off - 8) goto out;
        if (memcmp(chunk, "SHEX", 4) && memcmp(chunk, "SHDR", 4)) continue;
        if (code || chunk[1] < 12 || chunk[1] % 4 || chunk[2] != 0x50050 ||
            chunk[3] != chunk[1] / 4) goto out;
        code = chunk + 2;
    }
    if (code) {
        fg_dxbc d = {0};
        d.expr.s = s;
        d.expr.sets = sets;
        d.expr.nsets = nsets;
        memset(d.temp, -1, sizeof(d.temp));
        rc = fg_program(&d, code + 2, code + code[1], stop, err);
    }
out:
    free(w);
    if (rc == LSFG_NPU_PARAMS_EFORMAT) lnp_fail(err, rc, "invalid DXBC container");
    if (rc) lnp_spv_free(s);
    return rc;
}
