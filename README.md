# FrameGen Player

基于 [mpv-android-anvil](https://github.com/NihilDigit/mpv-android-anvil/tree/1efc82739f6f7034cd63e7ee8b3ec5431df27467) 的 Android 本地和网络视频播放器。仅构建 ARM64，最低 Android 12。播放器通过 FFmpeg 软解获取运动矢量，Vulkan 对齐画面，Qualcomm QNN HTP 运行 ANVIL-S INT8 模型，最后由 GPU 合成中间帧。

## 手动构建

将当前仓库推送至自己的 GitHub 仓库默认分支。工作流只响应 `workflow_dispatch`，推送、PR 和标签不会自动启动构建。

1. 打开 **Actions → FrameGen Android → Run workflow**，选择分支和 `target`。
2. 选择下表中的一组。每次运行生成一个包含该组两款芯片模型的安装包。
3. 任务成功后，在运行页 **Artifacts** 下载对应的压缩包，解压得到 `FrameGen-Elite-debug.apk` 和 `SHA256SUMS`。

| target | 支持的 SoC | HTP | SDK |
| --- | --- | --- | --- |
| `elite`（默认） | 8 Elite（SM8750）、8 Elite Gen 5（SM8850） | V79、V81 | QAIRT 2.42.0.251225 |
| `gen6`（实验） | 8 Elite Gen 6（SM8950）、8 Elite Gen 6 Pro（SM8975） | V85，分别生成模型 | QAIRT 2.51.1.261002 |

按 [Qualcomm SoC 对照表](https://docs.qualcomm.com/nav/home/QNN_general_overview.html?product=924033590759186372) 选择目标。应用检查 Android 上报的 `Build.SOC_MODEL` 与 APK 资源。上述列表是构建目标，尚无这四款机型的真机验证结果。其他芯片或上报未知型号的设备不开放主界面播放入口。

工作流只读仓库，无需填写 NAS 凭证、签名密码或其他仓库 Secrets。运行器在线下载依赖、官方 QAIRT SDK、[ANVIL-S ONNX](https://huggingface.co/NihilDigit/anvil) 和上游两段校准视频。视频和 ONNX 校验 SHA-256。生成的模型和厂商库仅进入构建输出，不提交到 Git。上游 8 Gen 3 的 V75 模型和四段演示视频不会打进 APK。

这是测试包。每个干净的 GitHub 托管运行器可能生成不同的调试签名。安装更新提示签名冲突时，卸载旧包会删除应用设置。正式发布前应设置稳定的签名密钥，并核对依赖和 Qualcomm SDK 的分发条件。

## 使用

- **本地**通过系统文件选择器打开视频。
- **SMB** 输入 `smb://192.168.1.20/Movies` 或 `smb://nas:445/Movies/电影`。支持 SMB2/3、访客或用户名密码，可使用 `域名\用户名`。需要填写共享名，不做局域网扫描。
- **WebDAV** 输入目录地址，例如 `https://nas.example.org/remote.php/dav/files/alice/`。支持匿名和 HTTPS Basic 认证。使用账户时需要受系统信任的 HTTPS 证书。匿名 HTTP 仅适合受信任的网络。服务端须支持 `PROPFIND Depth: 1`、字节 Range 请求和带完整文件长度的 `206 Content-Range`。请使用最终目录地址，客户端不跟随重定向。
- 打开文件夹后选择视频，支持返回上级目录。网络文件通过 Android 只读代理文件描述符交给 mpv，按需读取并缓存 1 MiB 窗口。账号密码只在本次会话内使用，不保存在偏好设置或传给 mpv。当前版本不保存连接配置、远程播放位置，不支持掉线后自动重连。

## 补帧范围

首版针对 **1920×1080、H.264、8-bit YUV420P、SDR、约 24–30 fps**。符合条件时默认请求 2× 补帧。轻触播放器中的 **VFI** 切换。绿色表示已请求开启，不能作为 NPU 实际执行的证据。其他可解码视频按原帧率播放。硬解码路径无法提供本滤镜需要的运动矢量，默认使用软解。

跳过缺少运动矢量、涉及 B 帧、时间戳跳变或不支持的帧。含大量 B 帧的影片可能很少出现补帧，无法保证恒定 60 fps。NPU 或 Vulkan 初始化失败时保留原画面。模型自动量化使用上游两个视频片段的相邻 RGB 帧作为初始校准集，和论文的预对齐训练集有差别。画质、功耗和持续性能仍需实测。

## 验证

1. 先播放一段无 B 帧的 1080p H.264 30 fps 视频。分别从本地、SMB、WebDAV 打开同一文件，尝试拖动、暂停恢复、切换 VFI 和退出重开。
2. 连接开发设备，使用 `adb logcat -s mpv` 查找 `QNN HTP ready`、`qnn=1`、有效运动矢量和 `ANVIL[GPU/Q/async]` 的 P3 推理计时。检查是否有 `ANVIL: bypass` 或 QNN 错误。
3. 对照含 B 帧样片、720p、HEVC、10-bit 和 4K，确认不支持的帧不会进入固定尺寸模型。连续播放 30 分钟检查真实呈现时间、温升及音画同步。另测错误密码、服务器断开和不支持 Range 的 WebDAV。
4. [可行性评估](Android-NPU-Framegen.md) 中的性能是论文数据。开发基线已改为上表的 Elite 系列。

## 开发

Android 层需要 JDK 17 和 Android SDK 35。运行 `./gradlew :app:testDefaultDebugUnitTest` 及 `python3 ci/test_build.py`。直接用 Gradle 只能检查应用层，完整安装包还需要原生播放器、厂商库和模型。

完整构建使用 Ubuntu 24.04 x86_64、Docker、Android SDK 和 NDK r29。以 [手动工作流](.github/workflows/build.yml) 的步骤为准。对应工具全部就绪后，在干净的检出目录运行以下命令。

```bash
export FRAMEGEN_GROUP=elite
bash ci/prepare.sh
export QAIRT_SDK_ROOT="$PWD/.local/ci/qairt/2.42.0.251225"
bash ci/build.sh
```

切换到 `gen6` 时使用独立的干净检出目录并把 SDK 版本改为 `2.51.1.261002`。构建脚本会把 ANVIL 注册到 mpv v0.41.0，编译后校验 APK 签名、库文件、滤镜标记和各 SoC 模型。任何关键文件缺失都将使任务失败。

## 来源

保留 [mpv-android 许可证](LICENSE) 和原始 [ANVIL 滤镜版权声明](anvil/filter/vf_anvil.c)。算法及模型请参阅 [ANVIL 研究仓库](https://github.com/NihilDigit/anvil) 和 [论文](https://arxiv.org/abs/2603.26835)。本项目使用了上游 mpv、FFmpeg、SMBJ、OkHttp 和 Qualcomm QAIRT 等独立组件。各组件适用各自许可，FFmpeg 构建配置开启了 GPL 和 version3。
