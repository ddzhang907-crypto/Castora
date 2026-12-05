# Castora（映界）— 技术架构

> V1.0 · 2026-12-04 负责人集中批准技术架构基线。产品范围以 PRODUCT.md V1.0 为准，开发约定以根目录 AGENTS.md 为准。批准技术方向不等于实现、测试或许可已经通过。正式视觉基线见 DESIGN.md。

## 1. 架构目标与约束

- 接收端 API 24+，TV 优先。标准版可独立安装。面向匹配电视固件的系统版使用独立包名 `app.castora.receiver.system` 和 OEM 平台签名。
- 两个版本共享 DLNA、AirPlay、私有协议和网页投屏。Miracast 接收的 Android WFD 权限、适配器和播放器由系统版组合；无线发现与可用性取决于实际设备。多路并发能力按设备与协议组合验证。
- 系统版沿用 XCast `dcdd5a4` 的 Wi-Fi Direct 建组、RTSP、RTP/RTCP、MPEG-TS 与软件 HDCP 接收实现。接收器主动向来源建立 RTSP，独立于普通 LAN 的生命周期。媒体经硬件 MediaCodec 与独立 PCM 输出；测试发送端仅进入测试包。
- 镜像视频走硬件解码，音频由 Oboe 优先输出，两轨独立推进。URL 推送视频先用 Media3/ExoPlayer，容器或解码不兼容时在同一会话切到 Android MediaPlayer，沿用进度、播放意图及原会话的数据访问策略。
- HDCP 和反向控制默认关闭，按会话协商。API 26+ 的 OEM 配置程序可将本机获授权的 XCast 格式 RX 身份写入应用私有 `noBackupFilesDir/miracast/receiver.identity`，重启应用后生效。身份通过证书及私钥一致性校验后才可启用。保护内容使用独立的受保护 Surface 和软件后端，支持范围取决于内容要求的保护等级。普通 APK、Git 和 CI 不携带设备身份。
- 以接收与会话生命周期为核心，隔离协议、UI 和平台播放实现；协议与媒体类型不同，不强行共享底层管线。
- 核心可测试、可诊断，未来能提取独立 SDK；首版不承诺对外 SDK API 稳定性，不为未确认需求制造抽象。
- 仅采用权利清晰、可合法商用和分发的实现及依赖；不使用原雇主私有源码、内部资料或非公开密钥。AirPlay 的可行性和授权为独立验证事项，未通过不得作为已支持能力发布。

## 2. 已批准技术基线

| 范畴 | 基线及实施建议 |
| --- | --- |
| 语言 | Android 产品业务使用 Kotlin。DLNA、AirPlay 的发现、协议解析、协商及适用传输使用平台无关 C++17；JNI 仅负责 Android 调用与数据转换 |
| UI | Jetpack Compose + Compose for TV；手机/平板使用适用的 Compose 组件，复用品牌令牌；原生视频 Surface 通过互操作接入 |
| UI 状态 | 屏幕级 ViewModel、单向数据流、不可变 UI State、生命周期感知订阅 |
| 并发 | Kotlin Coroutines、Flow/StateFlow；按生命周期和会话管理结构化并发 |
| 构建 | Gradle Wrapper、Kotlin DSL、Version Catalog，固定可复现依赖版本 |
| 依赖注入 | 初期手动装配与构造注入；不默认引入 Hilt/Koin 等框架 |
| DLNA 媒体播放 | AndroidX Media3 / ExoPlayer 优先；图片采用独立适用渲染路径 |
| 实时镜像 | 评估 MediaCodec + Surface；音频按实际格式选用适用解码及 AudioTrack 等输出 |
| 设置 | DataStore；无实际结构化数据需求不引入数据库 |
| 网络 | 原生协议核心使用公开套接字接口。Android 提供接收端的局域网地址、前缀、权限及组播锁。普通 Wi-Fi 和以太网的媒体请求绑定对应的 Android Network。 |
| 测试 | JUnit 单测、Android Instrumented Tests、Compose UI 测试/UI Automator 等按任务选择 |
| 系统 | minSdk 24；compileSdk/targetSdk 按正式分发要求及兼容验证选取，不硬编码当前最新版本 |

初始化时核验 JDK、Gradle、AGP、Kotlin、Compose、TV、Media3、AndroidX 之间的版本兼容与所有传递依赖的 minSdk。Media3 官方核心播放能力最低版本与 Compose for TV 的基础支持范围适合 API 24 方向，但具体所选版本必须实际构建、运行验证。优先稳定版本，不盲目追新或为低版本兼容使用无维护依赖；若存在无法调和的冲突，提交负责人选择，不擅自提高 minSdk。

