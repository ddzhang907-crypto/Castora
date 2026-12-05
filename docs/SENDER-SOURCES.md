# 发送端与网页投屏源码

本仓库基于已授权的 XCast 源码版本 `dcdd5a4ef02d7460500e6c7cb1979ca9680e3093` 迁入私有协议、实时镜像、网页信令和独立发送端。模块内部保留了协议字段、JNI 符号和兼容性命名。Castora 接收器负责会话身份、接纳、主音频、渲染资源和产品界面。

- Android 的标准接收端用 `:app:assembleStandardDebug` 构建，系统版用 `:app:assembleSystemRelease`。系统签名目录由 `CASTORA_SYSTEM_SIGNING_DIR` 指定，默认取仓库忽略的 `.signing/`，内含 `system.keystore` 及提供 `system.storePassword`、`system.keyAlias`、`system.keyPassword` 的 `signing.properties`。CI 仅构建并检查未签名的系统 debug 产物。接收端最低 API 24。独立 Android 发送端用 `:sender-android:assembleDebug` 构建，最低 API 29。
- Windows 使用 `tools/build/build_windows.ps1 -Configuration Release -Test -Package`。Linux 使用 `bash tools/build/build_linux.sh --test --package`。两个桌面端共用 `native/xcast-sender`。
- 私有协议沿用 XCast 的 RTCP 反馈、限时重传、可协商 FEC 和分级降档。短时波动优先保持分辨率，持续压力才调整视频档位。同一会话内换档保留 UDP 端口和未变化的音轨。Kotlin 与桌面 C++ 共用 `tests/fixtures/xcast/quality-adaptation.json`；实体接收端可用 `native/tests/private_tier_sender.py` 注入单个丢包并验证 1080p 到 720p 的切换。
- 网页、配对码、信令和浏览器验收入口见 `services/webcast/README.md`。

WebRTC 固定二进制、来源修订、补丁哈希与许可证在 `third_party/webrtc`，构建时校验。Opus 在 `native/opus/third_party` 按文件校验，并附上 BSD 许可及随源码提供的授权声明。桌面 JSON 实现使用 MIT 许可，Catch2 仅用于测试。Linux 桌面端动态使用系统 Qt 和 GStreamer，运行时编解码能力取决于已安装的插件。Oboe 依赖与校验记录位于 `modules/media/audio-output/third_party`。Castora 品牌图形来自本仓库原有 Android 图标。
