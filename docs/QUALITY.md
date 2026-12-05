# Castora — 工程质量与验收（V1.0）

> AGENTS.md 定义授权边界，PRODUCT.md、DESIGN.md、ARCHITECTURE.md 定义产品和工程要求。本文件记录验证命令、证据和验收范围。

## 1. 每次任务的闭环

1. 读取相关项目文档、代码及 git status；明确目标、影响范围、可观察验收标准。普通可逆任务自主实施，不逐步请示。
2. 若触及 AGENTS.md 的重大决策边界，集中提出方案、取舍及推荐并取得批准；未涉及的工作可继续。
3. 实现真实功能及适用的错误路径，更新必要测试；不制造假状态或为过检查而删测试、关闭 Lint、降低质量门槛。
4. 执行适用验证、检查 git diff、自主修复并复验。只修复任务相关问题；不能解决时报告阻塞和证据。
5. 交付简明结果：变更、实际命令与结果、证据路径、剩余风险、待负责人验收事项。未执行不等于通过。

## 2. 一条基础检查命令

在项目根目录（Windows PowerShell 5.1 或 PowerShell 7；CI 使用 pwsh）：

```powershell
.\scripts\verify.ps1
```

本地与 CI 均使用 JDK 17。将 `JAVA_HOME` 指向 JDK，使用 `ANDROID_HOME` 或本地 `local.properties` 的 `sdk.dir` 指定 SDK。安装 `platforms;android-37.0`、`build-tools;36.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`。Host 测试另需 Python 3 与 C++17 编译器（Windows 使用 VS 2022 C++ Build Tools，Linux 使用 GCC 或 Clang）。应用最低 API 为 24。Gradle 版本与分发包 SHA-256 在 `gradle/wrapper/gradle-wrapper.properties`，插件与库版本在 `gradle/libs.versions.toml`。[AGP 兼容表](https://developer.android.com/build/releases/agp-9-3-0-release-notes) · [Kotlin 兼容表](https://kotlinlang.org/docs/gradle-configure-project.html) · [Compose BOM 映射](https://developer.android.com/develop/ui/compose/bom/bom-mapping)

脚本先通过 CMake/CTest 运行原生解析与真实套接字测试（Linux 启用 ASan/UBSan），再执行 `assembleDebug testDebugUnitTest lintDebug :cast-core:test`（根目录选择器覆盖同名 Android 模块任务），并检查 app、cast-media、cast-core 的 JUnit XML 至少存在一项非跳过测试。后续新增 JVM 模块或变体时补充相应任务和报告检查，不削弱已有检查。默认报告路径随真实 AGP/Gradle 验证，若自定义报告路径同步调整脚本。测试报告数量不代表覆盖率或断言质量；禁止空测试。Wrapper 缺失、命令失败、基础测试未实际执行/复用有效结果均不能宣告通过。修改测试或质疑缓存时执行 `-Fresh`（重跑任务且禁用构建缓存）。

GitHub Actions 调用同一脚本，不重复维护验证命令。仅 PR、main push、人工触发，无签名和发布权限。与首次可构建工程一起提交 workflow；空仓库不应出现虚假绿色检查。若仓库套餐支持，首次 CI 成功后将 `android-check` 设为 main 合并必需检查；否则以人工检查 PR 状态作为门槛。不得绕过失败检查。CI 不安装模拟器、不访问真实发送端；执行记录与退出码只能证明已运行的检查。

## 3. UI/设备验证

优先在负责人连接的实体手机上验证功能和 UI，记录实际机型、网络与画面。首页检查横屏 16:9、功能入口和返回，其他页面按场景切换横竖屏。TV 遥控器、其他 Android 版本等手机无法覆盖的条件再用对应设备或模拟器补测。AirPlay 的 Apple 原生发送入口需在 iPhone、iPad 或 Mac 上单独验收。

在同一局域网的电脑运行 `python native/tests/airplay_wire.py --discover <电脑IPv4> <手机IPv4>` 可单独核对 debug 包的双服务枚举、解析、TXT 与信息端点。这个检查不会启动播放。

手机作为热点接收端时，电脑连入该热点，在已开启两种接收的真机上保持 Castora 前台。使用安装了 `async-upnp-client` 的测试环境运行 `python scripts/test-hotspot.py --local <电脑的热点网段地址> --receiver <手机热点网关> --media <测试素材目录>`。电脑发起 SSDP 和 mDNS 组播，向手机投送目录中的 MP4 和 HLS 素材并验证暂停、定位、继续及结束。可加 `--screenshot-serial <设备序列号>` 保存真机截图。

AirPlay 视频链接使用相同的媒体目录。为模拟器 ABI 编译 `native/tests/android_airplay_peer.cpp`，运行 `python scripts/test-airplay.py --serial emulator-5554 --peer build/harness/airplay-peer --media build/harness/fixtures --output build/harness/airplay`。目录中有 `clip.m3u8` 和 `partNNN.ts` 时，同时检查带扩展名与无扩展名的 HLS 地址及实际分片读取。可在独立 Python 环境安装 pyatv 并追加 `--pyatv`，验证独立发送软件。传入 DLNA 测试程序 `--media-peer build/harness/android-peer --coexist` 可验证两个协议的占用隔离。专用 Wi-Fi 模拟器可加 `--cycle-wifi` 验证断网恢复，旧版虚拟 Wi-Fi 与宿主映射位于不同子网时可用 `--fixture-alias` 临时配置媒体地址。首次安装的 API 37 及以上专用模拟器可加 `--check-permission`，验证系统局域网权限拒绝和允许后的接收状态。Apple 原生发送端实测单独记录。

DLNA 的设备验证需要专用模拟器及局域网媒体源。用 NDK 的目标 ABI 编译器编译 `native/tests/android_peer.cpp`（例如 `x86_64-linux-android24-clang++ -std=c++17 -static-libstdc++ native/tests/android_peer.cpp -o build/harness/android-peer`）。准备两段可定位且长于八秒的自有媒体 `clip.mp4`、`song.wav` 和一张 `photo.png`。运行 `python scripts/test-dlna.py --serial emulator-5554 --peer build/harness/android-peer --media build/harness/fixtures --output build/harness/dlna`。控制端通过组播发现应用、发送 SOAP、读取实际媒体时钟并截屏。在同一 Wi-Fi 的手机媒体应用和实体电视上另行验证机型兼容性。Android 17 及以上需要允许本地网络权限。

```powershell
adb devices -l
# 将示例序列号替换为选中的测试设备。触控启动入口使用 android.intent.category.LAUNCHER。
$serial = 'emulator-5554'
adb -s $serial install -r .\app\build\outputs\apk\debug\app-debug.apk
adb -s $serial shell am start -W -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER -n app.castora.receiver.debug/app.castora.receiver.MainActivity
.\scripts\screenshot.ps1 -Name home-tv-focused -Serial $serial
python scripts/test-home.py --serial $serial --screenshots build/harness/T003/home-smoke
adb -s $serial shell input keyevent KEYCODE_DPAD_CENTER
adb -s $serial shell input keyevent KEYCODE_BACK
# 在专用测试设备上运行资源解码断言：
.\gradlew.bat :app:connectedDebugAndroidTest
```

截图脚本使用设备临时文件和 adb pull，不通过 PowerShell 文本重定向传输 PNG；输出 `build/harness/screenshots/`。先确认选中的是测试设备，不抓取私人内容。Gradle 的设备测试可能面向多个已连接设备，按实际目标隔离设备并核验报告。

首页回归脚本仅依赖 Python 3、ADB 与已安装的 debug APK。它冷启动选定的测试设备上的应用，使用 UI Automator 定位中英文操作项，通过实际方向键或点击验证指南、设置与返回。验证首页直达系统网络设置、单一接收开关、分步指南及常见问题。可省略 `--screenshots` 只测行为。

`PassageArtworkTest` 直接解码随 APK 分发的两档 WebP，验证原生像素和位图分配上限。各设备的五次采样通过测试包的 `PassageArtworkTest` 日志标签输出。AndroidX Test Runner 只进入测试 APK。

新 UI 或实质性变更必须按 DESIGN.md：真实安装运行→操作→截图→具备视觉理解能力的 AI 实际打开图片审查→修改复验。记录设备/API、分辨率、语言和状态。至少覆盖适用的默认/焦点、空/失败、内容布局、中文/英文及电视遥控器；手机/平板按影响范围验证。截图采集成功不是视觉审查完成；没有设备/视觉工具时标记未验证，不冒充通过。首版整体视觉基线需要负责人批准，之后一般局部优化由 AI 自主完成。自动化 UI 测试逐步积累，不在本阶段建设截图像素回归系统。

## 4. 不同层级的证据

| 检查 | 何时需要 | 证据 |
| --- | --- | --- |
| 构建/单测/Lint | 工程或代码变更后 | verify 脚本结果、Gradle 报告、真实断言 |
| 设备/UI | 受影响的界面及生命周期 | 实际截图、交互测试、设备/API、失败记录 |
| 投屏联调 | 协议/媒体/网络/会话变更 | 真实发送端、内容、会话组合、连接和回收结果 |
| 性能/兼容 | 影响解码、并发、资源或发布 | 代表性 TV 真机、API 24+、重复/长时测试及实测指标 |
| 发布 | V1.0 或正式发布 | PRODUCT.md 发布标准、商用许可、隐私及负责人批准 |

本地证据只放忽略目录 `build/harness/`，检查 `.gitignore` 已忽略根目录和模块构建产物；否则加入 `/build/` 与 `**/build/`。不得提交密钥、私人投屏内容、真实设备敏感标识或敏感日志。重要可复现结论可以脱敏记录于相关测试或项目文档，不需要逐任务创建报告文件。

## 5. 人工卡点与交付状态

- 需求和重大技术/视觉/安全/授权决策：依据 AGENTS.md 事前确认。已批准产品及架构方向不重复请示。
- 普通编码、单测、修复、局部 UI：自主执行；不擅自放宽门禁。变更审查、提交、推送、合并及发布遵循已有授权，未经授权不执行；初期由负责人确认合并。
- 交付使用 `已通过 / 失败 / 未验证（原因） / 不适用（理由）` 区分各检查。基础检查失败、相关必要验证缺失、重大决策未批准都不得标为可发布。可以保留未完成的开发分支并明确进度，不将其作为完整功能交付。
- AirPlay 合法实现及许可、真实 DLNA/AirPlay 联调、两路独立会话、完整投屏链路的 API 24 真机兼容性、代表性电视的视觉验收及正式发布仍需独立验证或确认。

## 6. T001 初始化验证

2026-12-04，本地故意改错一条设备型号断言，`:cast-core:test` 失败，`verify.ps1` 返回 1。还原断言后，`verify.ps1 -Fresh` 完成 debug 构建、app 2 项单测、core 3 项单测和 Lint。Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

模拟器覆盖 Android 7.0 手机（API 24）、Android 14 平板（API 34）和 Android TV 16（API 36）。实际操作覆盖打开本机信息、页面与系统返回、TV 初始焦点与焦点恢复。平板在旋转、深色模式和 200% 字号下保留详情页。已复核的 9 张中英文运行截图位于本地 `build/harness/screenshots/T001/`。

工作流已通过 actionlint 静态检查。上述记录针对 T001 内部骨架。正式首页的品牌基线见 DESIGN.md。