## 3. 模块边界与依赖

已批准的最小职责集合（模块逐步随纵向切片建立，不先创建空壳）：

| Gradle 模块 | 职责 |
| --- | --- |
| `:app` | Android 入口、应用装配、接收生命周期宿主、设置、TV/触控 UI、设计令牌与组件 |
| `:cast-core` | 纯 Kotlin/JVM 优先：接收器和协议适配契约、会话模型、状态转换、会话协调、接入及资源策略的抽象、控制和错误模型 |
| `:protocol-dlna` | DLNA/UPnP 设备服务、发现、控制和媒体请求适配；实现 core 契约 |
| `:protocol-airplay` | AirPlay 发现、协商、连接及媒体输入适配；实现 core 契约，隔离获授权的外部/native 实现 |
| `:cast-media` | Android 平台播放、镜像解码、图片/音频渲染、Surface 绑定、解码资源管理和媒体诊断；实现 core 契约 |

依赖方向：`:app` 装配 `:cast-core`、协议模块及 `:cast-media`；各协议模块与 `:cast-media` 依赖 `:cast-core`，core 不依赖 Android、UI 或任何具体实现；DLNA 与 AirPlay 互不依赖。app 的页面和 ViewModel 通过 core 门面访问业务，不直接调用协议实现或解码器；Surface 接入通过 media 提供的 Android 渲染绑定契约，使用 SessionId 定位，不把 View/Surface/Context 传入纯 JVM core。

应用装配根创建实例并注入依赖；core 中的协调器通过接口调用注入的协议、媒体及平台能力。协议不得自行启动页面、持有 Activity 或直接操控其他协议会话。网络、日志等通用能力先在实际使用处组织；出现明确复用价值再提取共享模块。禁止循环依赖、巨型 common/utils、无意义的 interface/impl 双份包装及为未来 SDK 引入复杂框架。

建议目录如下，不锁定具体包名、类名与层级数量：

```text
Castora/
  AGENTS.md
  docs/
    PRODUCT.md
    DESIGN.md
    ARCHITECTURE.md
  app/
  cast-core/
  protocol-dlna/
  protocol-airplay/
  cast-media/
  gradle/libs.versions.toml
```

先建立 app + cast-core；DLNA 纵向切片时加入 protocol-dlna 与 cast-media；AirPlay 完成可行性和依赖评估后加入 protocol-airplay。模块粒度调整若涉及核心边界需负责人确认。

## 4. 接收与会话：核心业务模型

建议区分三个生命周期：接收器（是否接收、发现服务、网络变化）；投屏会话（连接、会话控制、关闭）；渲染绑定（可用 Surface 和可见窗口）。Activity 重建或布局变化不应直接重启协议或销毁所有会话；是否继续、暂停或结束某一会话由产品策略及实际平台能力决定。

- Receiver/SessionCoordinator（职责示例，非强制类名）作为业务协调入口，持有唯一会话注册表，对 UI 暴露只读状态及明确的控制动作。接收器状态、单路会话状态与媒体播放子状态分别建模，不能用一个 isPlaying 或全局协议类型表达所有会话。
- 每个会话有内部稳定 SessionId、协议来源、适用内容类型、状态、控制能力及错误原因；区分外部协议标识与内部 ID。协议可能只有单个 renderer/transport 控制实例或无法可靠识别发送端；不凭 IP、设备名或一次媒体请求假定独立发送者身份，不宣称支持尚未验证的同协议并发。
- 建议公共生命周期 `Connecting → Active → Closing → Ended`，失败可进入明确失败状态并清理；暂停、缓冲、首帧、重连等按协议和媒体能力建模。接入请求在创建会话/占用高成本资源前评估接收开关、安全与容量；需要确认时保留限时的待批准状态。每条连接、媒体管线和异步回调关联会话及必要的 generation，过滤过期事件。
- 统一控制动作按 SessionId 路由至对应会话（拒绝、结束及适用的暂停/继续等）。关闭、超时、失败、重复回调须幂等，明确谁拥有并释放 socket、协程、缓冲、解码器、音频轨、Surface 绑定等资源；任何失败不得无故清理其他会话。
- 串行化会话注册表及状态变更（例如单一事件处理循环或明确互斥机制），耗时网络/媒体工作在独立上下文执行，完成结果回投状态协调者；不在共享锁内阻塞或长时间等待。
- 接收器拥有接收生命周期的 scope，每个会话拥有独立子 scope 和错误隔离（例如 SupervisorJob + 显式错误处理）；页面 scope 只管理 UI。取消传播、超时、回收与退出语义应有测试。不要使用无生命周期的 GlobalScope；不得静默吞掉异常。
- StateFlow 适合发布当前可观察状态，不是实时音视频包传输通道；一次性协议事件、控制命令和连续媒体数据选择合适的可靠、有限容量通道或流，明确背压、超时及所有权。

