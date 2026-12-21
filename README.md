# FrameGen Player

基于 [mpv-android-anvil](https://github.com/NihilDigit/mpv-android-anvil/tree/1efc82739f6f7034cd63e7ee8b3ec5431df27467) 的 Android 本地和网络视频播放器。仅构建 ARM64，最低 Android 12。默认通过 MediaCodec 硬解回读、Vulkan 运动补偿和 QNN HTP 上的 ANVIL-S 模型生成中间帧。也可以导入自己的模型，使用 LSFG 的 Hexagon Tier 2 或 Vulkan 路径。两种引擎均可单独设置补帧硬件。

## Linux 本地编译，GitHub 仅签名

在 x86_64 Linux 的 Git 工作区运行。需要 Git、Python 3.10+ 和可使用本机 Docker 的普通账号。脚本通过容器准备 JDK、Android 工具链和 QAIRT 转换环境，无需安装 Actions Runner。第一次请在交互式终端运行，按提示阅读并决定是否接受 Android SDK 许可。

```bash
python3 ci/build_linux.py elite           # 只编译，适用于一加 13T
gh auth login --hostname github.com       # 首次使用 GitHub CLI 时登录 NyaiiSan
python3 ci/signing.py upload elite         # 使用上一步的 APK，上传并请求签名
```

日常用 **`python3 ci/build_linux.py elite --sign`** 一次完成编译、上传和发起签名。可替换为 `gen6`。本地输出 `build/out/FrameGen-elite-unsigned.apk` 和同名 `.apk.sha256` 校验文件。脚本复制工作区源码（包括未提交修改），不挂载用户主目录或 Git 凭证。SDK 和 Gradle 缓存保存在 `.local/linux/cache/`，各芯片组分别缓存原生库和模型。修改原生代码或构建配置后会自动重建，更新外部依赖或缓存异常时用 `--rebuild` 强制重建原生库和模型。仅从可信工作区运行，勿共享可写缓存。

### 首次启用签名

**直接复用已有的 Repository secrets。** 两个工作流都读取 `ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`、`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`。无需查看明文、重新录入或迁移。请保留原值，尤其在没有离线备份时。若 `apk-signing` 环境中存在同名 Secret，[环境值优先](https://docs.github.com/en/actions/reference/security/secrets)，请避免混用不同的密钥和密码。

[手动工作流](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)需要在默认分支上存在。两个工作流都允许仓库 `NyaiiSan/FramegenPlayer`（ID `1501833943`）的所有者 `NyaiiSan`（ID `122692574`）选择任意可信分支手动启动，也允许所有者重新运行。推送、PR 和标签不会自动启动构建。本地上传脚本默认使用仓库的默认分支发起签名。

**运行前核对分支和提交。** 签名步骤会使用所选提交中的脚本和签名密钥。只运行已审核的代码，并检查 **Settings → Environments → [apk-signing](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)** 的分支规则和审批要求。环境规则独立于工作流条件。仓库级 Secrets 也可被其他工作流引用，只向可信人员授予写权限。

[重新运行](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/re-run-workflows-and-jobs)沿用原提交。更新代码或工作流后，用 **Run workflow** 新建运行。完整构建的未签名中间产物会在签名任务结束时清理，若已删除或过期，请重跑所有任务。独立签名重跑时需确保原下载地址或草稿附件仍然有效。

### 上传、审批和下载

打开 **Actions → [FrameGen Sign only](.github/workflows/sign-only.yml) → Run workflow**，选可信分支和对应的 `target`。在 `sha256` 填写本机 `.apk.sha256` 文件中前 64 位小写十六进制字符，也可以在本机运行 `sha256sum build/out/FrameGen-elite-unsigned.apk` 获取。务必使用本机构建文件的摘要，不能直接照抄下载站提供的值。

- **填写 `apk_url`**。提供可以匿名访问的公网 HTTPS 直链，要求有效证书、IPv4、443 端口、文件不超过 512 MiB，最多五次跳转。表单输入可能公开，勿填写密码、令牌或私密链接。下载时不发送 GitHub 凭证。此模式核验触发账号和本地文件摘要，无法验证第三方网站的上传账号。
- **留空 `apk_url`**。使用本仓库的 Release 草稿，额外核对草稿作者和[附件上传人](https://docs.github.com/en/rest/releases/assets)。`--sign` 和 `ci/signing.py upload` 已自动上传并发起运行。也可在 **Releases → Draft a new release** 附加原名 `FrameGen-elite-unsigned.apk` 或 `FrameGen-gen6-unsigned.apk`，保存草稿，切勿发布。GitHub [只向有推送权限的调用方列出草稿](https://docs.github.com/en/rest/releases/releases#list-releases)，因此任务申请 `contents: write`。脚本检索最近 100 条 Release，按附件 ID 下载。用完请手动删除草稿。

若设置了环境审批，审批前核对工作流、提交、账号和摘要。两种模式均先校验下载内容、包名、调试标志、对齐、已有签名、原生库和芯片模型，再签名。不执行 APK 或运行 Gradle。运行成功后在 **Artifacts** 下载 `FrameGen-<target>-signed-<编号>`，解压并运行 `sha256sum -c SHA256SUMS`，核对 `SIGNING_CERT.txt` 后安装 `FrameGen-<target>-release.apk`。签名产物保留 7 天，公开仓库的产物可能被其他人下载。

## GitHub Actions 完整构建

在 **Actions → FrameGen Android → Run workflow** 选择要构建的可信分支、`build_server` 和下表中的 `target`。默认的 `github-hosted` 使用 GitHub Ubuntu 24.04。选择 `framegen-debian` 时，专用 Debian Runner 运行 Docker 编译，离线时任务会排队。两条路径和独立的仅签名工作流均在 GitHub 官方机器上签名。最终产物 `FrameGen-<target>-<运行编号>` 保留 7 天。

Debian 只生成未签名 APK。服务器使用独立工作目录和只读 SDK，任务结束后清理构建容器、工作区和本次编译产物。服务重启及下一次任务开始时再次清理。保留 SDK、Docker 工具链镜像、依赖下载缓存和 Runner 注册信息，不清理个人工作区。签名任务完成后尝试删除本次 `unsigned-` 中间产物，若取消、未获审批或删除失败，保留期为 1 天。

选择 `framegen-debian` 时，首次构建会自动创建 `$FRAMEGEN_RUNNER_ROOT/dependencies-v1/`。后续构建复用本机的第三方源码、QAIRT 压缩包、ONNX 模型、校准视频、Gradle 发行包和 Maven 依赖。不同版本的 QAIRT 分开存放。固定版本的源码直接从缓存恢复，跟随上游 HEAD 的仓库仍会联网查询提交号。日志中的 `Cache hit` 表示复用，`Fetching` 表示下载。每次都从干净的源码重新编译原生库、转换模型并打包。

勾选 `refresh_downloads` 可强制重新下载本次构建使用的第三方源码、QAIRT、模型和校准视频。Gradle 仍按自身策略管理依赖。此选项仅对自建服务器生效，现有 Runner 无需重装。缓存只保存在专用服务器上，请勿与不可信任务共享。

Runner 使用专属标签 `framegen-debian`，仅接受所有者手动发起的 `build.yml` 编译任务。仓库是公开的，服务账号有 Docker 权限，切勿将此机器分配给 PR、外部贡献者代码或未经审查的工作流。参见 [GitHub 自托管安全建议](https://docs.github.com/en/actions/reference/security/secure-use)。服务脚本见 [ci/runner](ci/runner)，安装副本位于 `~/.local/share/framegen-actions/`，独立于仓库检出。更新仓库不会自动替换已安装的检查与清理脚本。

```bash
systemctl --user status framegen-actions.service
journalctl --user -u framegen-actions.service -n 50
```

| target | 支持的 SoC | HTP | SDK |
| --- | --- | --- | --- |
| `elite`（默认） | 8 Elite（SM8750）、8 Elite Gen 5（SM8850） | V79、V81 | QAIRT 2.42.0.251225 |
| `gen6`（实验） | 8 Elite Gen 6（SM8950）、8 Elite Gen 6 Pro（SM8975） | V85，分别生成模型 | QAIRT 2.51.1.261002 |

按 [Qualcomm SoC 对照表](https://docs.qualcomm.com/nav/home/QNN_general_overview.html?product=924033590759186372) 选择目标。应用检查 Android 上报的 `Build.SOC_MODEL` 与 APK 资源。上述列表是构建目标，尚无这四款机型的真机验证结果。其他芯片或上报未知型号的设备不开放主界面播放入口。

编译任务只读仓库，不需要 NAS 凭证。官方签名任务额外使用 `actions: write` 删除中间产物。运行器在线下载依赖、官方 QAIRT SDK、[ANVIL-S ONNX](https://huggingface.co/NihilDigit/anvil) 和上游两段校准视频。视频和 ONNX 校验 SHA-256。CI 从 [lsfg-hexagon 的固定提交](https://github.com/daniel-h-0/lsfg-hexagon/tree/984b772a1bc525eb90775a46e47ee87dd926b3db) 编译主机端和 Hexagon DSP 端，并运行上游主机测试。生成的模型和厂商库仅进入构建输出，不提交到 Git。上游 8 Gen 3 的 V75 模型和四段演示视频不会打进 APK。

原生依赖和 Gradle 构建任务不接收签名密钥。签名任务在独立运行器中下载未签名 APK，临时解码密钥，调用 `apksigner` 签名并比对证书，结束时清理临时目录。

建议将离线核对过的正式证书 SHA-256 写入仓库 Actions **变量** `ANDROID_SIGNING_CERT_SHA256`。设置后，更换密钥导致指纹变化会中止签名。留空时只核对本次 APK 与本次 keystore，无法发现整个 keystore 被替换。`SHA256SUMS` 记录 APK 文件校验值，每次构建可能不同。

这把固定密钥只保证后续产物签名身份一致。以前由每次自动 debug key 签名的测试包无法直接升级到新的固定签名包，需要卸载旧包一次，这会删除应用设置。请离线备份 keystore 和密码。丢失签名密钥后将无法用同一身份更新已安装应用。正式分发前还应核对依赖和 Qualcomm SDK 的分发条件。

## 使用

- **本地** 可通过系统选择器打开单个视频，或点「播放目录」并授权访问文件夹。
- **目录播放** 本地、SMB 和 WebDAV 都会递归扫描子目录，按相对路径和数字自然排序（第 2 集排在第 10 集前）。浏览网络目录时点「播放整个目录」。扫描可以取消，无法完整读取的目录会提示，网络目录最多向下扫描 64 层。播放时可点上一集、下一集或底部集数打开列表选集，网络文件按需连接。
- **历史播放目录** 首页保留最近成功播放的 20 个不同目录，默认显示前 3 个，点「展开全部」可以查看其余记录。点卡片恢复原播放列表，从上次那一集的退出时间继续。播放中约每 10 秒保存一次进度，暂停或离开播放页时立即更新。正常播完会清除该集进度，旧记录没有时间时从该集开头播放。重新扫描目录后只在找到原视频时续播，找不到时从第一项开始。打开单个视频不影响历史。
- 历史列表、集数和续播时间加密保存在应用私有的免备份目录。本地目录会保留只读授权，权限失效时需重新选择。网络目录会复用收藏夹中的登录信息。需要认证的目录如果没有对应收藏，恢复时需重新登录。「管理 → 清除记录」仅删除选中目录的记录，并释放对应的本地目录授权，保留原视频、其他目录及收藏夹。升级时会自动迁移原有的单条历史和集数。
- **网络目录浏览** 连接成功后，在同一个窗口中进入文件夹、读取列表、重试和扫描视频。点左上角箭头或使用系统返回手势可回上一级，读取过程中返回可取消本次操作。右上角的关闭按钮可直接退出浏览。
- **SMB** 分别填写主机名或 IP（如 `nas`）、端口（默认 `445`）、共享名或路径（如 `Movies/电影`）。支持 SMB2/3、访客或用户名密码，可使用 `域名\用户名`。编辑旧收藏会自动拆分地址。
- **WebDAV** 可以只填 `nas`、`nas:5005/dav` 或完整目录地址。未写协议时优先 HTTPS，指定 80 端口时使用 HTTP。连接失败且未指定协议时，可尝试局域网 HTTP。显式 HTTPS、443 端口、证书验证失败或服务器拒绝登录时不会自动切换。支持匿名和 Basic 认证。HTTPS 仍校验证书。在可信局域网可填 `http://192.168.1.20:8080/dav/`，有账号时确认风险后连接，收藏时会记住该选择。HTTP 会明文传输凭据和内容，带认证时仅允许内网、链路本地或回环地址，不经过代理。服务端须支持 `PROPFIND Depth: 1`、字节 Range 请求和带完整文件长度的 `206 Content-Range`。请使用最终目录地址，客户端不跟随重定向。
- 打开文件夹后选择视频，支持返回上级目录。网络文件通过 Android 只读代理文件描述符交给 mpv，按需读取并缓存 1 MiB 窗口。未收藏时，账号和密码只用于本次连接。
- **网络中断恢复** SMB、WebDAV 播放中遇到临时读取错误时，最多重新连接两次，从失败的字节位置继续读取。重连时核对文件大小以及可用的修改时间或 ETag。网络目录中无法打开视频、读取始终失败或发现文件已变化时停止连播，恢复连接后可从历史目录重新打开。正常片尾和手动切集不受影响。
- **收藏夹** 在连接框勾选「加入收藏夹」，可填自定义名称。首次读取成功后保存。输错账号或密码时，在原窗口修改后重试。也可以进入子文件夹后选择「收藏此处」。点首页收藏直接打开，点「管理」编辑或移除。编辑时仅当地址和用户名都未变，密码留空才会沿用原密码。
- 向右滑动收藏或历史目录，点垃圾桶图标可移除这条本机记录，不会删除视频。一次只展开一条，轻点卡片、滑动其他条目、滚动首页或操作其他功能会收起删除按钮。
- **更新和重装** 使用相同包名、签名的新版 APK 直接覆盖安装，无需卸载。收藏和历史使用 Android Keystore 加密保存在应用私有目录。卸载时系统可能提供保留数据选项，具体取决于系统。清除数据或彻底卸载可能删除本地记录和密钥。
- **跨安装备份** 卸载前在首页点「备份 → 导出备份」，将文件保存到应用外并设置独立密码。备份含收藏的登录凭据、各历史目录的播放列表、集数和续播时间，不含视频、模型或系统授权。请妥善保管文件和密码。重装后点「备份 → 恢复备份」，选择文件并输入密码。相同 ID 的收藏会被覆盖，其他收藏保留。历史按目录合并，优先保留备份中的记录，最多 20 个。支持导入旧版单目录备份，首次打开本地历史时按提示重新选择原目录。备份文件上限 16 MiB，最多 4096 个收藏。
- **关于 FrameGen Player** 在设置首页查看安装版本、包名、开源组件和项目仓库。
- **外观** 首页、网络弹窗、设置页及其配置弹窗、播放设置和播放列表使用 Material 3，跟随系统深浅色。支持动态色的系统默认应用壁纸配色，可在「设置 → 常规 → 莫奈动态色彩」关闭。退出播放、选择字幕和其他弹窗共用主题配色，视频画面保留原色。
- **播放列表** 点播放页右下角的集数或「播放设置 → 播放列表」选集。当前项带有主题色背景和播放图标，子目录名显示在文件名下方。顶部可切换随机播放和循环模式，底部可添加文件或链接。添加本地文件、外挂字幕和音轨使用 Android 系统文件选择器。退出确认框中点「继续观看」或按返回键，会恢复之前的播放或暂停状态。

## 横竖屏播放

默认沿用打开视频时的屏幕方向。竖屏时画面在上方，音轨、字幕和解码方式在下方。单个文件显示编码、封装和大小等可用信息，目录播放会高亮当前项，点其他项直接切集。点「管理」可以调整随机播放和循环模式。横屏时视频占满播放器窗口。

点视频显示控件，进度条右端的旋转按钮可以随时切换横竖屏。进入「设置 → 用户界面」可调整两个开关。

- **重力感应旋转** 默认开启。转动手机并保持约 350 毫秒后切换，斜放或平放时不触发。手动切换后保持当前选择，直到手机再次转动。
- **打开视频时横屏播放** 默认关闭。开启后新打开的视频从横屏开始，仍可手动切回竖屏。同一播放列表内切集不会重新强制横屏。

## 播放手势与帧率调试

- 单点画面可显示或隐藏控件。控制栏保持全屏，从屏幕边缘滑动可临时调出系统导航栏。
- 播放页默认使用系统分配的窗口，不额外为摄像头留空。系统「摄像头顶部区域」设置改变应用窗口时，播放器随窗口调整。若摄像头遮挡按钮，可开启「设置 → 用户界面 → 播放控件避开摄像头」。横屏挖孔在左侧或右侧时仅避让对应一侧，顶部不会因此下移。此选项不缩小视频画面。
- 默认双击画面暂停或继续。在右侧连续点三下快进 10 秒，四下快进 20 秒，此后每多点一下增加 10 秒。左侧按相同规则后退。三击及以上保留原来的播放或暂停状态。手势快进、进度条和媒体控制器的跳转最多落在片源结束前 1 秒，避免一次跳转直接落到结尾而被当作播放完毕、提前连播下一集。
- 左右连点区各占画面 40%，相邻两次抬手间隔不超过 300 毫秒。在「设置 → 手势 → 快进或后退的起始点击次数」可改为双击开始跳转。此时左右双击立即跳转 10 秒，三击跳转 20 秒，双击中间默认暂停或继续。左右区域分别沿用「左侧连点」「右侧连点」的动作设置，中间双击也可单独配置。
- 点播放页左下角的解码按钮选择「硬件解码优先」「硬解回读」或「软件解码」。按钮和「视频与解码」统计显示实际使用的解码方式。默认开启「设置 → 视频 → 优先硬件解码」，关闭后默认用软解。
- 「设置 → 视频」还可调整画面放大方式和减轻色带。放大低分辨率视频时，选择「清晰」可保留更多细节，「省电」可减轻 GPU 负担。天空或暗部渐变出现明显分层时，可开启「减轻色带」。
- 退出时默认记住播放位置，已保存的关闭选择会保留。可在「设置 → 常规」更改。
- 播放器固定用 `gpu-next` 绘制最终画面，两种引擎均可用 NPU 或 GPU 补帧。旧版高级配置编辑入口已移除，已有文件仍保留。播放器会读取 `input.conf` 的按键绑定，停止自动加载 `mpv.conf`，以免旧参数干扰解码和补帧。
- 长按画面 0.4 秒进入 3× 快进，保持按住并向上滑可依次切换到 4×、6×、8×、12×、16×，下滑降档。快进时临时跳过补帧，按倍率抽帧，松开恢复原速度和暂停状态。实际速度受解码性能和网络带宽影响。
- 点播放页顶部 **FPS** 开关统计文字，每秒采样一次，控件隐藏后仍显示。在「设置 → 开发者 → 显示统计数据」选择帧率与丢帧、视频与解码、补帧耗时或网络缓存。竖屏时只在视频下方显示关键数据，横屏时文字直接叠加在画面上。**解码**统计解码器输出的源视频帧。**呈现**统计 EGL 返回有效上屏时间戳的画面，重复时间戳只计一次。若设备不支持或尚未取得有效时间戳，显示**提交**，仅代表成功提交到显示队列的帧率。**丢帧**显示 mpv 视频输出端的累计数，横屏还会显示自上次采样以来的增量。
- 横屏选择「视频与解码」或「补帧耗时」可查看刷新率。「申请」表示窗口向 Android 请求的刷新率，「系统」表示 Android 向应用报告的刷新率。如果显示模式与应用收到的刷新率不同，统计文字会分开显示「模式」与「应用」。mpv 按应用收到的刷新率同步。实际显示帧率请看「呈现」。
- 全屏补帧时，视频层按目标帧率申请显示。目标超过 60 fps 时，窗口另行申请当前分辨率下的高刷模式。优先选能整倍显示视频帧的档位，没有匹配档位时选择最高档。若系统没有列出同分辨率高刷档，Android 14 及以上会额外收到目标帧率提示。暂停、切到后台、进入分屏或画中画、关闭补帧时释放窗口高刷请求。
- 例如 24 fps 片源在 2× 时目标为 48 fps，在 3× 时目标为 72 fps。若系统只提供 60、90、120 Hz，3× 和 4× 都会申请 120 Hz。可在「设置 → 补帧 → 补帧时优先最高刷新率」让 2× 也申请最高档，可能增加耗电。刷新率由系统决定。若「申请 120 Hz」时「系统」或「应用」仍为 60 Hz，检查手机的应用刷新率和省电设置。若系统已报告 120 Hz，仍有明显丢帧，请对照解码、呈现和日志耗时。
- 排查卡顿时可在同一片段切换关闭、2×、3× 和 4×，记录两个帧率、丢帧增量和屏幕刷新率。跳转后、刚打开统计或切换片源时，等几秒再读数。

## 补帧

首页可以选择关闭、2×、3×、4×，默认 ANVIL 2×。播放时点「补帧」可切换并记住倍率。倍率旁的省略号表示尚未收到生成记录。显示「格式受限」「HDR 原帧」等状态时，点开可查看具体原因。菜单还会显示当前状态、预计输出帧率和屏幕刷新率。估算值和系统刷新率都不能证明所有中间帧均已上屏。

在首页先选择 ANVIL 或 LSFG 3，再点选或拖动倍率滑块（2×、3×、4×）。下方的 NPU / GPU 滑块会自动滑到该算法、该倍率上次使用的硬件。修改只影响这一组合，所有视频共用，默认 NPU。关闭补帧时硬件滑块变灰，所有偏好保留。

两种引擎均默认开启「NPU 持续超时时切换到 GPU」，可单独关闭。正常速度播放时，每 6 组统计一次。连续两轮都至少有 3 组超时、总耗时超出预算 3% 以上，且 NPU 推理或硬件等待占比超过 60%，才尝试同倍率 GPU。LSFG 3 要求两种硬件均通过模型检查，切换时保留运动分析精度。ANVIL 的 GPU 路径使用运动补偿，画质可能有差异。GPU 实际输出补帧后，播放器会提示并仅保存当前引擎和倍率的 GPU 选择。试用失败则保留 NPU 偏好，本视频这一组合不再自动重试。

ANVIL 与 LSFG 3 共用异步队列，可在上一组播放时计算下一组。ANVIL 直接生成 Vulkan 需要的运动网格，省去整幅运动场的写入和再次采样。在没有可用编码矢量时，完全相同的连续画面可复用结果。

| 路径 | 输入 | 实现 |
| --- | --- | --- |
| ANVIL · NPU | 1920×1080 | 正常 P 帧使用编码运动矢量，B 帧或缺少矢量时对相邻画面做分块运动估计。每对帧用 QNN 计算一次中点，3× 和 4× 时由 Vulkan 根据原帧、中点和平滑后的运动场合成其余画面，避免在播放线程逐像素合成。 |
| ANVIL · GPU | 1920×1080 | 使用运动矢量或分块估计结果，通过 Vulkan 平滑运动场并直接合成每张中间帧。该路线不运行 ANVIL-S 神经网络，画质可能与 NPU 路线不同。 |
| LSFG · NPU（实验） | 1280×720 或 1920×1080 | 将可读取的解码帧转换为 RGBA 共享缓冲。Hexagon 在每个目标时间点合成画面，再转换回 YUV 交给 mpv。3× 和 4× 时，CPU 转换上一张输出的同时，DSP 在独立缓冲区计算下一张。 |
| LSFG · GPU（实验） | 1280×720 或 1920×1080 | 使用 Vulkan 1.3。优先加载原生 SPIR-V，也可在本机将 25 个兼容的 DXBC 着色器转换为 SPIR-V。每帧共用一次运动分析，按时间点生成 1–3 张中间帧。首次启动和跳转后需预热。 |

各引擎支持逐行 SDR 视频，最高 31 fps。ANVIL 和 LSFG 3 的 NPU、GPU 路线均优先使用 MediaCodec 硬解回读（`mediacodec-copy`）。解码器将画面复制到可读取的内存后，补帧滤镜再处理像素。硬解没有提供编码运动矢量时，ANVIL 使用分块运动估计。8 位 YUV420P 直接处理，10 位 YUV420P（包括 HEVC Main 10 SDR）、P010、NV12、NV21 和 8/10 位平面 YUV422、YUV444 会先转换为 8 位 YUV420P。10 位转 8 位使用有序抖动，原文件不变，播放时色深会降低。补帧引擎的色彩转换仍以 BT.709 有限范围为基准。

遇到硬解启动失败、回读格式不支持或转换失败时，自动改用软解，收到可用的软解帧后提示一次。切换倍率不会重复提示，下一集会重新尝试硬解。部分设备能硬解直显 HEVC Main 10，但无法回读相应格式。手动选择软件解码时不提示。关闭补帧会移除转换滤镜，恢复之前选择的解码方式。PQ、HLG、杜比视界视频会跳过补帧和降色深处理。点播放页的补帧按钮，可以查看当前转换方式或无法补帧的原因。

切镜检测、缺失时间戳、时间跳变等会让相应区间保留原帧。30 fps 选择 2×、3×、4× 时分别以 60、90、120 fps 为目标，24 fps 对应 48、72、96 fps。应用向系统申请刷新率，实际结果受系统策略、屏幕、解码、推理吞吐及温度影响。高倍率出现卡顿或重影时建议降至 2×。

### 使用 LSFG

在「设置 → 补帧 → LSFG 3 运动分析精度」选择 NPU 和 GPU 共用的运动估计分辨率。默认「均衡」为 1280×720，原来的「画质优先」为 1536×864。若复杂场景持续掉帧，可以试用「流畅优先」的 1024×576。降低精度可以减少运动估计的计算量，细小运动和遮挡边缘可能出现更多伪影。合成画面仍是 1080p，补帧倍率保持不变。720p 片源沿用 1024×576。

播放器在后台生成下一组画面，同时请求解码器准备下一张原帧。NPU 3× 和 4× 可提前交付已完成的中间帧。跳转时清空队列和运动历史。切镜时保留原帧，取得新镜头的第二张原帧后恢复补帧。两种硬件路径均分块并行转换颜色。Vulkan 复用录制好的指令，在驱动支持时直接读取生成图像，否则经过缓冲区拷贝。若连续三张输入帧在转换为 YUV420P 后逐像素相同，从第四张相同帧起可复用对应时间点的模型输出。任一亮度或色度样本变化都会恢复推理。

「补帧耗时」按最近 24 组有效补帧统计平均和峰值耗时，不含视频解码和上屏。24 fps 片源每组约有 41.7 ms，3× 时一组包含两张中间帧。横屏时 ANVIL 的 NPU 路径还会显示推理耗时。LSFG 3 的「输入」包括格式转换、检查和准备输入，「等待」是线程等待硬件及提交任务的时间，「输出」是将生成画面转换回 YUV 的时间。NPU 推理可与上一张输出的转换重叠。「光流」「合成」「缓存」「缩放」为 DSP 记录的分阶段耗时，和主机等待、输出转换有重叠。「复用」显示这 24 组中直接使用已有结果的组数，「切镜跳过」显示同期未跨镜头补帧的区间数。两者均为零时隐藏。

对比版本时固定手机、片段、解码方式、补帧硬件、倍率和运动估计精度。预热后连续播放同一段至少 30 秒的运动画面，单独记录有复用的窗口。用旧版平均每组耗时除以新版平均每组耗时计算补帧提速倍数。同时对比峰值、实际呈现帧率和丢帧增量，避免把屏幕刷新率或静止画面的收益算作运动场景的推理提速。

1. 在首页点引擎选择按钮，选择「导入 Lossless.dll」。使用自己持有的 Lossless Scaling 文件，最大 64 MiB。请仅导入可信来源的文件。NPU 读取模型参数，GPU 会运行其中的计算着色器。播放器不加载 Windows 可执行代码。请勿提交或上传此文件。
2. 导入时在本机分别检查 LSFG 3 资源，并以 1080p 试初始化 Hexagon Tier 2 和 Vulkan 计算管线。结果弹窗分别报告两种硬件的状态。两种硬件都可用时按首页当前倍率的 LSFG 硬件偏好选择，默认 NPU。只有一种可用时临时使用该硬件，保留原有偏好。两种都不兼容时保留原文件。旧版已导入的 DLL 升级后会在首页后台复检一次，若两种方式都不可用，可在引擎菜单重试。
3. 若模型、DSP 或 Vulkan 初始化失败，播放器提示后按 ANVIL 自己的硬件偏好回退。720p 等 ANVIL 不支持的输入保留原帧率。不会覆盖已保存的 LSFG 设置。
4. 从相同菜单切换引擎，更换 DLL 或删除应用内副本和参数缓存。

**LSFG 3 的 DLL 兼容范围**

- NPU 按顺序查找完整的一套 FP16 SPIR-V、FP32 SPIR-V 或 DXBC 运动估计模块（共 23 个）。[DXBC 读取器](anvil/lsfg_npu/dxbc.inc)直接分析计算关系，复用 lsfg-hexagon 的采样位置、卷积、运动系数校验和量化程序。导入时尝试参数拟合、FastRPC 和 Tier 2 初始化，等待服务就绪的上限为 60 秒。换片或重启可复用应用私有目录中与 DLL 对应的参数。
- GPU 使用 25 个模块，优先原生 SPIR-V。只有 DXBC 时在本机转换到 Vulkan，检查资源绑定和线程组尺寸。转换结果只缓存在进程内。导入时创建 1080p 2× 管线，不执行着色器。播放时按实际分辨率和倍率创建运行资源，导入检查不保证每个片源都能成功出帧。支持 2× 的中点、3× 的两个三等分点和 4× 的三个四等分点。
- 新版文件也可能包含疑似 LSFG 4 的 32 个计算模块。这组模块需要不同的输入纹理、历史帧和时刻参数，当前只在开发者工具中检查转换结果，没有启用 LSFG 4 补帧。

在 Linux 执行 `bash ci/lsfg.sh` 后，可以用以下命令在本机检查个人 DLL。第一个命令测试 GPU 转换和 NPU 快速解码，第二个命令测试完整拟合、缓存回读以及 720p 和 1080p 的参数打包。两者都不执行 DLL 或着色器，不导出模型，无法替代骁龙真机播放测试。CI 仅使用合成输入。请勿将 DLL 或模型数据提交到 Git 或上传到 Actions。

```bash
.local/ci/droiddeck/test_lsfg /path/to/Lossless.dll
.local/ci/lsfg-host/test_npu /path/to/Lossless.dll
```

接入参考 [DroidDeck #3674](https://github.com/Droid-Deck/DroidDeck/pull/3674) 和 [#3999](https://github.com/Droid-Deck/DroidDeck/pull/3999)。本项目复用其底层 LSFG 引擎，由 mpv 负责视频时钟和显示，不依赖游戏窗口或系统注入。能使用 QNN 的手机仍可能拒绝运行自定义 DSP 模块。没有针对具体机型的上屏帧率承诺。

## 验证

原生格式测试需要 FFmpeg 8 的开发库。在项目根目录运行 `cc -std=c11 -O2 ci/test_fg_input.c $(pkg-config --cflags --libs libavutil libswscale) -o /tmp/test_fg_input && /tmp/test_fg_input`，也可以向测试程序传入解码后的 1920×1080 yuv420p10le 原始帧文件。

1. 本地、SMB 和 WebDAV 分别播放同一段 1080p 30 fps 横移视频，查看各倍率下的运动、音画同步和掉帧。再测 24 fps、含 B 帧、快速切镜、暂停恢复、跳转、连续播放和退出。
2. 在 `adb logcat -s mpv` 中查找 `FrameGen: ANVIL` 或 `FrameGen: LSFG`。其中 `emitted` 为已输出的中间帧数，`input` 为输入帧数，`timing` 为分组耗时，`NPU over-budget` 表示持续超时。通过 `ANVIL VFI` 查看滤镜启动参数。查看 `ANVIL[GPU-only]`、`LSFG[Hexagon]`、`LSFG[Vulkan]` 的阶段耗时。检查 `ANVIL: bypass`、`LSFG Vulkan: unavailable` 和 `LSFG Tier 2: unavailable`。持续播放 30 分钟还需单独测实际呈现间隔、温升和电量。
3. 收藏子目录后完全退出应用再打开，验证一键访问、修改密码、移除和错误密码不覆盖原收藏。测试深色模式、动态配色开关和横竖屏。
4. [早期可行性评估](Android-NPU-Framegen.md) 使用论文数据。当前构建基线为上述 Elite 系列。

## 开发

Android 层需要 JDK 17 和 Android SDK 35。运行 `./gradlew :app:testDefaultDebugUnitTest` 及 `python3 ci/test_build.py`。直接用 Gradle 只能检查应用层，完整安装包还需要原生播放器、厂商库和模型。

完整构建使用 Ubuntu 24.04 x86_64、Clang/LLD 18、libvulkan-dev、Docker、Android SDK 和 NDK r29。以 [手动工作流](.github/workflows/build.yml) 的步骤为准。对应工具全部就绪后，在干净的检出目录运行以下命令。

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
