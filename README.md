# FrameGen Player

基于 [mpv-android-anvil](https://github.com/NihilDigit/mpv-android-anvil/tree/1efc82739f6f7034cd63e7ee8b3ec5431df27467) 的 Android 本地和网络视频播放器。仅构建 ARM64，最低 Android 12。默认通过 FFmpeg 软解、Vulkan 运动补偿和 QNN HTP 上的 ANVIL-S 模型生成中间帧；也可在设置中选择不依赖 NPU 模型、完全由 Vulkan GPU 生成中间帧的 ANVIL GPU 路径。还可以导入自己的模型，试用 DroidDeck 同源的 LSFG Hexagon Tier 2；LSFG 独立提供 NPU 与 GPU 选项，其中 GPU 目前是 ANVIL Vulkan 兼容路径，不是原版 LSFG GPU 着色器。

## 手动构建

将当前仓库推送至自己的 GitHub 仓库默认分支。工作流只响应 `workflow_dispatch`，推送、PR 和标签不会自动启动构建。

1. 打开 **Actions → FrameGen Android → Run workflow**，选择分支和 `target`。
2. 选择下表中的一组。每次运行生成一个包含该组两款芯片模型的安装包。
3. 任务成功后，在运行页 **Artifacts** 下载对应的压缩包。解压得到固定密钥签名的 `FrameGen-<target>-release.apk`、`SHA256SUMS` 和记录签名证书指纹的 `SIGNING_CERT.txt`，例如 `elite` 对应 `FrameGen-elite-release.apk`。

| target | 支持的 SoC | HTP | SDK |
| --- | --- | --- | --- |
| `elite`（默认） | 8 Elite（SM8750）、8 Elite Gen 5（SM8850） | V79、V81 | QAIRT 2.42.0.251225 |
| `gen6`（实验） | 8 Elite Gen 6（SM8950）、8 Elite Gen 6 Pro（SM8975） | V85，分别生成模型 | QAIRT 2.51.1.261002 |

按 [Qualcomm SoC 对照表](https://docs.qualcomm.com/nav/home/QNN_general_overview.html?product=924033590759186372) 选择目标。应用检查 Android 上报的 `Build.SOC_MODEL` 与 APK 资源。上述列表是构建目标，尚无这四款机型的真机验证结果。其他芯片或上报未知型号的设备默认不开放 NPU 补帧；在设置中选择 ANVIL GPU 或 LSFG GPU 兼容路径后可以尝试纯 Vulkan 补帧。

工作流只读仓库，不需要 NAS 凭证。运行器在线下载依赖、官方 QAIRT SDK、[ANVIL-S ONNX](https://huggingface.co/NihilDigit/anvil) 和上游两段校准视频。视频和 ONNX 校验 SHA-256。CI 从 [lsfg-hexagon 的固定提交](https://github.com/daniel-h-0/lsfg-hexagon/tree/984b772a1bc525eb90775a46e47ee87dd926b3db) 编译主机端和 Hexagon DSP 端，并运行上游主机测试。生成的模型和厂商库仅进入构建输出，不提交到 Git。上游 8 Gen 3 的 V75 模型和四段演示视频不会打进 APK。

工作流需要四个仓库 Secrets：`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`。它会把 keystore 解码到临时目录，以 `apksigner` 对 unsigned release APK 签名，将 APK 的证书 SHA-256 与固定 keystore 比对，任务结束后删除临时密钥。指纹或密码不匹配时构建失败，不会上传未验证的 APK。密钥本身不会进入产物或仓库；`SHA256SUMS` 是 APK 字节校验和，同一把密钥不保证不同构建的 APK SHA-256 相同。

这把固定密钥只保证后续产物签名身份一致。以前由每次自动 debug key 签名的测试包无法直接升级到新的固定签名包，需要卸载旧包一次，这会删除应用设置。keystore 和密码必须离线备份；丢失签名密钥后将无法用同一身份更新已安装应用。正式分发前还应核对依赖和 Qualcomm SDK 的分发条件。

## 使用

- **本地** 可通过系统选择器打开单个视频，或点「播放目录」并授权访问文件夹。
- **目录播放** 本地、SMB 和 WebDAV 都会递归扫描子目录，按相对路径和数字自然排序（第 2 集排在第 10 集前）。浏览网络目录时点「播放整个目录（含子目录）」。扫描可以取消，无法完整读取的目录会提示，网络目录最多向下扫描 64 层。播放时可点上一集、下一集或底部集数打开列表选集，网络文件按需连接。
- **历史播放目录** 首页收藏夹上方保留最近一次成功播放的目录。点卡片直接恢复当时扫描出的列表，从上次播放的那一集开头播放。打开单个视频不会替换记录。目录有变化时，点「管理 → 重新扫描」更新列表，找不到原视频时从第一项开始。
- 历史列表和集数加密保存在应用私有的免备份目录。本地目录会保留只读授权，权限失效时需重新选择。网络目录会复用收藏夹中的登录信息。需要认证的目录如果没有对应收藏，恢复时需重新登录。「管理 → 清除记录」会删除历史并释放对应的本地目录授权，保留原视频和收藏夹。
- **SMB** 输入 `smb://192.168.1.20/Movies` 或 `smb://nas:445/Movies/电影`。支持 SMB2/3、访客或用户名密码，可使用 `域名\用户名`。需要填写共享名，不做局域网扫描。
- **WebDAV** 输入目录地址，例如 `https://nas.example.org/remote.php/dav/files/alice/`。支持匿名和 Basic 认证。HTTPS 仍校验证书。在可信局域网可填 `http://192.168.1.20:8080/dav/`，有账号时确认风险后连接，收藏时会记住该选择。HTTP 会明文传输凭据和内容，带认证时仅允许内网、链路本地或回环地址，不经过代理。服务端须支持 `PROPFIND Depth: 1`、字节 Range 请求和带完整文件长度的 `206 Content-Range`。请使用最终目录地址，客户端不跟随重定向。
- 打开文件夹后选择视频，支持返回上级目录。网络文件通过 Android 只读代理文件描述符交给 mpv，按需读取并缓存 1 MiB 窗口。未收藏时，账号和密码只用于本次连接。
- **收藏夹** 在连接框勾选「加入收藏夹」，可填自定义名称。首次读取成功后保存。也可以进入子文件夹后选择「收藏此处」。点首页收藏直接打开，点「管理」编辑或移除。编辑时仅当地址和用户名都未变，密码留空才会沿用原密码。
- 收藏名称、路径、账户和密码使用 Android Keystore 中的 AES 密钥和 GCM 加密，保存在应用私有的免备份目录，卸载或清空应用数据会丢失。设备已解锁时，打开播放器即可访问收藏的共享。远程播放位置和断线自动重连暂不支持。
- **外观** 首页、网络弹窗及设置使用 Material 3，跟随系统深浅色。支持动态色的系统默认应用壁纸配色，可在「设置 → 常规 → 莫奈动态色彩」关闭。视频画面保留原色，进度条和倍率等控件使用强调色。

## 播放手势与帧率调试

- 单点画面可显示或隐藏控件。控制栏保持全屏，从屏幕边缘滑动可临时调出系统导航栏。
- 播放页默认使用系统分配的窗口，不额外为摄像头留空。系统「摄像头顶部区域」设置改变应用窗口时，播放器随窗口调整。若摄像头遮挡按钮，可开启「设置 → 用户界面 → 播放控件避开摄像头」。横屏挖孔在左侧或右侧时仅避让对应一侧，顶部不会因此下移。此选项不缩小视频画面。
- 默认双击画面暂停或继续。在右侧连续点三下快进 10 秒，四下快进 20 秒，此后每多点一下增加 10 秒。左侧按相同规则后退。三击及以上保留原来的播放或暂停状态。
- 左右连点区各占画面 40%，相邻两次抬手间隔不超过 300 毫秒。左右双击会稍等片刻确认是否继续连点。升级保留已保存的手势设置，可在「设置 → 手势」调整左侧连点、中间双击和右侧连点。
- 点「软件解码」「硬件解码」或「兼容解码」查看用途并切换。使用补帧时推荐软件解码，硬件解码出现异常时可试用兼容解码。
- 长按画面 0.4 秒进入 3× 快进。临时跳过补帧，每三帧解码画面保留一帧送往后续处理。松开恢复之前的速度和暂停状态。
- 点播放页顶部 **FPS** 开关浮层，每秒采样一次，控件隐藏后仍显示。**解码**统计解码器输出的源视频帧。**呈现**统计 EGL 返回有效上屏时间戳的画面，重复时间戳只计一次。若设备不支持或尚未取得有效时间戳，显示**提交**，仅代表成功提交到显示队列的帧率。**丢帧**是 mpv 视频输出端的累计丢帧数。
- 排查卡顿时可在同一片段切换关闭、2×、3× 和 4×，记录两个帧率、丢帧增量和屏幕刷新率。跳转后、刚打开统计或切换片源时，等几秒再读数。

## 补帧

首页可以选择关闭、2×、3×、4×，默认 ANVIL 2×。播放时点「补帧」可切换并记住倍率。倍率旁的省略号表示尚未收到生成记录。显示「补帧不可用」时，点开可查看原因。菜单还会显示当前状态、预计输出帧率和屏幕刷新率。估算值和系统刷新率都不能证明所有中间帧均已上屏。

「设置 → 常规」提供两个独立开关：

- **ANVIL 补帧硬件**（`framegen_hardware`）：选择 ANVIL 使用 **NPU** 或 **GPU**，默认 NPU。只影响 ANVIL。
- **LSFG 补帧硬件**（`framegen_lsfg_hardware`）：选择 LSFG 使用 **NPU · Hexagon Tier 2** 或 **GPU · ANVIL 兼容**，默认 NPU。当前仓库只包含 Hexagon Tier 2 引擎及其主机适配器，没有原版 LSFG 的 GPU 着色器链，因此 GPU 选项明确改用不加载 LSFG 权重的 ANVIL Vulkan GPU 后端；它不是原版 LSFG GPU 实现。`Lossless.dll` 缺失或 LSFG 初始化失败时仍按 ANVIL 自身硬件偏好运行。

两个开关互不改写。首页会同时显示当前实际路径，例如 `LSFG · NPU / Hexagon Tier 2`、`LSFG · GPU（ANVIL 兼容）`、`ANVIL · GPU` 或 `ANVIL · NPU`。播放中返回设置切换任一硬件，继续播放时会重建补帧滤镜并生效。

| 路径 | 输入 | 实现 |
| --- | --- | --- |
| ANVIL · NPU（默认） | 1920×1080 | 正常 P 帧使用编码运动矢量，B 帧或缺少矢量时对相邻画面做分块运动估计。每对原帧用 QNN 计算一次中点；3×、4× 的其他时刻由原帧、中点和同一份 GPU 平滑运动场在 Vulkan compute 中生成，不再在播放线程上用 CPU 逐像素补偿。 |
| ANVIL · GPU | 1920×1080 | 不加载 QNN、HTP 库或 NPU 模型。运动矢量或分块估计得到的光流在 Vulkan 中平滑后，每个目标时间点都由着色器直接对相邻两张原帧做时间维插值。GPU 模式不增加 NPU 推理次数，适合 NPU 不开放或需要给其他任务留出 NPU 的设备；没有 ANVIL-S 残差修正，画质和速度应与 NPU 模式分开实测。 |
| LSFG · NPU / Hexagon Tier 2（实验） | 1280×720 或 1920×1080 | 将软解帧转换为 RGBA 共享缓冲，按原始宽高的 80% 估计运动。Hexagon 在每个目标时间点合成画面，再转换回 YUV 交给 mpv。首次启动和跳转后需预热。 |
| LSFG · GPU（兼容路径） | 1920×1080 | 当前不执行 LSFG 的 GPU 管线，而是使用上面的 ANVIL GPU 后端；因此不受 Lossless.dll 权重和 Hexagon 可用性限制，但画风与性能属于 ANVIL GPU，不应当作原版 LSFG GPU 的测试结果。 |

这些路径面向逐行、8 位 YUV420P、SDR、约 24–30 fps 的横屏视频。使用软解，固定色彩转换以 BT.709 有限范围为基准。切镜检测、缺失时间戳、时间跳变等会让相应区间保留原帧。30 fps 选择 2×、3×、4× 时分别以 60、90、120 fps 为目标，24 fps 对应 48、72、96 fps。应用向系统申请刷新率，实际结果受系统策略、屏幕、解码、推理吞吐及温度影响。高倍率出现卡顿或重影时建议降至 2×。

高倍率优化的关键不是增加 NPU 推理次数：每对原帧仍然只计算一个中点，3× 需要再合成 1 张、4× 需要再合成 2 张。旧实现把这几张交给播放线程上的单线程 CPU 补偿，倍率越高越容易阻塞输入和 HTP 流水；现在 NPU 路径的分段原帧→中点、中点→原帧也交给 Vulkan，3×/4× 与 2× 不再增加 CPU 逐像素工作量。GPU 路径则把全部中间帧直接留在 GPU 上完成。两者仍受解码、显示队列、GPU 频率与温控影响，真机是否不掉帧应以「呈现」和 mpv「丢帧」读数为准。

### 使用 LSFG

1. 在首页点「ANVIL ▾」，选择「导入 Lossless.dll」。使用自己持有的 Lossless Scaling 文件，最大 64 MiB。仅在本地解析模型数据，不执行 Windows DLL。请勿提交或上传此文件。
2. 第一次播放时，服务准备模型并检测 FastRPC 和 Tier 2 能力。首次准备期间保留原帧。导入成功仅表示已复制文件。模型不兼容、DSP 不开放、映射失败或调用超时时尝试回到按 ANVIL 自身的硬件偏好运行；LSFG 的 NPU/GPU 选择不会被改写。720p 等 ANVIL GPU 不支持的输入按原帧率播放。
3. 从相同菜单切换引擎，更换 DLL 或删除应用内副本和参数缓存。

接入参考 [DroidDeck #3674](https://github.com/Droid-Deck/DroidDeck/pull/3674) 和 [#3999](https://github.com/Droid-Deck/DroidDeck/pull/3999)。本项目复用其底层 LSFG 引擎，由 mpv 负责视频时钟和显示，不依赖游戏窗口或系统注入。能使用 QNN 的手机仍可能拒绝运行自定义 DSP 模块。没有针对具体机型的上屏帧率承诺。

LSFG 的 Hexagon 路径为输入帧和最多三张生成帧分配了独立 DMA 共享槽。3×/4× 时，主机在收到第 k 张结果后立刻提交第 k+1 个时间点，并在 Hexagon 计算 k+1 的同时用 `sws_scale` 把第 k 张 RGBA 转回 YUV；相邻结果使用不同输出槽，不会互相覆盖。2× 只有一张结果，没有可重叠的后继合成。这个优化隐藏部分 CPU 转换和 RPC 等待，不改变 LSFG 算法或画质，也不会减少每个时间点所需的 Hexagon 合成次数。

## 验证

1. 本地、SMB 和 WebDAV 分别播放同一段 1080p 30 fps 横移视频，查看各倍率下的运动、音画同步和掉帧。再测 24 fps、含 B 帧、快速切镜、暂停恢复、跳转、连续播放和退出。
2. 在 `adb logcat -s mpv` 中查找 `ANVIL VFI: NPU x3`、`ANVIL VFI: GPU x3`、`FrameGen: ANVIL`、`FrameGen: LSFG` 或 `LSFG[Hexagon]`。`ANVIL VFI` 给出实际滤镜参数；`FrameGen` 的 `emitted` 为已输出的中间帧数，`input` 为输入帧数，`estimated` 为 ANVIL 使用画面估计的帧对数。GPU 路径的前缀是 `ANVIL[GPU-only]`，不应出现 `QNN: initialized`；NPU 路径的 3×/4× 非中点帧由 GPU 生成，前缀仍为 `ANVIL[GPU/Q/async]`。`LSFG[Hexagon]` 的 `input`、`rpc`、`dsp`、`output`、`overlapped` 分别给出输入与输出转换、主机 RPC 等待、服务自报 Hexagon 时间及重叠次数；3×/4× 稳定后 `overlapped` 应分别为 1、2。检查 `ANVIL: bypass` 和 `LSFG Tier 2: unavailable`。持续播放 30 分钟还需单独测实际呈现间隔、温升和电量。
3. 收藏子目录后完全退出应用再打开，验证一键访问、修改密码、移除和错误密码不覆盖原收藏。测试深色模式、动态配色开关和横竖屏。
4. 在设置中分别切换 ANVIL 与 LSFG 的 NPU / GPU 选项后返回首页，确认首页路径和 `ANVIL VFI` / `LSFG[Hexagon]` 日志与实际后端一致。同一段 1080p 30 fps 横移视频测 ANVIL NPU、ANVIL GPU、LSFG NPU、LSFG GPU 兼容在 2×、3×、4× 下的呈现帧率、丢帧增量、发热和观感；LSFG NPU 另外记录各阶段耗时，验证 3×/4× 的 `overlapped` 次数。再测试播放中切换两类硬件、LSFG GPU 不加载 LSFG 权重、LSFG NPU 初始化失败后回退 ANVIL、不支持 NPU 型号的 GPU 路径，以及初始化失败时恢复原帧率。这些是待真机完成的验收项，自动化测试只覆盖时间点、流水槽位、编译、打包和偏好解析。
5. [早期可行性评估](Android-NPU-Framegen.md) 使用论文数据。当前构建基线为上述 Elite 系列。

## 开发

Android 层需要 JDK 17 和 Android SDK 35。运行 `./gradlew :app:testDefaultDebugUnitTest` 及 `python3 ci/test_build.py`。直接用 Gradle 只能检查应用层，完整安装包还需要原生播放器、厂商库和模型。

完整构建使用 Ubuntu 24.04 x86_64、Clang/LLD 18、Docker、Android SDK 和 NDK r29。以 [手动工作流](.github/workflows/build.yml) 的步骤为准。对应工具全部就绪后，在干净的检出目录运行以下命令。

```bash
export FRAMEGEN_GROUP=elite
bash ci/lsfg.sh
bash ci/prepare.sh
export QAIRT_SDK_ROOT="$PWD/.local/ci/qairt/2.42.0.251225"
bash ci/build.sh
```

本地不设置签名环境变量时，`ci/build.sh` 仍构建并输出调试测试包 `build/out/FrameGen-<target>-debug.apk`。要本地复现 Actions 的固定签名 release 构建，先把 keystore 解码为文件，再设置：

```bash
export FRAMEGEN_GROUP=elite
export ANDROID_KEYSTORE=/secure/path/framegen-release.keystore
export ANDROID_KEY_ALIAS=你的别名
export ANDROID_KEY_PASSWORD=你的密钥密码
export ANDROID_KEYSTORE_PASSWORD=你的keystore密码
bash ci/build.sh
```

脚本支持 JKS 与 PKCS12，自动生成 `build/out/FrameGen-<target>-release.apk`、`SHA256SUMS` 和 `SIGNING_CERT.txt`，并拒绝证书与 keystore 不一致的 APK。CI 使用 `REQUIRE_RELEASE_SIGNING=1` 强制要求签名环境，避免 secrets 缺失时静默退回 debug 包。

切换到 `gen6` 时使用独立的干净检出目录并把 SDK 版本改为 `2.51.1.261002`。构建脚本会把 ANVIL 注册到 mpv v0.41.0，编译后校验 APK 签名、库文件、滤镜标记和各 SoC 模型。任何关键文件缺失都将使任务失败。

## 来源

保留 [mpv-android 许可证](LICENSE) 和原始 [ANVIL 滤镜版权声明](anvil/filter/vf_anvil.c)。算法及模型请参阅 [ANVIL 研究仓库](https://github.com/NihilDigit/anvil) 和 [论文](https://arxiv.org/abs/2603.26835)。LSFG 使用 [lsfg-hexagon](https://github.com/daniel-h-0/lsfg-hexagon)，构建时一并打包其许可证和第三方声明。界面参考 [v2rayNG 的动态色开关](https://github.com/2dust/v2rayNG/pull/6067)。本项目使用了上游 mpv、FFmpeg、SMBJ、OkHttp 和 Qualcomm QAIRT 等独立组件。各组件适用各自许可，FFmpeg 构建配置开启了 GPL 和 version3。
