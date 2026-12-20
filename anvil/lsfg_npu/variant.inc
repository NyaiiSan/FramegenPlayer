// SPDX-License-Identifier: GPL-3.0-or-later
// Included after the pinned host's PE reader and dec definition.
int fg_dxbc_analyse(const uint8_t*, size_t, const lnp_set*, int, int, lnp_spv*, lnp_err*);

// Never mix variants within a model. A header match only selects a decoder.
// Every pass must still satisfy the DSP's original grid and weight checks.
static int fg_select_modules(dec* d) {
    const unsigned offsets[] = {49, 98, 0};
    for (int i = 0; i < 3; ++i) {
        unsigned id = 280;
        for (; id <= 302; ++id) {
            const uint8_t* p;
            size_t n;
            uint32_t magic;
            if (pe_resource(d->dll, d->n, id + offsets[i], &p, &n, NULL) ||
                n < 20 || n % 4 || rd32(p, n, 0, &magic) ||
                magic != (offsets[i] ? 0x07230203u : 0x43425844u)) break;
        }
        if (id == 303) {
            d->offset = offsets[i];
            return 1;
        }
    }
    return 0;
}
