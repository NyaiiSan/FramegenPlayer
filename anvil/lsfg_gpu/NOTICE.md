# LSFG Vulkan

This directory adapts the LSFG Vulkan compute chain from [DroidDeck](https://github.com/Droid-Deck/DroidDeck), ported by @maxjivi05 from Camille LaVey and the Eden Emulator Project, following [lsfg-vk](https://github.com/PancakeTAS/lsfg-vk). Copyright 2025 lsfg-vk and 2026 Eden Emulator Project. Licensed under GPL-3.0-or-later. The accompanying GPL text is in LICENSE.

FrameGen Player changes include direct Vulkan loader calls, native SPIR-V resource loading without a DXBC translator or shader cache, and an offscreen video adapter using fixed timestamps and CPU-visible staging buffers. The player uses mpv timing and has no dependency on the game compositor.

No Lossless Scaling DLL, weights, or proprietary shader modules are included. Users provide a compatible file on their own device.
