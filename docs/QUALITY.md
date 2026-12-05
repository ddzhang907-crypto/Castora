# Castora — 工程质量与验收

## 1. 按风险选择验证范围

先确定用户能观察到的结果，以及谁会受这次变更影响。同样是改一个按钮，改间距可走 L1，改变结束会话的行为则要检查会话生命周期。由开发者根据行为、依赖关系和风险选级，发现新的影响面时再扩大范围。

| 等级 | 适用场景 | 检查范围 |
| --- | --- | --- |
| L1 快速 | 文案、颜色、间距、局部布局 | 增量构建目标模块。UI 在现有设备上查看受影响的页面和状态。纯文档改动核对内容、引用和差异即可。 |
| L2 功能 | 局部交互、普通业务、范围明确的缺陷 | 运行相关模块或测试类，交互变化时走一次实际操作路径。 |
| L3 集成 | 共享控件、核心业务、协议、JNI 或跨模块契约 | 对变更模块和受影响的调用方运行测试，执行所选 Android 模块的 Lint，并构建最终 APK。协议模块另跑对应 Host 测试和 APK 原生库检查。按风险补测真实交互、网络或生命周期。 |
| L4 完整 | 里程碑、重大重构、发布，以及 CI | 执行完整自动化门禁。里程碑和发布另按产品标准验收真机、兼容性、性能和授权。 |

## 2. 构建与自动化测试

在项目根目录的 PowerShell 中运行。默认使用 Gradle 增量构建和构建缓存。可在 `-Module` 中列出直接受影响的模块和调用方，Gradle 会构建它们所需的依赖。

```powershell
.\scripts\verify.ps1                                      # 本地默认 L1，构建 app debug APK
.\scripts\verify.ps1 -Level L2 -Module cast-core -Tests 'app.castora.core.UrlSessionsTest'
.\scripts\verify.ps1 -Level L3 -Module cast-core,cast-media,app
.\scripts\verify.ps1 -Level L3 -Module protocol-airplay
.\scripts\verify.ps1 -Level L3 -Module app -Variant System
.\scripts\verify-native.ps1 -Protocol dlna                 # 仅验证该协议的 C++ Host 实现
.\scripts\verify.ps1 -Level L4
```

L2 的 `-Tests` 接受一个 JVM 模块内的 Gradle 测试类名、方法名或匹配表达式，省略时运行该模块的测试。两个协议模块的业务测试位于 C++ Host，选择它们会运行对应 CTest 并编译 Android 模块。L2 交互测试若需要安装新 APK，再运行 L1 构建应用。