### T004 已实现的控制面

- `CastoraApplication` 持有一个 `Receiver`。首页订阅其只读 `StateFlow<ReceiverState>`，本机名称和网络由 Android 分别提供。T004 骨架装配零个协议适配器。T005 起由应用按前台状态、接收设置与网络装配真实监听。Activity 重建只会重新订阅。渲染绑定由媒体层按 `SessionId` 管理，窗口或 Surface 的销毁不会触发核心的 `end` 或 `stop`。
- 每次启动独立管理监听器。适配器完成真实监听后调用 `ready`，才能提交会话。接纳前按协议及本次连接标识去重并检查容量；只有 `Admission.Accepted` 会转移资源所有权，并分配新的内部 ID。拒绝时资源仍归适配器。监听中断会关闭该协议的接入，已接纳的会话按自身生命周期结束。
- 会话经历连接、激活、关闭和释放。播放子状态由协议回报；适配器在事件源分配递增序号，每次连接使用独立回调。暂停和继续按 ID 与声明能力分派，每路最多一条在途命令，忙时立即反馈。快照聚合当前会话；需要可靠获知某一路的终态时，可等待对应的 `Accepted.awaitEnd()` 获取结束原因及释放结果。
- 会话注册及主音频选择在短临界区内完成。协议工作在各自的协程中执行。结束时先取消并等待会话任务和命令，再调用一次资源释放。停止接收器会拒绝新接入，并等待全部监听器和会话收尾。连接等待上限暂取 30 秒，单次控制与释放暂取 5 秒。适配器须配合协程取消并主动解除阻塞 I/O。
- 默认接纳上限为一个逻辑会话，可在装配时指定。关闭中的会话继续占位，释放失败或超时会保留该名额至本轮停止。首个已激活且有音轨的会话取得主音频；手动选择后保持该路，退出时按接纳顺序回退，无候选则静音。该字段表示期望的音频归属，实际输出、解码容量和同协议并发须经媒体层及设备验证。

## 5. 协议与媒体边界

