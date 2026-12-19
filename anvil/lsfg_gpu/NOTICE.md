# LSFG Vulkan

This directory adapts the LSFG Vulkan compute chain from [DroidDeck](https://github.com/Droid-Deck/DroidDeck), ported by @maxjivi05 from Camille LaVey and the Eden Emulator Project, following [lsfg-vk](https://github.com/PancakeTAS/lsfg-vk). Copyright 2025 lsfg-vk and 2026 Eden Emulator Project. Licensed under GPL-3.0-or-later. The accompanying GPL text is in LICENSE.

FrameGen Player changes include direct Vulkan loader calls, native SPIR-V loading, in-memory DXBC conversion and an offscreen video adapter using fixed timestamps and CPU-visible staging buffers. The player uses mpv timing and has no dependency on the game compositor.

The build fetches the standalone DXVK compiler from [DroidDeck's DXBC subtree](https://github.com/Droid-Deck/DroidDeck/tree/ff0338b5d4eb738fe925afc6af5de2d9e447e3b9/app/src/main/cpp/thirdparty/dxbc). Its zlib/libpng license is packaged as `assets/lsfg/DXVK-LICENSE.md`. The compiler is used only to translate the user's local compute shaders.

No Lossless Scaling DLL, weights, or proprietary shader modules are included. Users provide a compatible file on their own device.
