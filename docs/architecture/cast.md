# Cast 接口契约

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


现行 Cast 位于 `:application`（包名 `app.tvlink.app`），含投屏状态机（`CastFeature`）、控制通道 `CastController`、内嵌 HTTP 供片服务 `MediaHttpServer` 与媒体缓存/引用计数；宿主经 `TvLinkApp` 动作与 `AppSnapshot.cast` 交互，选媒经 `MediaPicker`/`AndroidMediaPicker`。 [CastFeature](../../core/application/src/androidMain/kotlin/app/tvlink/app/CastFeature.kt) · [应用协作](application.md#独立拥有者的交接)

## 模块边界与公开面

- **项目依赖**：仅依赖 `api(project(":connection"))` 与协程库；不依赖 Android SDK、Compose、`:application` 或 `:discovery`（本机局域网地址经 `AppViewModel` 构造注入 `mediaHost`）。
- **公开类型**：
  - `CastFeature(parent, permitsTarget, permitsVisit, ioDispatcher, mediaHost, showNotice)`：暴露 `val state: StateFlow<CastState>`、`val picker: CastPicker`、`val isChannelAlive: Boolean`、`onSelectionChanged`、`ensureAlive`、`pick`、`play`/`pause`/`seek`/`volumeTo`/`rateTo`/`stop`、`destroy`/`awaitStopped`（`file(...)` 保持 `internal`）。
  - `CastState(ui: CastUiState, mediaServerUrl: String, serverInfo: CastServerInfo?)`（含只读 `isStoppable`），其中 `CastUiState` 密封区分 `Unavailable` 与 `Ready(status: CastStatus)`，`CastPlayState` 表示播放阶段。
  - `CastPicker(permitsPick, receive, preparationScope)`：暴露 `val state: StateFlow<CastPicker.State>`、`queue`、`claim`、`beginResult`、`launchPreparation`、`canPrepare`、`complete`、`cancel`、`close`、`recordCacheReleaseFailure`、`awaitPreparation`。
  - `PreparedCastMedia(file, title, cover, onRelease)` 及 `PreparedCastMedia.copyToCache(...)`：持有主媒体与可选伴随封面 `cover: PreparedCastMedia?` 的独立读者引用计数与释放回调。
- **模块内封装**：`internal class CastController` 与 `internal class MediaHttpServer` 封装线协议与 HTTP/Range 供片实现，不向 UI 或外部模块暴露。

## 目标、页面与控制连接

`AppViewModel` 在构造 `CastFeature` 时注入 `permitsTarget = appStore::permitsTarget`、`permitsVisit = { appStore.view.value.castVisit == it }` 与 `mediaHost = { localLanAddress()?.hostAddress }`，并随选台变化、恢复前台（`ensureAlive`）或应用退出（`destroy`/`awaitStopped`）推动生命周期。

- **只采纳当前选台**：`onSelectionChanged`、`ensureAlive`（仅对 `lastTarget` 与匹配端点）与 `control` 动作在 `intentLock` 内核对 `selectionId` 与 `permitsTarget`，过时请求拒绝；发生 Wi‑Fi 路由失效时，控制写、`permitsWrite` 与 HTTP 读取通过 `permitsTarget` 立即阻断，空目标快照到来后清理媒体服务与控制通道。 [Connection 目标许可](connection.md#独立资源的目标许可)
- **候选建连与兜底端口**：`connectMutex` 单飞串行控制通道建连与退役，避免并发建连残留双会话（先断旧再建新）；未指定端口时依次尝试 `13520` 与 `13521`。`beforeControllerPublication` 前后复核 `generation` 与 `permitsTarget`，失败时仅在无保留媒体或目标撤销时关闭媒体服务，防止陈旧 `mediaServerUrl` 绕过守卫。`publishServerInfo` 在 `connectMutex` 外同步请求 `GET /server-info` 后核对 `controller === built` 发布。
- **控制报文与长连接**：`CastController` 用 `reqLock` 串行发起请求，仅接受完整 CRLF/LF 分隔头部（含对端旧式 obs-fold 折行兼容）且无冲突/非法的 `Content-Length`（冲突、非法或截断直接断开并把 `setMediaResult` 判为 `UNKNOWN`）；保留单行上限后丢弃超出 64 KiB 上限的正文再关闭连接。播放后按 ~1 次/秒轮询 `GET /playback-info`。

## 锁分离、媒体替换与停止并发

严格固定加锁顺序 `connectMutex -> mediaLock -> intentLock`；网络建连与 HTTP I/O 均在 `mediaLock` 外执行：

- **选媒与建连解耦**：`connectMutex` 仅串行化控制连接建立/拆除；选媒预留 `reservePick`、登记 `register`、结算 `settle` 与 `flushMedia` 使用短同步锁 `mediaLock`。即使控制通道正在拨号或超时重连，界面发起 `pick()` 仍可立即完成槽位与容量预留。
- **容量与生命周期**：全模块保留最多 2 份未完全释放的内容包（覆盖 `configured`、未释完 `retired`、互斥的 `activating` 与 `uncertain`）。仅保留媒体替换流程：`register` 注册主媒体与可选 `media.cover`，`SetMedia` 获 200 后退休旧注册（立即注销 URL 并关断既有 HTTP 读者，待全部读者释放文件才计入释放完成并释放封面），再发送 `Play`；`SetMedia` 应答丢失记 `UNKNOWN` 进入 `uncertain` 并保留供片，不自动重放。
- **停止与普通控制分离**：`play` / `pause` / `seek` / `volumeTo` / `rateTo` 共用 `controlling` 门控；`stop(target)` 使用独立 `isStopping` 标记与 `mediaLock`，在任意普通控制阻塞等待对端回包期间仍可立即注销当前供片、推进 `mediaGeneration` 并随后在通道可用时发出 `POST /stop`（若正处于 `activating` 则直接断开控制通道）。

## HTTP 供片与零拷贝传输

`MediaHttpServer` 从 8192 向上探测可用端口绑定监听，限流同选台 `allowedClientIp`、校验 `permitsRead` 并拒绝 `..` 路径；请求行上限 8 KiB、请求头累计上限 32 KiB，超限即关断连接；每监听器固定 4 工作线程与 4 排队槽，跨监听代际共用 8 并发客户端信号量与最多 2 个退出中监听器预算。供片输出保留 `FileChannel.transferTo` 零拷贝路径，并在平台不支持时从断点无缝回退到 256 KiB 缓冲拷贝；支持全量 `200`、后缀/区间 `206` 与非法区间 `416`。

## 验证入口

- `:application:testAndroidHostTest`：覆盖 `CastControllerTest`（连失败清理、帧长规则、轮询与背靠背请求）、`MediaHttpServerTest`（全量/Range/416/IP 限制/请求限额与大文件零拷贝）、`PreparedCastMediaTest`（读者引用与伴随封面双释放）、`CastPickerTest`（槽位竞态、关闭等待与注入作用域准备）及 `CastFeatureDisconnectTest` / `CastFeatureHealTest` / `CastFeatureConcurrencyTest`（建连期 `pick`、在途控制期 `stop`、音频伴随封面替换与断线/换网回环）。
- `:checkArchitecture` 与 `:checkDomainContracts`：校验 `:cast` 仅依赖 `:connection`、无 Android/Compose 导入，并验证外部仅可消费 `CastFeature.state`、无法直接访问 `internal` `CastController` 与 `MediaHttpServer`。