T005 的 `native/` 可用 CMake 在 Linux、Windows 和 Android 构建。DLNA 的单个网络循环负责 SSDP、HTTP、SOAP 和 GENA，输入大小、并存连接、订阅数量及等待时间有界。XML 使用固定版本 TinyXML-2；协议与监听代码独立实现。Android 适配器独占 Native 句柄，在同一协程中轮询，取消后先退出轮询再销毁。JNI 只在调用栈内借用引用，跨界传递控制字段和低频播放时钟。[公开 AVTransport 规范](https://upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf)

本机开启 Wi-Fi 热点时，优先在热点下游接口的 IPv4 地址上接收。首页和两个协议共用同一次网络选择。热点通常没有 Android Network 句柄，媒体连接按系统路由到热点客户端或上游，仍执行相同的目标地址与重定向检查。Android 16 起读取系统报告的热点接口，旧版本在前台复查未被系统网络占用且具有局域网地址的无线接口。

一个 DLNA renderer 提供一个 AVTransport 实例 0。首次设置有效媒体后申请业务会话，重复 URI 保留进度，同一控制端换片替换会话；占用期间拒绝其他来源改写。来源地址用于同一局域网上的基本隔离。远端 Stop 释放媒体并短时保留 URI 供重播，本机结束清除所有权。Android 媒体层使用 Media3 和绑定网络的 OkHttp，按实际播放器回调反馈时钟，图片独立限量解码。Surface 重建只重绑输出。接收由用户在前台显式启用，网络或权限变化触发收尾及重绑定。Linux、鸿蒙适配须接入各自的网络选择和媒体后端。

AirPlay 的 DNS-SD、mDNS、HTTP/RTSP 监听和设备信息由 C++ 提供。首页的投屏开关控制接收。发布构建通过 `_airplay._tcp` 声明视频 URL 与 HLS。内部 debug 构建按 XCast 已验证的无 PIN、H.264 配置同时公告 `_airplay._tcp` 和 `_raop._tcp`，使用同一个真实 IPv4 监听端口。两份 TXT 与 `/info`、`/server-info` 共用发现配置，包含本机身份、配对标识和公钥。debug 使用已有 Tink 和 Android Keystore 生成并保护每次安装独有的 Ed25519 身份。无 PIN 的 legacy 配对由 C++ 在单条控制连接内管理临时 X25519 协商及双方签名验证，Android 提供标准密码运算。[DNS-SD](https://www.rfc-editor.org/rfc/rfc6763) · [Tink 1.24.0](https://github.com/tink-crypto/tink-java/releases/tag/v1.24.0)

视频 URL 与 DLNA 通过 `UrlSessions` 竞争同一播放名额。Media3 直接读普通 HTTP(S) 媒体。对于发送端持有的 `mlhls` 和 `nfhls` 播放列表，C++ 通过 PTTH 请求资源并校对会话、请求编号和 URL，Android 的 DataSource 将响应交给播放器。两种来源的 HLS 清单在进入播放器前都由同一个 C++ 函数处理 YouTube 缩写分片地址，保留签名参数与原始时间轴。换片或断开会取消待取资源。进度、自然结束与换片通知源自当前播放项的真实状态。[视频推送互操作资料](https://openairplay.github.io/airplay-spec/video/http_requests.html)

内部接收配置支持 RTSP/NTP 会话、H.264 镜像和 RAOP 音乐。C++ 拆帧、重排与请求重传，解码 16 位 ALAC。Android 的 MediaCodec 和 AudioTrack 负责输出，按 SessionId 绑定 Surface。会话可通过临时 SRP 配对建立独立加密的控制与事件通道，并接收该控制连接协商的 ChaCha20-Poly1305 实时音频。[临时配对](https://openairplay.github.io/airplay-spec/pairing/hkp.html)

2026-12-05 负责人批准复用最小公开 PlayFair 源码并保留 GPL 许可证。`/fp-setup` 的消息校验、连接内握手状态、密钥派生与媒体管线由 Castora 实现；媒体密钥变换使用 [固定版本 PlayFair](../native/third_party/playfair/README.md)，没有 XCast 本地构建依赖。握手及临时配对材料限于当前控制连接。视频 AES-CTR 偏移连续跨帧，音频 AES-CBC 按 RTP 包处理，使用 Android 标准密码运算。公开源码许可证及回复常量的 LGPL 声明随 APK 保存。自动化加密发送端已用于实体接收端验证，Apple 原生发送端兼容性仍须实测。

YouTube 虚拟 HLS 的可选兼容策略独立于播放器状态。仅在发送端明确标识为 YouTube 且内部 `receiver` 设置 `youtube_ad_skip=true` 时启用，默认关闭，不增加界面开关。参考 XCast 历史策略，以缺少缩写标记的清单作为广告候选，通过反向资源请求重取主清单；最多三秒或十六次探测，失败则交还原清单正常播放。临时协议进度不写入 UI 或核心播放状态。该启发式不等于通用广告识别，需由真实 YouTube 版本验证。

独立音乐优先使用发送端报告的 RTP 曲目进度。拖动进度条后，接收端通过当前事件通道提交绝对时间，由发送端确认并回报位置。DACP 仅连接当前来源端发布的匹配服务，使用本次会话的 Active-Remote。来源端提供有效状态且明确支持暂停和继续时，core 才把这些操作开放给对应会话。缺少 RTP 曲目进度时可用来源端的 DACP 时长和剩余时间。

协议适配器负责发现/广播、连接协商、协议状态、媒体输入及协议控制反馈；core 只理解通用会话意图与必要能力，不解析 SSDP、SOAP、RTSP 等报文。保留协议专有语义及能力差异；状态与错误映射应可追溯，不虚构统一能力。

- DLNA：以媒体 URL/元数据请求及真实 UPnP/AV 控制为典型输入。媒体 URL 由受控网络层/播放器获取；分别支持视频、音频、图片的适用行为，不能因播放一个 MP4 而宣称 DLNA 全兼容。特别验证常见控制端、重复 SetAVTransportURI、状态回报和并发语义。
- AirPlay：独立评估合法实现、发现和协商、可支持的镜像/音频格式、时间戳、解码及兼容性。镜像通常属于实时流输入，不能假定与 DLNA URL 播放共享同一个 ExoPlayer；未经验证不宣称支持 Apple 设备或受保护内容，不尝试绕过 DRM/认证或使用无授权密钥。
- 媒体契约按能力区分 URL/图片等资源型输入与实时编码媒体流；需要处理时间戳、格式变化、缓冲、关键帧、断流、音画同步等适用场景。接口以 SessionId 和必要类型建模，避免万能 Object/Map 或泄漏协议内部实现。具体数据结构由首个真实切片和第二协议验证后收敛。
- 实时数据面与低频控制面分离；有界队列、明确背压和丢弃策略，避免为每帧进行不必要的拷贝、跨线程或 UI 状态发布。以实测确定线程、缓冲、调度策略。
- 默认优先 SurfaceView；TextureView 或其他合成方式仅在裁切、动画、层叠、布局或设备实测需要时选择。Surface 生命周期独立于媒体连接；明确 attach/detach、重建及失败恢复。若硬件/协议无法无缝重绑定，提供诚实可恢复行为。

## 6. 多路同屏与资源调度

- 首版即以一对多会话建模，不先把播放器、连接状态或当前协议做成全局单例。每路有独立控制、媒体状态、渲染绑定和释放责任；资源池可共享但租约和释放归属明确。
- UI 根据会话列表和布局规则展示单路或多路；添加/关闭会话不应使无关会话重建解码器。画面比例、横竖屏、焦点迁移、布局变更和音频归属需要验证。
- 已批准的默认音频策略：一个用户可识别、可切换的主音频会话，其他路默认静音（以协议、输出能力和后续交互验证为准）；不未经用户选择混合多路声音。系统 AudioFocus 与应用内主音频选择分别处理；主会话结束时合理切换或静音。
- 对参考设备目标至少两路；容量策略综合解码器能力、实际分辨率/编码、并发分配结果、资源及设备稳定性。MediaCodec `getMaxSupportedInstances()` 只是上界提示，并非并发承诺。资源不足时保护已有会话、明确拒绝或受控降级并给 UI 反馈；禁止无界启动或默默挤掉已有会话。
- 建立 DLNA+AirPlay、AirPlay+AirPlay、DLNA+DLNA 等组合矩阵，分别记录协议控制限制及真机结果；不保证每一组合都可由普通接收端实现。若产品最低多路目标验证失败，记录证据并提交负责人决定。

## 7. Android 平台生命周期与安全

- 起步采用用户打开 App 并开启接收的可见生命周期；接收器由应用级组件托管，不直接绑定 Activity 实例。离开、返回、配置变更、锁屏、进程被杀时明确策略；首版不承诺永久后台接收或开机自启。
- 如需后台保持接收或播放，再评估合规 Service/Foreground Service 与用户可感知行为、类型/权限、启动条件和通知。不能把 foreground service 当成永久保活或绕过后台启动限制的手段。单进程优先；不默认引入 AIDL/多进程。
- 根据 OS 版本、targetSdk 和协议核验局域网权限、网络绑定、发现/组播（必要时合理管理 MulticastLock）、网络变化与 Wi-Fi Direct 适用性。Android 17 对 target API 37+ 的局域网访问引入运行时权限要求；不硬编码只需 INTERNET。权限拒绝或服务未就绪必须反映真实状态。
- 最小权限、非必要组件不导出，监听仅在预期网络/接口及接收生命周期内开启。接收关闭、拒绝连接、结束会话应有真实协议/本地执行效果；无账号不意味着无需安全。限制请求大小、连接数量、超时、资源和输入；谨慎解析 XML/网络报文，禁用不必要外部实体；媒体 URL/重定向需有明确策略，防止不必要的本机/敏感地址访问、任意文件访问及未经授权的对外请求。局域网媒体所需 HTTP 兼容与 Android 网络安全配置需按风险验证，不默认全局放开。
- 不上传投屏内容、设备地址、媒体 URL、密钥或用户信息；日志默认脱敏。无需云服务、统计 SDK、广告 SDK、账号体系。涉及安全政策或敏感权限重大决策须负责人确认。

## 8. UI 状态与 SDK 演进

UI 通过屏幕级 ViewModel 将 core 状态映射为 UI State，用户操作经 ViewModel 传给 core 门面；生命周期感知收集，不让 Composable 直接启动 socket/解码器。高频播放状态按需采样，不让视频帧触发全页面重组。设计令牌、TV 焦点、响应式布局和资源化文案遵循 DESIGN.md；模拟状态仅限测试/预览，正式 UI 基于真实接收状态。

未来 SDK 可围绕接收器门面、配置、SessionId、可观察状态、控制和渲染绑定形成交付接口。协议、媒体及 core 不依赖 app 的页面和资源；配置、日志、生命周期、平台适配从明确入口注入。当前这些是内部边界，不承诺公开 API、AAR 依赖聚合方式、跨语言 ABI 或版本兼容，待真实 SDK 需求再设计；避免提前建立插件市场、服务总线或全套分层模板。

## 9. 验证与演进

- JVM：状态转换、并发接入、超时/取消、幂等关闭、重复/过期事件、单路失败隔离、资源分配拒绝、路由正确性。
- Android：接收生命周期、网络切换、权限变化、Surface attach/detach、播放、UI 状态映射、焦点和布局变化。
- 真机联调：API 24 及较新环境、代表性 TV、手机/平板、真实发送端、不同媒体和多路组合。记录发现/连接、首帧、延迟、长时稳定性、内存/CPU/解码并发及断开后的资源回收；不虚构阈值与结果。
- 首次工程任务先完成可构建产品骨架及基础验证；随后 DLNA 的真实纵向切片贯通发现、控制、播放、UI 与关闭；AirPlay 技术/商用许可评估尽早并行。多路模型从第一条会话即建立，实际并发验证逐步完成。
- 架构检查应能落到依赖边界、测试或代码审查，不仅靠 AGENTS.md 的文字。QUALITY.md / CI 明确可执行命令、证据及阻塞规则。没有真实构建与验证不能标记架构已落地。

## 10. 批准记录与待验证事项

2026-12-04 负责人批准以下十项决策，无保留或调整意见：

1. Kotlin + Coroutines + Flow。
2. Compose + Compose for TV。
3. MVVM + 单向数据流。
4. 五模块轻量架构，按实际需求逐步建立。
5. 以 Session 为核心的多路投屏模型。
6. DLNA 与 AirPlay 独立媒体管线。
7. 手动依赖注入，暂不引入复杂框架。
8. 单进程起步，不默认后台永久接收。
9. 多路默认单一主音频，支持切换。
10. 保持 SDK 演进能力，暂不开发独立 SDK。

具体包名、类名、接口细节、库版本、平台实现、默认布局及性能数值由 AI 在既定边界内依据真实证据确定；重大变更按 AGENTS.md 重新确认。第 2 节中未单独批准的依赖与具体实现手段属于推荐实施选择，不能替代兼容性、许可或重大新依赖审查。

T001 已建立 `:app` 和纯 Kotlin/JVM 的 `:cast-core`。应用读取本机型号并呈现当前接收能力，验证入口见 QUALITY.md。AirPlay 合法实现和可行性、DLNA 协议栈选择及并发语义、协议与媒体依赖的 API 24 兼容性、代表性 TV 解码/Surface 能力、权限及发布 targetSdk 仍需后续验证。

## 11. 官方参考

- Android architecture recommendations: https://developer.android.com/topic/architecture/recommendations
- Compose for TV: https://developer.android.com/training/tv/playback/compose
- Media3 supported devices: https://developer.android.com/media/media3/exoplayer/supported-devices
- Surface types: https://developer.android.com/media/media3/ui/surface
- MediaCodec capabilities: https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities
- Local network permission: https://developer.android.com/privacy-and-security/local-network-permission
- Foreground service restrictions: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Foreground service types: https://developer.android.com/develop/background-work/services/fgs/service-types

参考资料用于方案判断，不构成实际设备兼容、并发或 AirPlay 授权证据。


## 私有协议与网页投屏

Android 发送端独立安装，使用系统 MediaProjection 采集屏幕。Windows 与 Linux 共享 `native/xcast-sender` 的 C++20 协商、RTP、反馈及重传实现。Windows 的显示捕获、Android 的 Kotlin 传输、Linux 的桌面门户各自管理平台资源。Android 和 Windows 也可向 DLNA 播放设备投送本地文件。

接收端的 `MirrorAdapter` 把每次协议启动映射为 Castora 的一个 Session，设备名仅供显示。会话独占媒体租约，Surface 可以随布局重新绑定。主音频由 Receiver 选择。布局支持一至九格，当前同时接纳上限为两路。接收端反控需要单路会话、发送端系统权限与配对同意。

`services/webcast` 提供一次性配对码和 WebSocket 信令，浏览器与 Android 通过 WebRTC 传输媒体。发行构建通过 `-PcastoraWebOrigin=https://…` 指定本方服务。调试默认使用本机 8080 端口，可在所选手机上通过 ADB reverse 接通信令。网页后端和发送端分别构建，均无需外部源码目录。
