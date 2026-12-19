# FrameGen Player

基于 [mpv-android-anvil](https://github.com/NihilDigit/mpv-android-anvil/tree/1efc82739f6f7034cd63e7ee8b3ec5431df27467) 的 Android 本地和网络视频播放器。仅构建 ARM64，最低 Android 12。默认通过 FFmpeg 软解、Vulkan 运动补偿和 QNN HTP 上的 ANVIL-S 模型生成中间帧。也可以导入自己的模型，使用 LSFG 的 Hexagon Tier 2 或 Vulkan 路径。两种引擎均可单独设置补帧硬件。

## 手动构建

将当前仓库推送至自己的 GitHub 仓库默认分支。工作流只响应 `workflow_dispatch`，推送、PR 和标签不会自动启动构建。

1. 打开 **Actions → FrameGen Android → Run workflow**，选择分支和 `target`。
2. 选择下表中的一组。每次运行生成一个包含该组两款芯片模型的安装包。
3. 任务成功后，在运行页 **Artifacts** 下载 `FrameGen-<target>-<运行编号>` 压缩包。`unsigned-` 开头的中间产物仅在任务间传递，保留一天。解压最终压缩包得到固定密钥签名的 `FrameGen-<target>-release.apk`、`SHA256SUMS` 和记录签名证书指纹的 `SIGNING_CERT.txt`，例如 `elite` 对应 `FrameGen-elite-release.apk`。

| target | 支持的 SoC | HTP | SDK |
| --- | --- | --- | --- |
| `elite`（默认） | 8 Elite（SM8750）、8 Elite Gen 5（SM8850） | V79、V81 | QAIRT 2.42.0.251225 |
| `gen6`（实验） | 8 Elite Gen 6（SM8950）、8 Elite Gen 6 Pro（SM8975） | V85，分别生成模型 | QAIRT 2.51.1.261002 |

按 [Qualcomm SoC 对照表](https://docs.qualcomm.com/nav/home/QNN_general_overview.html?product=924033590759186372) 选择目标。应用检查 Android 上报的 `Build.SOC_MODEL` 与 APK 资源。上述列表是构建目标，尚无这四款机型的真机验证结果。其他芯片或上报未知型号的设备不开放主界面播放入口。

工作流只读仓库，不需要 NAS 凭证。运行器在线下载依赖、官方 QAIRT SDK、[ANVIL-S ONNX](https://huggingface.co/NihilDigit/anvil) 和上游两段校准视频。视频和 ONNX 校验 SHA-256。CI 从 [lsfg-hexagon 的固定提交](https://github.com/daniel-h-0/lsfg-hexagon/tree/984b772a1bc525eb90775a46e47ee87dd926b3db) 编译主机端和 Hexagon DSP 端，并运行上游主机测试。生成的模型和厂商库仅进入构建输出，不提交到 Git。上游 8 Gen 3 的 V75 模型和四段演示视频不会打进 APK。

请在仓库的 Actions Secrets 中设置 `ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEYSTORE_BASE64` 和 `ANDROID_KEYSTORE_PASSWORD`。工作流先检查四项是否齐全。原生依赖和 Gradle 构建任务不接收签名密钥。签名任务在独立运行器中下载未签名 APK，临时解码密钥，调用 `apksigner` 签名并比对证书，结束时清理临时目录。

建议将离线核对过的正式证书 SHA-256 写入仓库 Actions **变量** `ANDROID_SIGNING_CERT_SHA256`。设置后，更换密钥导致指纹变化会中止签名。留空时只核对本次 APK 与本次 keystore，无法发现整个 keystore 被替换。`SHA256SUMS` 记录 APK 文件校验值，每次构建可能不同。

这把固定密钥只保证后续产物签名身份一致。以前由每次自动 debug key 签名的测试包无法直接升级到新的固定签名包，需要卸载旧包一次，这会删除应用设置。请离线备份 keystore 和密码。丢失签名密钥后将无法用同一身份更新已安装应用。正式分发前还应核对依赖和 Qualcomm SDK 的分发条件。

## 手动签名 APK

工作流 **Sign APK** 只负责签名，不构建应用，也不运行下载的 APK。它只支持在 Actions 页面通过 **Run workflow** 手动触发，唯一的输入 `apk_url` 是未签名 APK 的 HTTP/HTTPS 直链。链接必须能被 GitHub 托管的运行器直接访问，不需要登录；预签名链接的查询参数会原样使用。工作流不在日志中打印 URL，但手动触发的输入仍会记录在 Actions 运行信息里，请勿使用长期有效、含高权限凭据的链接。

运行前请在 Actions Secrets 中配置与固定签名构建相同的 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEYSTORE_PASSWORD`，并可继续用 Actions 变量 `ANDROID_SIGNING_CERT_SHA256` 固定期望证书的 SHA-256。下载步骤不接收这些 Secret；只有校验通过的未签名 APK 才进入独立步骤使用签名密钥。重定向也仅允许 HTTP/HTTPS。

打开 **Actions → Sign APK → Run workflow**，填写 `apk_url` 后运行。工作流会下载 APK（最大 2 GiB）、检查 ZIP 完整性和 `AndroidManifest.xml`、拒绝已能通过 `apksigner verify` 的 APK，然后用仓库的固定密钥签名并核对 APK 的实际签名证书。成功后，在运行页 **Artifacts** 下载 `signed-apk-<运行编号>`，其中包含：

- `signed.apk`：已签名并校验的 APK，未做 zipalign、重打包或其他修改。
- `SHA256SUMS`：`signed.apk` 的 SHA-256，可用于核对下载文件。
- `SIGNING_CERT.txt`：本次签名证书的 SHA-256，应与 Actions 变量中的指纹一致。

产物保留 7 天。要覆盖安装设备上的已有应用，该应用必须与这里的固定签名密钥匹配且包名相同；签名身份不同的旧版需要先卸载，应用数据也会一并删除。一次运行只处理一个 APK 文件，不支持同时提交多个 split APK。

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
- **关于 FrameGen Player** 在设置首页查看安装版本、包名、开源组件和项目仓库。
- **外观** 首页、网络弹窗、播放设置和播放列表使用 Material 3，跟随系统深浅色。支持动态色的系统默认应用壁纸配色，可在「设置 → 常规 → 莫奈动态色彩」关闭。播放器中的弹窗每次打开时都会读取配色设置，视频画面保留原色。
- **播放列表** 点播放页右下角的集数或「播放设置 → 播放列表」选集。当前项带有主题色背景和播放图标，子目录名显示在文件名下方。顶部可切换随机播放和循环模式，底部可添加文件或链接。

## 播放手势与帧率调试

- 单点画面可显示或隐藏控件。控制栏保持全屏，从屏幕边缘滑动可临时调出系统导航栏。
- 播放页默认使用系统分配的窗口，不额外为摄像头留空。系统「摄像头顶部区域」设置改变应用窗口时，播放器随窗口调整。若摄像头遮挡按钮，可开启「设置 → 用户界面 → 播放控件避开摄像头」。横屏挖孔在左侧或右侧时仅避让对应一侧，顶部不会因此下移。此选项不缩小视频画面。
- 默认双击画面暂停或继续。在右侧连续点三下快进 10 秒，四下快进 20 秒，此后每多点一下增加 10 秒。左侧按相同规则后退。三击及以上保留原来的播放或暂停状态。
- 左右连点区各占画面 40%，相邻两次抬手间隔不超过 300 毫秒。左右双击会稍等片刻确认是否继续连点。升级保留已保存的手势设置，可在「设置 → 手势」调整左侧连点、中间双击和右侧连点。
- 点「软件解码」「硬件解码」或「兼容解码」查看用途并切换。使用补帧时推荐软件解码，硬件解码出现异常时可试用兼容解码。
- 长按画面 0.4 秒进入 3× 快进。临时跳过补帧，每三帧解码画面保留一帧送往后续处理。松开恢复之前的速度和暂停状态。
- 点播放页顶部 **FPS** 开关浮层，每秒采样一次，控件隐藏后仍显示。**解码**统计解码器输出的源视频帧。**呈现**统计 EGL 返回有效上屏时间戳的画面，重复时间戳只计一次。若设备不支持或尚未取得有效时间戳，显示**提交**，仅代表成功提交到显示队列的帧率。**丢帧**是 mpv 视频输出端的累计丢帧数。
- 第二行显示补帧引擎、硬件和目标帧率。下方的「申请」表示窗口向 Android 请求的刷新率，「系统」表示 Android 向应用报告的刷新率。如果显示模式与应用收到的刷新率不同，浮层会分开显示「模式」与「应用」。mpv 按应用收到的刷新率同步。实际显示帧率请看「呈现」。
- 全屏补帧时，视频层按目标帧率申请显示。目标超过 60 fps 时，窗口另行申请当前分辨率下的高刷模式。优先选能整倍显示视频帧的档位，没有匹配档位时选择最高档。若系统没有列出同分辨率高刷档，Android 14 及以上会额外收到目标帧率提示。暂停、切到后台、进入分屏或画中画、关闭补帧时释放窗口高刷请求。
- 例如 24 fps 片源在 2× 时目标为 48 fps，在 3× 时目标为 72 fps。若系统只提供 60、90、120 Hz，3× 和 4× 都会申请 120 Hz。可在「设置 → 常规 → 补帧时优先最高刷新率」让 2× 也申请最高档，可能增加耗电。刷新率由系统决定。若「申请 120 Hz」时「系统」或「应用」仍为 60 Hz，检查手机的应用刷新率和省电设置。若系统已报告 120 Hz，仍有明显丢帧，请对照解码、呈现和日志耗时。
- 排查卡顿时可在同一片段切换关闭、2×、3× 和 4×，记录两个帧率、丢帧增量和屏幕刷新率。跳转后、刚打开统计或切换片源时，等几秒再读数。

## 补帧

首页可以选择关闭、2×、3×、4×，默认 ANVIL 2×。播放时点「补帧」可切换并记住倍率。倍率旁的省略号表示尚未收到生成记录。显示「补帧不可用」时，点开可查看原因。菜单还会显示当前状态、预计输出帧率和屏幕刷新率。估算值和系统刷新率都不能证明所有中间帧均已上屏。

在「设置 → 常规」分别设置 **ANVIL 补帧硬件** 和 **LSFG 补帧硬件**。两项默认 NPU，独立保存。更换硬件不会自动更换引擎。在首页选择要使用的引擎，播放中可打开 FPS 浮层确认当前路线。所有路线均支持 2×、3× 和 4×。

| 路径 | 输入 | 实现 |
| --- | --- | --- |
| ANVIL · NPU | 1920×1080 | 正常 P 帧使用编码运动矢量，B 帧或缺少矢量时对相邻画面做分块运动估计。每对帧用 QNN 计算一次中点，3× 和 4× 时由 Vulkan 根据原帧、中点和平滑后的运动场合成其余画面，避免在播放线程逐像素合成。 |
| ANVIL · GPU | 1920×1080 | 使用运动矢量或分块估计结果，通过 Vulkan 平滑运动场并直接合成每张中间帧。该路线不运行 ANVIL-S 神经网络，画质可能与 NPU 路线不同。 |
| LSFG · NPU（实验） | 1280×720 或 1920×1080 | 将软解帧转换为 RGBA 共享缓冲，按原始宽高的 80% 估计运动。Hexagon 在每个目标时间点合成画面，再转换回 YUV 交给 mpv。3× 和 4× 时，CPU 转换上一张输出的同时，DSP 在独立缓冲区计算下一张。 |
| LSFG · GPU（实验） | 1280×720 或 1920×1080 | 使用 Vulkan 1.3 和 DLL 中的 25 个原生 SPIR-V 模块。每帧共用一次运动分析，按时间点生成 1–3 张中间帧，一次提交并读回。首次启动和跳转后需预热。 |

所有路径面向逐行、8 位 YUV420P、SDR、约 24–30 fps 的横屏视频。使用软解，固定色彩转换以 BT.709 有限范围为基准。切镜检测、缺失时间戳、时间跳变等会让相应区间保留原帧。30 fps 选择 2×、3×、4× 时分别以 60、90、120 fps 为目标，24 fps 对应 48、72、96 fps。应用向系统申请刷新率，实际结果受系统策略、屏幕、解码、推理吞吐及温度影响。高倍率出现卡顿或重影时建议降至 2×。

### 使用 LSFG

1. 在首页点引擎选择按钮，选择「导入 Lossless.dll」。使用自己持有的 Lossless Scaling 文件，最大 64 MiB。请仅导入可信来源的文件。NPU 读取模型参数，GPU 会运行其中的计算着色器。播放器不加载 Windows 可执行代码。请勿提交或上传此文件。
2. NPU 首次播放时准备模型并检测 FastRPC 和 Tier 2 能力。GPU 优先选择受支持的 FP16 模块，也可使用 FP32 模块。仅含 DXBC 的文件不支持 GPU 补帧。导入成功仅表示已复制文件。
3. 若模型、DSP 或 Vulkan 初始化失败，播放器提示后按 ANVIL 自己的硬件偏好回退。720p 等 ANVIL 不支持的输入保留原帧率。不会覆盖已保存的 LSFG 设置。
4. 从相同菜单切换引擎，更换 DLL 或删除应用内副本和参数缓存。

接入参考 [DroidDeck #3674](https://github.com/Droid-Deck/DroidDeck/pull/3674) 和 [#3999](https://github.com/Droid-Deck/DroidDeck/pull/3999)。本项目复用其底层 LSFG 引擎，由 mpv 负责视频时钟和显示，不依赖游戏窗口或系统注入。能使用 QNN 的手机仍可能拒绝运行自定义 DSP 模块。没有针对具体机型的上屏帧率承诺。

## 验证

1. 本地、SMB 和 WebDAV 分别播放同一段 1080p 30 fps 横移视频，查看各倍率下的运动、音画同步和掉帧。再测 24 fps、含 B 帧、快速切镜、暂停恢复、跳转、连续播放和退出。
2. 在 `adb logcat -s mpv` 中查找 `FrameGen: ANVIL` 或 `FrameGen: LSFG`。其中 `emitted` 为已输出的中间帧数，`input` 为输入帧数，`estimated` 为 ANVIL 使用画面估计的帧对数。通过 `ANVIL VFI` 查看滤镜启动参数。查看 `ANVIL[GPU-only]`、`LSFG[Hexagon]`、`LSFG[Vulkan]` 的阶段耗时。检查 `ANVIL: bypass`、`LSFG Vulkan: unavailable` 和 `LSFG Tier 2: unavailable`。持续播放 30 分钟还需单独测实际呈现间隔、温升和电量。
3. 收藏子目录后完全退出应用再打开，验证一键访问、修改密码、移除和错误密码不覆盖原收藏。测试深色模式、动态配色开关和横竖屏。
4. [早期可行性评估](Android-NPU-Framegen.md) 使用论文数据。当前构建基线为上述 Elite 系列。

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

本地不设置签名环境变量时，`ci/build.sh` 仍构建并输出调试测试包 `build/out/FrameGen-<target>-debug.apk`。要本地复现 Actions 的固定签名 release 构建，先把 keystore 解码为文件，再设置以下变量。

```bash
export FRAMEGEN_GROUP=elite
export ANDROID_KEYSTORE=/secure/path/framegen-release.keystore
export ANDROID_KEY_ALIAS=你的别名
read -rsp 'Key password ' ANDROID_KEY_PASSWORD
read -rsp 'Keystore password ' ANDROID_KEYSTORE_PASSWORD
export ANDROID_KEY_PASSWORD ANDROID_KEYSTORE_PASSWORD
bash ci/build.sh
unset ANDROID_KEY_PASSWORD ANDROID_KEYSTORE_PASSWORD
```

脚本支持 JKS 与 PKCS12，自动生成 `build/out/FrameGen-<target>-release.apk`、`SHA256SUMS` 和 `SIGNING_CERT.txt`，并拒绝证书与 keystore 不一致的 APK。本地可用 `REQUIRE_RELEASE_SIGNING=1` 禁止退回 debug 包。CI 只构建 unsigned release 包并在独立任务中签名。

切换到 `gen6` 时使用独立的干净检出目录并把 SDK 版本改为 `2.51.1.261002`。构建脚本会把 ANVIL 注册到 mpv v0.41.0，编译后校验 APK 签名、库文件、滤镜标记和各 SoC 模型。任何关键文件缺失都将使任务失败。

## 来源

保留 [mpv-android 许可证](LICENSE) 和原始 [ANVIL 滤镜版权声明](anvil/filter/vf_anvil.c)。算法及模型请参阅 [ANVIL 研究仓库](https://github.com/NihilDigit/anvil) 和 [论文](https://arxiv.org/abs/2603.26835)。LSFG Vulkan 计算链移植自 DroidDeck，详见[来源和许可证](anvil/lsfg_gpu/NOTICE.md)。LSFG NPU 使用 [lsfg-hexagon](https://github.com/daniel-h-0/lsfg-hexagon)，构建时一并打包其许可证和第三方声明。界面参考 [v2rayNG 的动态色开关](https://github.com/2dust/v2rayNG/pull/6067)。本项目使用了上游 mpv、FFmpeg、SMBJ、OkHttp 和 Qualcomm QAIRT 等独立组件。各组件适用各自许可，FFmpeg 构建配置开启了 GPL 和 version3。