L4 执行 DLNA、AirPlay 和 PCM 音频缓冲的 CTest（Linux 启用 ASan/UBSan），构建两个 Android 应用，运行 Android/JVM 单元测试及 Lint，并核对每个含 JVM 测试的模块都有实际执行的 JUnit 用例。两个 APK 均检查 ABI 和 16 KB ZIP 对齐。所有项目自编译库和所有 64 位库均要求 16 KB ELF 对齐。32 位 NDK/WebRTC 预编译库按固定哈希核对。各 ABI 的平台要求见 [Android NDK 构建指南](https://android.googlesource.com/platform/ndk/+/HEAD/docs/BuildSystemMaintainers.md)。

CI 对 PR、main 推送和手动工作流执行完整 Android 门禁。独立发送端和网页的构建、主机测试、浏览器测试由 `senders.yml` 运行。分支保护可用时，将 `android-check` 设为 main 合并必需检查。真实发送设备联调单独记录。

修改代码或测试后直接增量重跑对应检查。只有排查缓存或复现明确要求重跑全部任务时才加 `-Fresh`（Gradle 使用 `--rerun-tasks --no-build-cache`）。保留旧入口 `.\scripts\verify.ps1 -Fresh`，等同于 L4 加 `-Fresh`。

本地与 CI 使用 JDK 17。用 `JAVA_HOME` 指定 JDK，用 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir` 指定 Android SDK。SDK 包为 `platforms;android-37.0`、`build-tools;36.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`，最低 API 24。Host 测试需要 Python 3 与 C++17 编译器（Windows 使用 VS 2022 C++ Build Tools，Linux 使用 GCC 或 Clang）。版本与校验见 [Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties) 和 [Version Catalog](../gradle/libs.versions.toml)。

## 3. 在现有设备上检查一个页面

优先复用负责人连接的实体测试手机，其次选已运行且能覆盖目标的模拟器。仅当输入方式、系统版本、尺寸或语言与这次修改有关时扩展覆盖。脚本不管理模拟器生命周期。

```powershell
adb devices -l
$serial = 'emulator-5554'   # 换成选定的设备
adb -s $serial install -r .\app\build\outputs\apk\standard\debug\app-standard-debug.apk
python scripts/test-home.py --serial $serial --page settings
```

`--page home|settings|guide` 检查指定页面并停留在该页，省略时默认首页。只需验证行为时直接操作相关入口。需要检查表现时加 `--screenshots build/harness/ui` 并实际看图，也可用 `.\scripts\screenshot.ps1 -Serial $serial -Name settings` 单独抓取当前画面。全局导航、共享画布或系统设置返回变化可选 `--page all`，执行原有冷启动、网络设置、接收开关展示、分步指南、常见问题及返回焦点回归。验证开关的真实启停可在已授予局域网权限的专用模拟器上加 `--exercise-switch`。

品牌位图或解码内存变化时，可在选定设备上运行 `:app:connectedDebugAndroidTest`。该任务可能使用多台设备，运行前确认目标。运行证据放在已忽略的 `build/harness/`，避免保存私人画面或敏感日志。日常交付说明实际检查和结果即可。

## 4. 协议联调与发布验收

协议、网络、媒体或会话行为发生变化时，选择相关的真实发送与接收路径。分别记录 Host 测试、模拟器控制端、实体手机与 Apple 原生发送端的实测结果。发布前由负责人验收 API 24、代表性电视、真实 DLNA/AirPlay 设备、两路独立会话及适用的长时运行、隐私和商用许可。[产品发布标准](PRODUCT.md)

在同一局域网的电脑运行 `python native/tests/airplay_wire.py --discover <电脑IPv4> <手机IPv4>` 可单独核对 debug 包的双服务枚举、解析、TXT 与信息端点。这个检查不会启动播放。

AirPlay 联调使用自有媒体。电脑端的 `native/tests/` 包含配对（`pairing_sender.py`、`secure_sender.py`）、镜像（`live_sender.py`）、发送端 HLS（`hls_sender.py`）、音乐进度与反控（`music_sender.py --seek`、`dacp_sender.py`）。独立发送软件由 `raop_sender.py --version2` 和 `secure_url_sender.py` 驱动，分别验证加密音乐和视频推送。各入口支持 `--help`。pyatv 0.18 的测试环境使用 `srptools==1.0.1`，这些 Python 包仅安装在发送端。Apple 控制中心、音乐和 YouTube 应用的验收需记录发送端设备与系统或应用版本。

手机作为热点接收端时，电脑连入该热点，在已开启两种接收的真机上保持 Castora 前台。使用安装了 `async-upnp-client` 的测试环境运行 `python scripts/test-hotspot.py --local <电脑的热点网段地址> --receiver <手机热点网关> --media <测试素材目录>`。电脑发起 SSDP 和 mDNS 组播，向手机投送目录中的 MP4 和 HLS 素材并验证暂停、定位、继续及结束。可加 `--screenshot-serial <设备序列号>` 保存真机截图。

AirPlay 视频链接使用相同的媒体目录。为模拟器 ABI 编译 `native/tests/android_airplay_peer.cpp`，运行 `python scripts/test-airplay.py --serial emulator-5554 --peer build/harness/airplay-peer --media build/harness/fixtures --output build/harness/airplay`。目录中有 `clip.m3u8` 和 `partNNN.ts` 时，同时检查带扩展名与无扩展名的 HLS 地址及实际分片读取。可在独立 Python 环境安装 pyatv 并追加 `--pyatv`，验证独立发送软件。传入 DLNA 测试程序 `--media-peer build/harness/android-peer --coexist` 可验证两个协议的占用隔离。专用 Wi-Fi 模拟器可加 `--cycle-wifi` 验证断网恢复，旧版虚拟 Wi-Fi 与宿主映射位于不同子网时可用 `--fixture-alias` 临时配置媒体地址。首次安装的 API 37 及以上专用模拟器可加 `--check-permission`，验证系统局域网权限拒绝和允许后的接收状态。Apple 原生发送端实测单独记录。

DLNA 的设备验证需要专用模拟器及局域网媒体源。用 NDK 的目标 ABI 编译器编译 `native/tests/android_peer.cpp`（例如 `x86_64-linux-android24-clang++ -std=c++17 -static-libstdc++ native/tests/android_peer.cpp -o build/harness/android-peer`）。准备两段可定位且长于八秒的自有媒体 `clip.mp4`、`song.wav` 和一张 `photo.png`。运行 `python scripts/test-dlna.py --serial emulator-5554 --peer build/harness/android-peer --media build/harness/fixtures --output build/harness/dlna`。控制端通过组播发现应用、发送 SOAP、读取实际媒体时钟并截屏。在同一 Wi-Fi 的手机媒体应用和实体电视上另行验证机型兼容性。Android 17 及以上需要允许本地网络权限。

## 5. T001 初始化记录（历史）

2026-12-04，本地故意改错一条设备型号断言，`:cast-core:test` 失败，`verify.ps1` 返回 1。还原断言后，`verify.ps1 -Fresh` 完成 debug 构建、app 2 项单测、core 3 项单测和 Lint。Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

模拟器覆盖 Android 7.0 手机（API 24）、Android 14 平板（API 34）和 Android TV 16（API 36）。实际操作覆盖打开本机信息、页面与系统返回、TV 初始焦点与焦点恢复。平板在旋转、深色模式和 200% 字号下保留详情页。已复核的 9 张中英文运行截图位于本地 `build/harness/screenshots/T001/`。

工作流已通过 actionlint 静态检查。上述记录针对 T001 内部骨架。正式首页的品牌基线见 DESIGN.md。
