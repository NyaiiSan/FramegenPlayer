// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif
struct lsfg_gpu;
struct lsfg_gpu *lsfg_gpu_open(const char *dll, int width, int height, int multiplier, int flow_width);
struct lsfg_gpu *lsfg_gpu_open_fourth(const char *dll, int width, int height, int multiplier, int flow_width);
void lsfg_gpu_close(struct lsfg_gpu *gpu);
// Mapped coherent RGBA8 planes. Slot 0 is input, slots 1..multiplier-1 are output.
uint8_t *lsfg_gpu_pixels(struct lsfg_gpu *gpu, int slot);
// Input is tightly packed. Mapped storage images may have padded output rows.
int lsfg_gpu_output_pitch(struct lsfg_gpu *gpu);
int lsfg_gpu_run(struct lsfg_gpu *gpu, unsigned history);
#ifdef __cplusplus
}
#endif
