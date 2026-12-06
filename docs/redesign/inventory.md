# TVLink 重设计盘点（inventory）

> 目的：为重设计提供旧实现的完整参考。旧代码是参考资料，不是要保持的契约。
> 范围：本仓库当前工作区全部源码、测试与文档（18 个 Gradle 模块，见 `settings.gradle.kts`）。
> 标注：**【确认】**＝已在源码、测试或仓库文档中直接核对；**【推测】**＝由代码或平台行为推断，尚未真机/运行验证。
> 依据格式：`文件路径::函数/类/方法`。任何结论都可回到对应符号核对。

---

## 1. 项目目的

### 1.1 现在实际在做什么

- 【确认】TVLink 是面向 YunOS 电视/盒子的局域网控制客户端，Kotlin Multiplatform + Compose Multiplatform，Android 与 Windows Desktop 两个宿主；协议来自对 `com.yunos.tvhelper` v5.2.2 的逆向，不含原 App 代码/素材/商标。依据：`README.md`「TVLink」「范围与许可」。
- 【确认】18 个 Gradle 模块：`:androidApp`、`:desktopApp`、`:shared`、`:protocol`、`:coordination`、`:connection`、`:application`、`:discovery`、`:cast`、`:remote`、`:idc-business`、`:provisioning`、`:apps-api`、`:apps`、`:history-api`、`:history`、`:screenshot-api`、`:screenshot`。依据：`settings.gradle.kts::moduleDirs`。
- 【确认】产品实际能力分五块：设备发现与选台（mDNS/子网/手动 IP）、遥控（按键/触控板/手柄/方向盘/体感/IME/ASR 文本）、投屏（控制通道 + 内嵌 HTTP 供片）、电视截屏、应用管理与设置（RPM、系统属性、魔投设置、BLE 配网）、历史直连。依据：`core/application/.../AppNavigation.kt::AppScreen/MainTab/MoreSub`、`clients/shared/.../ui/MainShell.kt`。
- 【确认】正常产品入口是双端宿主创建 `AppViewModel` 后进入 `App(vm)`：Android `clients/android/.../MainActivity.kt::onCreate`，桌面 `clients/desktop/.../Main.kt::main`，共享 UI `clients/shared/.../ui/App.kt::App`。
- 【确认】没有实现：二维码配对（`IdcLoginType.QRCODE` 只有常量，无生产调用）、云端账号/支付/搜索/推送/弹幕、手机端语音识别（`VoiceButton` 是文本输入）、WAN 中继、图片预载/多点触控 UI。依据：`core/protocol/.../IdcConnection.kt`、`clients/shared/.../ui/widgets/VoiceButton.kt`、`README.md`「范围与许可」、`docs/re/reference/cloud-services.md`。

### 1.2 README 声称与实际的差异

| README 声称 | 实际情况 | 依据与标注 |
|---|---|---|
| 「文本语音指令」/「🎤 语音指令」 | 只发送文本到电视 ASR 模块，不做本地语音识别或录音 | 【确认】`clients/shared/.../ui/widgets/VoiceButton.kt::VoiceButton` 注释与实现；`features/idc-business/.../AsrTextService.kt` |
| 功能表「支持」 | 只表示代码路径存在，不表示真机可用；README 自己也有此限定 | 【确认】`README.md` 第 20 行；`docs/history/device-validation-2026-07.md` |
| 「体感遥控 Android 支持」 | 依赖手机传感器；Desktop 固定不可用 | 【确认】`clients/shared/.../ui/widgets/MotionSensor.android.kt`、`Platform.desktop.kt::hasMotionSensor`、`docs/architecture/remote.md` |
| 「应用列表、打开、卸载、URL 推装」 | 需要电视内置 `com.yunos.idc.appstore`；被测固件 M638_ALI 没有该模块；原 App 也没有这些 UI 调用点 | 【确认】`docs/re/05-idc-modules.md`「rpm」；`docs/history/device-validation-2026-07.md` 07-22；`features/apps/.../RpmCodec.kt` |
| 「电视截屏」 | 有 `rcsVersion >= 2100200800` 版本门；未知版本只能“尝试”；`AVAILABLE` 不保证电视响应 | 【确认】`features/screenshot/.../Screenshot.kt::availability`；`core/protocol/.../IdcPackets.kt::SCREENSHOT_MIN_RCS_VERSION`；`docs/re/04-local-projection-screenshot.md` §6 |
| 「本地媒体投屏」 | 控制通道 200 应答不等于实际播放效果；音乐封面、倍速、seek 单位未全部真机验收 | 【确认】`docs/history/device-validation-2026-07.md`；【推测】`docs/re/04` 未确认项 |
| 「mDNS 与子网发现」 | mDNS 是 best-effort：失败只打印 stderr 并继续子网扫描；多台实测曾无应答、Windows 有 `WinError 10065` | 【确认】`features/discovery/.../Discovery.kt::runMdns`；`docs/history/device-validation-2026-07.md` |
| 「远程文字输入」 | IME 由电视发起；被测固件可能根本没有 IME 能力（原 App 同固件也不弹） | 【确认】`features/remote/.../ImeController.kt`；`docs/re/02-remote-control.md` §5；`docs/history` 07-25 |
| 「MagicCast BLE 配网」 | 只有假 GATT 单测，没有真实 MagicCast 硬件验证 | 【确认】`docs/architecture/provisioning.md`；`features/provisioning/src/test/.../ProvisioningTest.kt` |
| 桌面「支持」与使用 | 便携包不含 JRE，需要用户自备 Java 17+；只在 Windows CI 打包验证，代码本身是 JVM/Compose | 【确认】`clients/desktop/build.gradle.kts`；`.github/workflows/build.yml`；README「构建与运行」 |
| 未列出的「魔投设置」 | 设置页实际有魔投设置卡片（固件/IP/MAC/SN/UUID、分辨率、重启、恢复出厂、网络诊断、重连），仅模块在线时出现 | 【确认】`clients/shared/.../ui/screens/SettingsScreen.kt::DongleSettingsCard`；`features/idc-business/.../DongleSettingService.kt` |

---

## 2. 功能取舍表

> 「建议」只是建议：保留 / 修改 / 删除 / 未决。最终取舍由产品负责人决定。

| 功能/行为 | 入口 | 现状问题 | 建议 | 理由 |
|---|---|---|---|---|
| mDNS + 子网扫描发现 | 设备页「重新扫描」→ `AppViewModel.startDiscovery` | 没有停止入口，最坏约 30s；进入 Wi-Fi 会取消扫描但不自动重启；mDNS 失败完全静默；Desktop 固定 `/24` 且无网络观察；候选上限 256 静默丢弃 | 修改（保留两条通道，补可停止/进度/失败提示） | 【确认】`features/discovery/.../Discovery.kt::start/updateNetwork/publishCandidates`；`docs/architecture/discovery.md` |
| 手动输入 IP | 设备页输入框 + 键盘 Go | 没有独立「连接」按钮；只接受 IP 字面量；目标没有 name/model，后续设置页显示空名 | 修改（加显式提交按钮、回退显示 IP） | 【确认】`clients/shared/.../ui/screens/DevicePickerScreen.kt`；`core/connection/.../TargetValidation.kt::isValidTarget` |
| 设备卡片 / IB-only 提示 | 设备页 `LazyColumn` | 按 IP 字符串字典序（`.10` 在 `.2` 前）；`key = ip`；没有「上次设备」卡片 | 保留（信息层次） | 【确认】`DevicePickerScreen.kt::DeviceCard`；`Discovery.kt::publishCandidates` |
| 选台首连（IDC/IB 并行） | 卡片、历史、手动 IP → `AppStore.choose` | 首连失败不自动重试（产品政策）；两个通道状态独立，设备页只显示 IDC 的失败文案 | 保留（政策），修改（同时显示 IB 状态） | 【确认】`core/connection/.../device/IdcLane.kt::scheduleReconnect`、`IbLane.kt`；`DevicePickerScreen.kt` |
| 自动重连 | 后台/掉线 | IDC：5s 后一次、再 15s 一次、最多 2 次；IB：掉线 1s、失败后每 5s 无限重试；口径不一致 | 保留（给 IB 设上限/退避,将二者统一策略） | 【确认】`IdcLane.kt::FIRST_RETRY_MS/RETRY_INTERVAL_MS/MAX_RECONNECT`；`IbLane.kt::schedule`；`docs/architecture/connection.md` |
| 手动重试 / 断开 | 设置页「重试」「断开当前设备」 | 重试读取点击瞬间的当前选台，可能作用到新目标；`STALE` 无提示；断开保留历史 | 修改（提示 STALE），保留断开语义 | 【确认】`clients/shared/.../ui/AppViewModel.kt::retryConnection`；`core/application/.../AppStore.kt::retry/disconnect` |
| Wi-Fi 路由失效断开 | Android `PlatformDiscovery` 回调 | 即使只是从一个已知 SSID 切到另一个也会断开并回设备页；不自动重扫；取消启动恢复资格 | 保留（安全优先），修改（提示后自动重扫） | 【确认】`clients/shared/.../androidMain/.../PlatformDiscovery.kt`；`features/discovery/.../WifiDiscoveryRoutes.kt`；`AppStore.kt::wifiRouteInvalidated` |
| 历史直连与保存 | 冷启动 `AppStore.start` | 没有「忘记历史」UI（`forgetHistory()` 无调用者）；IB 先成功时可能只保存 IP；保存失败只给 Snackbar | 修改（补管理入口、IDC 成功后补写） | 【确认】`core/application/.../AppStore.kt::forgetHistory`；`core/connection/.../DeviceSelection.kt::hasRemembered`；`features/history/.../History.kt` |
| 按键遥控 | 遥控 tab → 按键面板 | 无长按/连发；旧 IB（<3.13）部分键回退 IDC；IDC 回退在真机上时好时坏 | 保留（长按是产品范围，也做） | 【确认】`features/remote/.../RcController.kt::keyClick/keyCommand`；`core/protocol/.../ib/IbData.kt::RcKey`；`docs/re/02-remote-control.md` |
| 触控板 | 遥控 tab → 触控板面板 | 无滚动（IB 无 scroll 事件）；没有原 App 的手势→方向键翻译；无 IB 时鼠标区禁用 | 保留（限制），修改（不移植手势翻译） | 【确认】`clients/shared/.../ui/screens/RemoteScreen.kt::TouchpadPanel`；`docs/architecture/remote.md` |
| 手柄 | 遥控 tab → 手柄面板 | 必须已有 IB；UI 摇杆无死区（线协议死区 0.05）；键码来自混淆常量，个别键未逐一真机验证 | 修改（死区/验证），保留 | 【确认】`RemoteScreen.kt::JoystickPanel`；`features/remote/.../InputSession.kt::toWireAxis`；`docs/re/02` §3 |
| 方向盘 | 遥控 tab → 方向盘面板 | 必须已有 IB；方向取反；实际方向未真机验收 | 保留（对照原 App），补验证 | 【确认】`RemoteScreen.kt::WheelPanel`；`docs/re/02` §4.2；`docs/history` |
| 体感 | 遥控 tab → 体感面板（Android） | 仅 Android；编码假设竖屏；`ON_PAUSE` 不停止传感器；只有一个传感器时另一个回调永不触发 | 删除 | 【确认】`RemoteScreen.kt::MotionPanel`；`clients/shared/.../androidMain/.../MotionSensor.android.kt`；`InputSession.kt::motion` |
| 语音指令（文本转发） | 遥控页底部「🎤 语音指令」 | 命名像语音识别；ASR 超时可能不发 `record_stop`；16K 校验未计 JSON 转义后的 64K 传输上限 | 修改（改名/超时补 stop/统一长度口径） | 【确认】`VoiceButton.kt`；`features/idc-business/.../AsrTextService.kt::execute`；`core/protocol/.../idc/IdcVConn.kt::send` |
| IME 电视输入 | 电视发起 → 遥控页弹窗 | 只在遥控 tab 渲染；失败静默；最终文本写失败时 `ImeAction` 不发；未消费 inputType/options/actionId；超长更新静默吞字 | 删除 | 【确认】`features/remote/.../ImeController.kt::openInput/drain/fitsInput`；`RemoteScreen.kt` |
| 按键震动 | 所有 `RcButton`/`PillButton` | 刻意绕开系统触摸反馈开关（真机回归）；桌面 no-op | 保留 | 【确认】`clients/shared/.../androidMain/.../Platform.android.kt::keyVibrate` |
| 选媒投屏（图片/视频/音频） | 投屏 tab 三张卡片 | 单槽；无进度/取消；Android 复制上限 1 GiB；MIME 按标题扩展名；Desktop 直接引用原文件；缓存文件可能残留 | 修改（进度/取消/缓存清理/MIME） | 【确认】`features/cast/.../CastFeature.kt::pick/file`；`MediaHttpServer.kt::mimeOf`；`PreparedCastMedia.kt::copyToCache`；`clients/shared/.../ui/widgets/PlatformPicker.*.kt` |
| 播放控制（播放/暂停/退出/进度/倍速/音量） | 投屏页 | 部分固件不推 `/event`，靠 1s 轮询；`/rate` 必须是整数（小数挂死 TV）；seek 单位仍有不确定；播放完成后仍轮询 | 保留（轮询），修改（完成停轮询、单位验证） | 【确认】`features/cast/.../CastController.kt::startPolling/rate`；`docs/re/04`；`docs/history` |
| 媒体 HTTP 供片与安全 | 后台 `MediaHttpServer` | 仅来源 IP + 不可猜 UUID；不支持 HEAD/query/404/多区间；无写超时；端口 8192 起最多 100 个 | 修改（HTTP 语义/超时），保留（UUID + IP 白名单） | 【确认】`features/cast/.../MediaHttpServer.kt::serve/serveEntry/readRange`；`docs/architecture/cast.md` |
| 投屏通道自愈 | 后台 | 10s 无响应即判死；heal 一次；双控制会话会让 TV 归属错乱 | 保留 | 【确认】`CastController.kt::requestRaw`；`CastFeature.kt::healChannel`；`docs/history` |
| 截屏 / 连拍 ×5 / 保存 | 更多 → 电视截屏 | 版本门；保存按钮用 `latest` 而非预览的 `displayed`；Desktop 无解码像素上限；Android 6–9 保存可能失败（`RELATIVE_PATH`+无写权限） | 修改 | 【确认】`features/screenshot/.../Screenshot.kt`；`clients/shared/.../ui/screens/ScreenshotScreen.kt`；`PlatformImage.*.kt`；【推测】API≤28 保存失败 |
| 应用列表 / 打开 / 卸载 / URL 安装 | 更多 → 应用管理 | 需要电视 appstore 模块；按钮不按 readiness 禁用；安装对话框无条件关闭；页面只显示最后一条操作/安装观察 | 修改 | 【确认】`features/apps/.../Apps.kt`；`clients/shared/.../ui/screens/AppsScreen.kt`；`docs/re/05` |
| 卸载二次确认 | 应用列表行尾「卸载」 | 30 秒一次性令牌，绑定目标与模块；过期无倒计时显示 | 保留（补倒计时） | 【确认】`Apps.kt::askUninstall/confirmUninstall`；`docs/architecture/apps.md` |
| 系统属性查询 | 设置页「系统属性」 | 只读；单飞 5s；失败文案笼统 | 保留 | 【确认】`features/idc-business/.../SysPropService.kt::getProp`；`SettingsScreen.kt` |
| 魔投设置 | 设置页卡片（模块在线时） | 网络诊断无结果展示；`getSysInfo` 失败不重试；`ask` 返回 null 时静默；多模块只取第一个 | 修改 | 【确认】`features/idc-business/.../DongleSettingService.kt`；`SettingsScreen.kt::DongleSettingsCard` |
| 连接信息 / 投屏服务信息 | 设置页「当前连接」「关于」 | 硬编码「TVLink 1.0」；手动 IP 目标设备名为空 | 修改 | 【确认】`SettingsScreen.kt` |
| MagicCast BLE 配网 | 更多 → 魔投配网（仅 Android） | 无真实硬件验证；固定 `security=2, hotel=0`；权限只请求一次且被拒无提示；成功后同页锁定 | 删除（先验证硬件），修改（权限提示/安全类型） | 【确认】`features/provisioning/.../Provisioning.kt::encode`；`clients/shared/.../androidMain/.../DongleBlePairer.kt`；`DongleScreen.android.kt` |
| 导航与返回 | tabs/子页 | Android 返回：子页→更多根→遥控根；Cast 根也回遥控；DevicePicker 直接退出 | 保留（产品语义） | 【确认】`clients/shared/.../ui/App.kt::canBack`；`core/application/.../AppNavigation.kt::applyAction` |
| 主题与品牌 | 全部页面 | 遥控 tab 恒深色，其余跟随系统；M3 色板/品牌渐变 | 保留 | 【确认】`clients/shared/.../ui/theme/*`；`App.kt::TvTheme` |
| 桌面窗口与打包 | `:desktopApp` | 不保存窗口尺寸/位置；便携包需要用户自备 Java 17+；只有 Windows 打包验证 | 删除（窗口状态/跨平台） | 【确认】`clients/desktop/.../Main.kt::main`；`clients/desktop/build.gradle.kts` |
| 全局提示（Snackbar） | 所有页面 | 最新一条优先，旧提示会被取消；没有分级/历史 | 修改（有界队列或分级） | 【确认】`clients/shared/.../ui/App.kt::LaunchedEffect(currentNotice?.id)`；`AppViewModel.kt::AppNotice` |
| 桌面魔投占位对话框 | `Platform.desktop.kt::DongleScreen` | 桌面「更多」不显示入口，因此是不可达路径 | 删除（或保留为防御） | 【确认】`clients/shared/.../ui/screens/MoreScreen.kt`；`Platform.desktop.kt` |
| 应用关闭 / 退出 | Android 返回退出；桌面关窗 | Android 异步关闭不等待报告；桌面等待 `requestClose().await()`；5 秒共同截止 | 保留（桌面），未决（Android 退出提示） | 【确认】`AppStore.kt::requestClose`；`core/application/.../AppShutdown.kt`；`clients/desktop/.../Main.kt` |

---

## 3. 隐藏知识

> 旧代码删除后最容易丢失的部分。每条给出机制、位置与“为什么必要”。宁多勿漏。

### 3.1 协议与传输（core/protocol、core/coordination）

- 【确认】IDC 头是 16 字节大端：magic `130311`、key、packetId、total（含头）。`core/protocol/.../idc/IdcPackets.kt::IdcPacket.encode/decode`。为什么：所有帧解析的基础；`total` 包含头。
- 【确认】登录前 key 为 `UNASSIGNED_KEY=-130324`；收到 `LoginResp` 后 `IdcConnection.applyLoginResp` 保存 `connKey`，每次写包前 `writePacket` 重新赋 `packet.key`。`IdcConnection.kt::applyLoginResp/writePacket`。为什么：同一个 packet 对象可能被复用，key 只能在登录后知道。
- 【确认】端口分工：`TCP_PORT=13510` 正式控制、`TCP_PORT_DETECT=13511` 探测；IB `3988`。`IdcConst`、`IbConst`。为什么：发现只看 13511，连台用 13510。
- 【确认】IDC 帧读取把两类故障分开：magic 不匹配或 `total` 越界（<16 或 >1 MiB）→ 返回 null 并拆连；整帧读出但 body 解码失败 → 打印并跳过该帧继续读。`IdcConnection.kt::readPacket`。为什么：失步后帧边界不可信必须拆连；TV 重发怪包不应造成重连风暴。测试 `core/protocol/src/test/.../IdcStreamDesyncTest.kt`、`IdcFrameSkipTest.kt`。
- 【确认】未知 packetId 解码为 `RawIdcPacket` 而非失败；JSON 解析失败返回空对象。`IdcPackets.kt::IdcPacket.decode/parseJsonObject`。为什么：新固件推送不能被读循环打断。
- 【确认】LPString/LPBytes 长度 ≤0 返回空，超过剩余字节抛异常。`IdcPackets.kt::getLPString/getLPBytes`。为什么：负长度不能分配；越界必须让上层“跳帧”生效。
- 【确认】IDC 写端是单线程 FIFO（`idc-send`），普通写配额 64、管理写（心跳）预留 2；关闭时 `WriteTask.discard()` 以 `NotWritten("Closed")` 完成排队者。`IdcConnection.kt::beginConnect/enqueue/WriteTask.discard`。为什么：Android 主线程不能写 socket；有界内存；心跳不能被业务突发饿死。
- 【确认】写许可在真正写出前才求值（`permission()`），入队后撤销的陈旧数据不会上线。`IdcConnection.kt::send/writePacket`。为什么：撤销与写出之间存在窗口。
- 【确认】`IdcVConn.send` 限制 payload ≤65536 并 `copyOf()`；首次发送先写且只写一次 `VConnSyn`，SYN 与 DATA 共享同一 FIFO；`acquire()` 在锁内检查 `isActive && permission()`。`core/protocol/.../idc/IdcVConn.kt::send/writePayload`。为什么：单帧上限；调用方后续修改数组不影响已入队内容；TV 要求先 SYN。
- 【确认】IDC 握手期 `soTimeout=timeoutMs`，登录后复位 0。`IdcConnection.kt::connect`。为什么：握手不能永久阻塞，稳态不能因空闲被误杀。
- 【确认】`awaitLogin` 用墙上时钟 `System.currentTimeMillis()` 作 deadline，并忽略 `LoginEncryptionResp`；TVLink 固定 `ver=0` 明文。`IdcConnection.kt::awaitLogin`。为什么：加密 seed 封装依赖闭源 native；代价是墙钟跳变会影响握手超时【推测】。
- 【确认】心跳固定 20s 周期（`startHeartbeat`），落后 2 拍判死；ACK 用 `maxOf` 防乱序回退；`ping()` 单探测、写入预算 + ACK 预算各受 3s 限制，用于截图/应用超时后的半开探活。`IdcConnection.kt::startHeartbeat/dispatch/ping`。为什么：心跳周期最坏 ~60s 才判死，业务需要 ~3s 结论。测试 `IdcConnectionPingTest`、`IdcProbeTest`。
- 【确认】`detect()` 登录成功后立即 `close()`。`IdcConnection.kt::detect`。为什么：发现只需要设备信息，不关会留下心跳/reader 线程（`IdcConnectionLeakTest`）。
- 【确认】模块重复 online 复用同一 `IdcVConn`（同一 key 且 active）；`VConnFin` 或 `isOnline=false` 都走移除；`ModuleAvailability.m_name` 只有在 name 与 category 同时是字符串时才拆 JSON，冒号不拆。`IdcConnection.kt::updateModule/removeModule`、`IdcPackets.kt::ModuleAvailability.decodeBody`。为什么：重复广播不能重置 SYN；模块身份是 name+category。
- 【确认】IB 头 20 字节：magic `0x11228899`、size、type、reserve、checksum；接收侧只校验 magic 与 size 范围，不校验 reserve/checksum。`core/protocol/.../ib/IbChannel.kt::readHeader/encodeFrame`。为什么：真机 TV 下行所有帧恒为 `reserve=0/checksum=0`（2026-08-18 实测），按公式校验会让 IB 必死。测试 `IbChannelTest.realTvZeroChecksumFramesKeepChannelAlive`。
- 【确认】IB hello：`sid` 必须是可解析的有符号整数，负值原样参与上行 checksum；`ver` 缺失可为空/未知，`parseVer` 把 `"3.29"`→329、`"3.2"`→302、`"3"`→300。`IbChannel.kt::parseHello/parseVer`。为什么：用无符号解析会算错 checksum；未知版本不能猜成 0。
- 【确认】IB 握手顺序固定：HELLO → MODULEINFO（空）→ CHANGETYPE `"[32]"`，之后 READY；握手期 `soTimeout` 完成后复位。`IbChannel.kt::connect`。为什么：RE 02 §2.1 的顺序；残留超时会误杀空闲通道（`connectFailsFastWhenPeerNeverResponds`）。
- 【确认】IB 保活：连接后先睡 10s，之后每 15s 发 `REQ_KEEPALIVE`；保活线程直接 `sendFrame`，不经过 `ib-send` FIFO。`IbChannel.kt::startKeepalive`。为什么：对齐原 App 节奏；代价是可能与批次交错【推测】。
- 【确认】IB 批次白名单只有 MOUSE/JOYSTICK/G_SENSOR/GYRO_SENSOR/CHANGETYPE，1..32 帧、单帧 body ≤4096、整批 ≤65536、发送队列 8；`PROTO_MULTITOUCH(272)` 不在白名单。`IbChannel.kt::writeBatch`。为什么：协议合法集合与有界内存；272 与鼠标左键码同值但语义不同。
- 【确认】IB 批次写到一半被撤销：已写部分 → `close()` 并返回 `Failed(completedFrames,"Revoked")`；零帧 → `NotWritten("Revoked", UNUSABLE)` 且不关闭。`IbChannel.kt::WriteTask.writeFrames`。为什么：半批让 TV 处于未知状态，关闭比继续安全。
- 【确认】`ControlLoop.turn` 不可重入/嵌套，`ControlAccess.requireTurn()` 在回合外直接抛异常；`SystemMonotonicClock` 用 `nanoTime` 并循环等待防早醒；`CloseReport` 是 `Closed | Failed(owner, unsettled)`。`core/coordination/.../ControlLoop.kt`。为什么：所有领域状态单写者；关闭必须报告实际结算而不是“已请求”。

### 3.2 连接与应用核心（core/connection、core/application）

- 【确认】三级租约：Target（选台）→ Channel（单连接）→ Operation（单 writer）；`acquire` 与 `revoke` 在同一把锁内排序，socket I/O 在锁外。`core/connection/.../device/DeviceSelection.kt::TargetLease.acquire/revoke`。为什么：防止“撤销已返回、排队帧又取得许可”的窗口；换台/掉线/业务取消的撤销范围不同。
- 【确认】`selectionId` 单调递增且永不复用；`clear()` 无条件递增，断开后的快照仍携带“下一个”id。`DeviceSelection.kt::clear/currentChange`。为什么：旧 UI/旧重试不可能命中新选台。
- 【确认】物理死亡只撤销 ChannelLease，不撤销 TargetLease；`permitsTarget` 读取 `@Volatile selected` 与租约活性，不加 lifecycleLock。`DeviceSelection.kt::physicalDeath/permitsTarget`。为什么：掉线恢复期间选台仍有效；Cast/遥控等在自己的线程复核许可。
- 【确认】IDC 恢复：已接纳会话掉线 5s 后一次、失败再 15s 一次、最多 2 次；首连失败不自动重试；等待期手动重试保留 ordinal，UNAVAILABLE 手动重试重置。`IdcLane.kt::scheduleReconnect/retry`。为什么：产品政策是“首连不重试、掉线有限恢复”；手动提前不能免费增加次数。
- 【确认】IB 恢复：掉线 1s 后重试，失败后每 5s 继续，无次数上限，直到选台撤销；首连失败不自动重试。`IbLane.kt::schedule`。为什么：IB 是遥控输入关键通道；代价是电视消失后持续尝试。
- 【确认】每个通道最多保留 2 个连接槽，包含正在关闭的连接；槽满只保留一份等待意图，`SlotReleased` 回到控制回合再决定。`IdcLane.kt::startAttempt/closeInBackground`、`IbLane.kt::start`。为什么：防止关闭中的 Socket/线程与新建连接叠加；避免为每次点击堆积意图。
- 【确认】IDC 建连用 `connectMutex` 单飞；IB 没有 mutex，靠槽上限与单次寿命对象。`IdcLane.kt::connect`、`IbLane.kt::connect`。为什么：历史上重叠 IDC 建连泄漏整条会话（H3）；IB 的并发边界不同。
- 【确认】入站全局只有 4 份一次性数据帧额度，跨会话、跨选台共享；每会话另有 64 个元数据事件、模块目录 64、单模块元数据 2048 UTF-16；溢出不是丢弃而是 `session.fault()`（撤销该连接）。`core/connection/.../device/IdcInbound.kt::receive/receiveModule`。为什么：大 payload 必须有硬背压；静默丢弃会让协议状态失步。
- 【确认】命令与模块 payload 对多个订阅者共享同一帧额度，最后一个 `close()` 才释放；关闭后读取抛 `IllegalStateException`。`IdcInbound.kt::publishPacket/publishPayload`、`IdcAccess.kt::CommandObservation/ModuleObservation.Payload`。为什么：消费者忘记 close 会占满额度并让连接被撤销。
- 【确认】订阅总数上限 16（命令 + 模块合计），第 17 个直接 `check` 抛异常；`seal()` 后新订阅返回空句柄且不重放。`IdcInbound.kt::observeCommands/observeModule`。为什么：新增服务时必须算总量。
- 【确认】模块实例身份是 `ModuleRef(session, moduleId, instanceId)`；channel 替换先投递旧实例 Offline 再投递新实例 Online。`IdcInbound.kt::receiveModule`。为什么：模块编号会被 TV 复用，旧排队请求不能写进新实例。
- 【确认】AppStore 输入队列容量 128，用户动作与领域内部事件共享；普通动作满队返回 BUSY，关键结果满队直接 `requestClose("ResultQueueFull")`。`core/application/.../AppStore.kt::offer/offerCritical`。为什么：统一背压；关键结果不能静默丢失。
- 【确认】启动恢复资格是单个一次性布尔值；Choose/Disconnect/Wi-Fi 失效/Forget/一次成功恢复后永久 false；迟到的历史提议仍会被消费但不再选台。`AppStore.kt::isStartupEligible/process`。为什么：磁盘读取不能接管用户已经做出的选择。
- 【确认】`ConnectionUpdate.remember` 每次选台最多一次，由第一个成功接纳的通道决定；只有 IDC 接纳会 enrich name/model/uuid/projectionPort。`DeviceSelection.kt::hasRemembered`、`IdcLane.kt::buildConnectedTarget`。为什么：避免重复保存；代价是 IB 先成功时历史可能只存 IP。
- 【确认】Wi-Fi 失效是否断开取决于已发布快照 `state.value.selection.target`，不是队列中的 Choose；`routeDisconnectSequence` 只在有目标时递增。`AppStore.kt::route`。为什么：队列顺序决定“先选台后失效”与“先失效后选台”的语义。
- 【确认】`requestClose()` 立即 `isAccepting=false`、捕获 `now+5s` 绝对截止、同步撤销 Connection/Screenshot/Apps/History 许可，后续调用返回同一 Deferred。`AppStore.kt::requestClose`。为什么：已出队动作不能越过关闭；所有拥有者共享同一时间基准。
- 【确认】`AppShutdown` 用独立 watchdog dispatcher；截止报告只生成一次并缓存；`report` 与 `settlement` 分离，`completion` 先完成再更新 `closing` StateFlow。`AppShutdown.kt::settle/publish`。为什么：阻塞的 UI 收集者不能拖住 `await()`；迟到成功不能覆盖截止报告。
- 【确认】Connection/Screenshot/Apps 的关闭任务在 `close(deadline)` 返回 Failed 后继续 `awaitStopped()` 并最终返回 Closed；History 返回真实报告。`AppStore.kt::closeTasks`。为什么：只有历史未保存是用户可见的数据损失；代价是资源永不停止时 settlement 永不发布【推测】。
- 【确认】关闭回合清空队列并显式 `discard` Screenshot/Apps 动作，释放图片/模块资源。`AppStore.kt::finishCloseTurn`。为什么：关闭后不能执行动作，动作可能持有外部资源。
- 【确认】`isValidTarget` 只接受 IPv4/IPv6 字面量（可带 `%zone`），拒绝 DNS；字段按 UTF-8 字节限制（name/model/uuid 256、mac 64、ibVer 32、ibSid 256、port 0..65535）。`core/connection/.../TargetValidation.kt::isValidTarget/fitsUtf8`。为什么：LAN 直连不应触发 DNS；协议按字节计。

### 3.3 发现（features/discovery）

- 【确认】mDNS 条目只在 answer 段的 PTR 且 owner 等于本服务时创建；SRV/A/TXT 只向已建条目折叠。`features/discovery/.../Mdns.kt::parse`。为什么：否则打印机 `_ipp`、Chromecast 会变成幽灵设备。测试 `MdnsTest.foreignServicePacketsCreateNoDevice`。
- 【确认】mDNS 只处理 QR=1 的响应、只接受 IPv4 A 记录；PTR 实例名可从上一包继承；authority 段跳过；任何长度越界整包放弃；名字压缩指针有 128 跳上限。`Mdns.kt::parse/readRecords/readName`。为什么：本机会回环自己的查询；mDNS 响应常拆包；恶意压缩环不能卡死扫描线程。
- 【确认】SRV 必须 `owner == instance`、A 必须 `owner == host`；主机名变化且无新 A 时回退到报文源地址；TXT 只消费 `deviceid→mac` 与 `projectionPort`，非法端口显式置 0。`Mdns.kt::withRecordHints/withTextHints/parseTxt`。为什么：防止同报文里别的设备污染 IP；端口不能保留旧值误导。
- 【确认】`MdnsDevice.sourceIp` 与 `ip` 分离，`copy(ip=...)` 不重算 sourceIp。`Mdns.kt::MdnsDevice`、`Discovery.kt::reportMdns`。为什么：去重键是“报文源”，卡片目标是 A 记录地址。
- 【确认】mDNS 只发一次查询、固定听 5s；`soTimeout=500` 轮询中断标志（`Socket.receive` 不响应 interrupt）；绑定到指定地址并按接口加入组播。`Mdns.kt::discoverOnce/pickInterface`。为什么：扫描有时限；取消延迟最多 500ms；多网卡必须从 LAN 接口收发。
- 【确认】子网算术用 Long（`1L shl (32-prefix)`），`/31`、`/32` 不保留网络/广播地址，以本机为中心取窗口，排除自身，最多 254 台。`DiscoveryNetwork.kt::DiscoverySubnet.probeHosts`。为什么：`/0` 的 Int 移位会溢出；大网段不能全扫；RFC 3021。
- 【确认】每台主机在 24 线程池内顺序探测 IDC 13511 与 IB 3988（各 1200ms 超时），不再为每台套内层线程。`Discovery.kt::runSubnetScan/probeHost`。为什么：历史上内层线程最多 48 个且不可取消；现在并发上限与取消语义可控。
- 【确认】正常路径 `pool.shutdown()` 并等待；只有 `awaitTermination` 被 interrupt 才 `shutdownNow()`。`Discovery.kt::runSubnetScan`。为什么：立即 `shutdownNow()` 会丢弃排队任务，`/24` 实际只扫前 ~24 个地址（`e7940d2` 引入、`70785f2` 修复）。
- 【确认】`epoch`/`scanId` 世代守卫所有回调与 `resolve`；旧 worker 晚回结果不写新状态。`Discovery.kt::active/resolve/reportProbe`。为什么：`Thread.interrupt()` 不能强杀阻塞 socket。
- 【确认】单槽 `pending` + join 线程：旧 worker 未退出时不并行开第二组；快速连点只保留最后一次。`Discovery.kt::start/finish`。为什么：避免线程/池翻倍与状态互相覆盖。
- 【确认】`start()` 清空候选，`stop()` 保留候选；进入 Wi-Fi 或 `isWifiInvalidated` 时递增 epoch、清空、取消扫描，但不自动重启。`Discovery.kt::start/stop/updateNetwork`。为什么：重扫要全新列表；停止后卡片仍可点；换网后旧结果无意义。
- 【确认】候选合并：直接探测为底，mDNS hint 只补空字段与 `projectionPort`；`source=="scan"` 不被 `ib-scan` 覆盖；上限 256。`Discovery.kt::publishCandidates/combine/reportProbe`。为什么：IDC 信息更权威，mDNS 提供端口提示，来源影响 UI 提示。
- 【确认】`WifiDiscoveryRoutes` 用 LinkedHashMap 的插入顺序当“新旧顺序”；`ssid==null` 不覆盖已知值；current SSID 未知时永不按 SSID 失效；`lost` 选最后一个剩余链路并强制失效。`WifiDiscoveryRoutes.kt::capabilities/lost`。为什么：Android 回调可能延迟到 onLost 才到；`<unknown ssid>` 不能当真实值。
- 【确认】子网/IP 前缀变化本身不触发失效；只有 SSID 变化或链路丢失/首次进入 Wi-Fi 会清空候选。`WifiDiscoveryRoutes.kt::linkProperties`、`Discovery.kt::updateNetwork`。为什么：DHCP 换前缀时旧扫描会继续用旧子网，这是一个待决策的缺口【推测】。
- 【确认】Android S+ 用 `FLAG_INCLUDE_LOCATION_INFO` 才能从 `NetworkCapabilities.transportInfo` 读 SSID；API < 26 手动补 LinkProperties；`legacySsid()` 捕获 SecurityException；`<unknown ssid>`/空白被过滤。`clients/shared/.../androidMain/.../PlatformDiscovery.kt`。为什么：不同 Android 版本的 Wi-Fi API 行为不同。
- 【确认】`MainActivity` 在 `onCreate` 获取 `MulticastLock("tvlink-mdns")`、`onDestroy` 释放。`clients/android/.../MainActivity.kt`。为什么：许多 Wi-Fi 驱动默认过滤组播，不持锁收不到 mDNS。注意：有子代理报告曾误称未获取，已核对源码更正。
- 【推测】应用没有在启动时请求定位权限，`WifiInfo.ssid` 可能始终不可读；S+ 分支对 `getSSID()` 的 `SecurityException` 没有 try/catch，存在从 `onCapabilitiesChanged` 逸出的风险。依据：`clients/android/.../AndroidManifest.xml`、`PlatformDiscovery.kt`。
- 【确认】Desktop 没有网络观察者，`localLanAddress()` 配 `/24`；`localLanAddress` 优先接口名以 `wlan` 开头，否则第一个 site-local IPv4。`clients/shared/.../desktopMain/.../PlatformDiscovery.kt`、`features/discovery/.../LanAddress.kt`。为什么：Windows 的 Wi-Fi 接口通常不叫 `wlan*`，多网卡时可能选到 VPN/虚拟网卡【推测】。

### 3.4 遥控（features/remote + shared UI）

- 【确认】五种 `RemoteMode` 只映射到三种 IB 模式值：KEYPAD/TOUCHPAD/WHEEL → `CHANGETYPE_DEFAULT=32`，JOYSTICK → 1，MOTION → `CHANGETYPE_MOTIONPAD=0`。`features/remote/.../RcController.kt::RemoteMode.ibMode`。为什么：固件只认识三种输入类型，触控板/方向盘是 DEFAULT 下的鼠标语义。
- 【确认】IB 握手本身已发 `CHANGETYPE [32]`；重连后若 `desiredMode.ibMode == DEFAULT`，`RcController.reconcile` 直接标记 ready，不再发模式帧；非 DEFAULT 意图会重新应用。`RcController.kt::reconcile`、`IbChannel.kt::connect`。为什么：避免无意义帧，同时保证 TV 被握手重置后恢复用户模式。
- 【确认】`desiredMode`（意图）与 `state.mode`（已发布）分离：确定未写出但链路健康时回退意图；会话真的丢失时保留意图等重连。`RcController.kt::desiredMode/settleTransition`。为什么：区分“TV 没收到”与“链路死了”。
- 【确认】换台重置模式为 KEYPAD 并清空输入状态。`RcController.kt::reconcile`。为什么：模式是每台设备/每次选台的 UI 状态。
- 【确认】`modeEpoch` 是手势代际：IB 会话变化、模式过渡开始、无 IB 本地切换、`finishInput` 无排空分支、回前台都会递增；`valid(input)` 与 `pointerInput(input)` 都以它隔离旧手势。`RcController.kt::modeEpoch/valid`、`RemoteScreen.kt`。为什么：旧拖动回调不能落到新连接/新模式。
- 【确认】`currentApp` 用单调 sequence 过滤重复/乱序，IB 会话变化时重置为 0 并重新订阅；`IbLane.observeCurrentApp` 对新订阅者立即重放最后一个值。`RcController.kt::observeApp`。为什么：既不重复提示，也不丢重连后的第一帧。
- 【确认】点击路由：IB 可用条件是 `isIbReady && (!key.needIb313 || version >= 313)`；否则 `androidVal != 0` 且有 IDC 会话时回退 IDC click，否则 UNAVAILABLE。`RcController.kt::keyClick`、`core/protocol/.../ib/IbData.kt::RcKey`。为什么：旧 IB 对 OK/BACK/MENU/HOME/POWER/VOL± 不兼容；手柄键没有 Android 码只能走 IB。
- 【确认】IDC 回退只发 `OpCmdKey(androidVal, 0)`（click），不发 down/up，3 秒超时，`finally` 撤销 writer。`RcController.kt::submitIdcClick`。为什么：原 App 也只发 click；IDC 没有长按组合语义。
- 【确认】一次点击必须 down+up 同批（独立点击 `writeBatch(listOf(down,up))`，有连续流时作为 `Pending.Edge` 排在流里）。`RcController.kt::keyCommand/submitClick`、`InputSession.kt::click`。为什么：只写出一半会让 TV 停在按住状态。
- 【确认】IB writer 总预算 8，点击、连续流、模式帧共享；快速连点最多 8 个在途，之后 BUSY。`RcController.kt::clicksInFlight`、`IbLane.kt::writer`。为什么：Connection 的预算覆盖 FIFO、等待、在途与撤销后未结算的工作。
- 【确认】模式切换是串行过渡：先封口旧流、排空、必要回中（摇杆非中立时必须写 neutral），最后才发 CHANGETYPE；统一 3 秒预算。`RcController.kt::startTransition/sealInput/writeRequiredNeutral/continueTransition`。为什么：否则 TV 会在错误模式或非中立轴值上收到输入。
- 【确认】必要回中失败时宁可丢弃这条 IB：`failRequiredNeutral` 调用 `ib.reportInputLoss(session)` 并报 UNCONFIRMED。`RcController.kt::writeRequiredNeutral/failRequiredNeutral`。为什么：不能让电视停在非中立轴值。
- 【确认】`InputSession` 四类节流：POINTER/GAMEPAD 40ms、ACCEL/GYRO 50ms；节流从写入完成时刻起算。`InputSession.kt::Kind/nextSampleTime`。为什么：慢写入之后仍要保证间隔。
- 【确认】连续采样按类别合并：Pointer 用 `Math.addExact` 累加 dx/dy（溢出返回 INVALID_INPUT），Gamepad/Motion 直接替换最新值；边沿封段。`InputSession.kt::submit/merge/Pending.Edge`。为什么：相对位移不能丢总量；摇杆/体感只需最新快照；点击不能被挪进采样段。
- 【确认】`CAPACITY=64` 统计“段+边沿”，不是采样数；队尾是 Samples 时即使已满仍可合并。`InputSession.kt::submit/edge`。为什么：合并不增长内存；有界队列保护慢链路。
- 【确认】`QUEUE_FULL` 的采样帧丢帧但推进节流；点击只记 NOT_SENT；松手且轴非中立时走失败/回中路径。`InputSession.kt::handleNotWritten`。为什么：重试同一采样只会忙等；丢失回中会让 TV 停在非中立值。
- 【确认】`hasNonNeutralAxes` 只反映“最后一次成功写出的手柄帧”，不是 UI 当前值。`InputSession.kt::write/gamepadWrite/InputSettlement`。为什么：`RcController` 需要知道 TV 实际收到什么。
- 【确认】手柄轴映射：0=leftX、1=leftY、2=rightX、5=rightY；中心 128；`|v|<0.05` 死区；`round((v+1)*255/2)`。`InputSession.kt::GamepadAxes.toFrame/toWireAxis`。为什么：对齐原 App 的 `[-100,100]→[0,255]`、中点 128、死区 5。
- 【确认】体感定点化：加速度 `[x*2000, y*(-2000), z*1000]`（type 257）、陀螺仪 ×`286.47888`（type 260）；代码假设竖屏，没有横屏 x/y 交换。`InputSession.kt::motion`。为什么：对齐原 App；横屏方向会错【推测】。
- 【确认】`RcController.destroy` 只 abort 流、取消 scope，不做回中；`ImeController.destroy` 不发 `ImeAction`。`RcController.kt::destroy`、`ImeController.kt::destroy`。为什么：关闭要快；代价是 TV 可能保持非中立轴值/输入框【推测】。
- 【确认】IME：全局只有一个输入槽，新 `StartInput` 先清旧（撤销 writer、清文本、取消 worker）；长度（字符与 UTF-8 字节都 ≤16384）校验在申请 writer 之前；每次 `change` 只保留最新全量文本；`finish` 先关弹窗，文本帧优先于 `ImeAction(-1)`。`ImeController.kt::openInput/fitsInput/change/drain/finish`。为什么：IDC writer 是稀缺预算；协议本来就是全量文本；电视要先收到最终文本再收到完成。
- 【确认】IME 写失败没有用户提示；弹窗只在 `RemoteScreen` 渲染，其他 tab 收不到提示。`ImeController.kt::drain`、`RemoteScreen.kt`。为什么：当前 IME 没有接入失败提示通道；【推测】用户可能以为已完成。
- 【确认】无 IB 时只有 KEYPAD/TOUCHPAD 能本地切换；JOYSTICK/WHEEL/MOTION 返回 UNAVAILABLE 并保留原模式。`RcController.kt::setMode`。为什么：方向盘/手柄/体感依赖 IB 连续流。
- 【确认】Android 震动刻意绕开 `LocalHapticFeedback`：API 31+ `VibratorManager`、29+ `EFFECT_CLICK`、26+ `oneShot(40ms)`、更旧 `vibrate(40)`。`Platform.android.kt::keyVibrate`。为什么：系统“触摸反馈”开关会静默吞掉 Compose 触感反馈（2026-08-18 真机回归）。

### 3.5 投屏与媒体（features/cast + 平台选媒）

- 【确认】控制通道是独立 TCP（默认 13520，兜底依次 13520/13521；`ddhParams["mediaprojection"].projectionport` 优先）。`features/cast/.../CastFeature.kt::CAST_FALLBACK_PORTS/tryConnectCandidates`、`CastController.kt::DEFAULT_PORT`、`core/connection/.../IdcLane.kt::buildConnectedTarget`。为什么：实测固件 13520 关闭、13521 开放；mDNS 端口只是提示。
- 【确认】`/rate?value=<N>` 必须是整数；传小数会让 TV 固件挂死连接。`CastController.kt::rate`、`docs/re/04` §4。为什么：Kotlin `Float.toString()` 会带小数点；UI 只给 1/2/3。
- 【确认】部分固件不推 `POST /event`，播放后每秒轮询 `GET /playback-info`；`/event` 的 rate 固定为 0，`volume<0`/`rate<=0` 保留旧值。`CastController.kt::startPolling/handleEvent`。为什么：只等事件会永远不更新进度。
- 【确认】控制响应解析严格要求 `Content-Length`：同值多行必须一致、纯数字、Int 范围；短正文 EOF 关通道；超长正文保留前 64 KiB 后关闭；读线程用 ISO-8859-1 保证字符数=字节数。`CastController.kt::readContentLength/readBody/readMessage/startReader`。为什么：长度错了后续所有响应都会错位；截断 JSON 可能解析出错误数值。
- 【确认】请求先 `respQueue.clear()` 并置 `isWaitingResp=true`，再写请求；读线程只在等待时放入容量 1 的队列。`CastController.kt::requestRaw/handleResponse`。为什么：读线程可能比写线程先看到响应，先写后武装会丢应答（H2）。
- 【确认】10 秒无响应或 IO 异常立即 `disconnect()` 判死；`disconnect()` 向等待者投递空响应。`CastController.kt::requestRaw/disconnect`。为什么：半开通道保持 CONNECTED 会让后续每个请求都失败。
- 【确认】`/setmedia` 结果分四类：`onWriteStarted` 前失败 NOT_SENT、写出无响应 UNKNOWN、200 ACCEPTED、100..599 REJECTED、其他 UNKNOWN。`CastController.kt::setMediaResult`。为什么：区分“确定没发”和“可能已到 TV”，后者不能自动重放。
- 【确认】内嵌 HTTP 服务从 8192 起最多试 100 个端口；注册表只服务已注册 id；客户端 IP 必须精确等于 `allowedClientIp`；id 是 `type-UUID`。`MediaHttpServer.kt::start/serve/register`、`CastFeature.kt::prepareMediaServer`。为什么：TV 回拉无需认证，靠不可猜 id + 来源 IP 收敛暴露面。
- 【确认】Range：单区间、大小写敏感 `bytes=`；后缀区间 `from=max(0,total-N)`；结束值截断；`from>to`/`from>=total`/`bytes=-0` → 416 + `Content-Range: bytes */total`。`MediaHttpServer.kt::readRange/resolveRange/serveEntry`。为什么：畸形 Range 不能写出负 Content-Length（RFC 7233）。
- 【确认】HTTP 方法被忽略、路径不去 query、未注册/被拒路径直接关连接（无 404/403）、无 keep-alive、无写超时。`MediaHttpServer.kt::serve`。为什么：TV 当前只用 GET；但 HEAD/query 会破坏语义【推测】。
- 【确认】每个监听器 4 个工作线程 + 4 个排队位，跨代际全局 8 个客户端信号量，超出的连接直接关闭；最多 2 个退出中的监听器。`MediaHttpServer.kt::Listener/admit/start`。为什么：有界资源；旧线程池未终止时新监听器会启动失败。
- 【确认】正文优先 `FileChannel.transferTo`，异常时回退 256 KiB 缓冲；回退假设异常时未写出任何字节。`MediaHttpServer.kt::tryZeroCopy/bufferCopy`。为什么：大文件性能；但 `transferTo` 部分写出后抛异常会重复字节【推测】。
- 【确认】媒体用读者租约引用计数：`close()` 后文件要等最后一个读者释放才删除；封面随主媒体关闭；删除失败是粘性标志，后续选媒一直拒绝，关闭报告 Failed。`PreparedCastMedia.kt::acquire/releaseReader/close`、`CastPicker.kt::recordCacheReleaseFailure`。为什么：TV 可能长时间读大文件；退休不能直接删。
- 【确认】CastFeature 最多保留 2 份未完全释放的内容包；`uncertain`（TV 未确认 setmedia）会一直占容量直到退出投屏。`CastFeature.kt::hasContentCapacityLocked/settle`。为什么：每份媒体可能是 1 GiB 缓存 + TV 正在读的 socket；未确认媒体自动重放可能重复开始。
- 【确认】替换媒体先断旧控制通道再建新；连接单飞 + 世代校验；媒体服务只在控制 TCP 建好后启动；同选台重连复用媒体服务。`CastFeature.kt::buildAndInstall/prepareMediaServer/connectMutex/generation`。为什么：双控制会话会让 TV 归属错乱（2026-07-25 真机）；避免白占端口。
- 【确认】`stop` 独立于普通控制门：在 `mediaLock` 内退休全部媒体、递增代际，再发 `/stop`；`activating` 期间直接断通道。`CastFeature.kt::stop`。为什么：等待 TV 回包时用户仍要能退出；在途 setmedia 可能覆盖 stop。
- 【确认】Android 选媒用 SAF `GetContent`，复制到 `cacheDir/cast/cast-*.cache`（主媒体 1 GiB、封面 16 MiB），音频封面来自 `MediaMetadataRetriever.embeddedPicture`；Desktop 直接引用原文件。`clients/shared/.../PlatformPicker.android.kt`、`PlatformPicker.desktop.kt`、`PreparedCastMedia.kt::copyToCache`。为什么：SAF 授权是临时的；桌面不复制减少 IO。
- 【确认】缓存文件没有索引/TTL/启动清理；进程死亡后可能残留。`PreparedCastMedia.kt::copyToCache`。为什么：重设计需要显式清理策略。
- 【确认】MIME 由标题扩展名决定，表缺 `ts`/`webm`/`ogg`/`m4v` 等；显示名没有扩展名时退化为 `application/octet-stream`。`MediaHttpServer.kt::mimeOf`。为什么：TV 可能按 Content-Type 选解码器【推测】。

### 3.6 IDC 业务与配网（features/idc-business、features/provisioning）

- 【确认】SysProp 只读：`SysPropReq` 默认 `isGetProp=true`，服务没有写入入口；一次一个在途请求，5 秒总预算；`cmdReqID` 跨会话单调递增，应答按 session + cmdReqId 匹配，不核对 `prop_key`。`features/idc-business/.../SysPropService.kt::getProp/execute/observe`。为什么：id 复用会串台；不核对 key 意味着 TV 回错 key 时界面仍按请求 key 标值。
- 【确认】SysProp 属性键必须非空白、字符与 UTF-8 字节都 ≤1024、不含 NUL；`finally` 撤销 writer；迟到结果只有仍是当前请求才更新。`SysPropService.kt::isValid/execute`。为什么：线上是长度前缀字符串；旧连接应答不能污染新会话。
- 【确认】ASR 模块名是字面量 `com.yunos.tv.asr:etao`，按 name 精确订阅（冒号不拆 category）。`AsrTextService.kt::MODULE_NAME`。为什么：裸 `com.yunos.tv.asr` 查不到模块，包会被静默丢弃。
- 【确认】ASR 发送完整会话帧：`record_start` → 150ms → `asr_streaming(question)` → 150ms → `record_stop`，5 秒总预算；`finish` 是字符串 `"true"`、`result_code=0`、`device="TVLink"`。`AsrTextService.kt::execute/streamingJson/simpleJson`。为什么：2026-07-25 真机证明只发 finish 会执行但“聆听中”卡片卡死；完整帧即开即收。
- 【确认】ASR 文本校验是字符与原始 UTF-8 字节都 ≤16384，但 `jsonEscape` 会把控制字符扩展成 6 字节 `\uXXXX`，最终 payload 受 `IdcVConn.send` 的 65536 上限约束。`AsrTextService.kt::isValidText`、`IdcPackets.kt::jsonEscape`、`IdcVConn.kt::send`。为什么：16384 个 NUL 能通过校验却生成约 98KB JSON，最终被传输层拒绝。
- 【确认】ASR 超时可能发生在 `record_start`/`asr_streaming` 之后、`record_stop` 之前；执行路径没有补发 stop。`AsrTextService.kt::execute`。为什么：无 stop 的会话会让电视卡片卡住（RE 03 记录需要 ESC/IB 兜底）。
- 【确认】ASR 模块的所有下行 payload 都立即 `close()` 丢弃（包括 `asr_language`/`asr_mode`）。`AsrTextService.kt::observe`。为什么：必须释放 IDC 帧；但也不会显示电视拒绝原因。
- 【确认】DongleSetting 同时订阅裸模块名和 `immersive` category 两种键；业务 JSON 带 `category:"immersive"`、`messageType`、`requestId`，没有 RPM 的外层二进制头。`DongleSettingService.kt::plainSubscription/namedSubscription/send`。为什么：模块广播的 `m_name` 可能是裸名或含 category 的 JSON；单订阅会漏。
- 【确认】分辨率用 `SysInfo.resolutions` 下标作为设备侧 id，发送前再按当前列表范围校验。`DongleSettingService.kt::adjustResolution`。为什么：反编译基准中下标就是 id。
- 【确认】重启/恢复出厂/重连是两段式：`ask` 生成绑定当前 `ModuleRef` 的 30 秒令牌，`confirm` 再次核对截止并消费；模块切换清空令牌。`DongleSettingService.kt::DongleConfirmation/ask/confirm`。为什么：破坏性命令需要二次确认；避免同一确认重复执行。
- 【确认】自动 `getSysInfo` 与手动命令共用一个在途槽；模块上线自动取一次，失败不重试；`SysInfo` 应答不校验 requestId/category，任何 SysInfo 都会覆盖。`DongleSettingService.kt::changeModule/requestInfo/parseResponse`。为什么：当前实现简单；代价是迟到旧应答可能覆盖新值。
- 【确认】BLE 凭据按 18 字节分片、固定顺序 PASSWORD→SSID→SECURITY，按 UTF-8 字节切分（可能拆多字节字符）；空字段仍产生一个长度 0 分片；security 是十进制 `"$security;$hotelMode"`，UI 固定 `2;0`。`features/provisioning/.../Provisioning.kt::encode/addFragments`、`DongleBlePairer.kt::pair`。为什么：18 是 MTU23-5；设备按特征重组；空密码也要保持字段顺序。
- 【确认】凭据总字节（SSID+password+`"security;hotel"`）≤4096；没有 Wi-Fi 语义校验（SSID 32 字节、WPA 8..63 等）。`Provisioning.kt::encode`。为什么：这是协议缓冲上限，不是 Wi-Fi 规则。
- 【确认】`hasSubmitted` 在 Android 原生写被接纳时立即 true；之后断线/写失败只报 UNCONFIRMED，不再换链路续写；之前失败最多重试 3 次（初次+3=4 个 Link）。`Provisioning.kt::writeNext/dropped/missingResult`。为什么：避免同一组凭据被重复/错位写入。
- 【确认】超时：CONNECT 10s、DISCOVER 10s、SUBSCRIBE 5s、WRITE 5s、RESULT 15s、总操作 120s；CONNECT/DISCOVER 超时可重试，订阅后/已提交则终结。`Provisioning.kt::Step/waitFor`。为什么：每步有界，总预算防叠加。
- 【确认】最终结果只信任“最后一个分片写确认之后”的通知；更早的 result 被忽略，最终片段在途时先到的 result 暂存。`Provisioning.kt::result/written`。为什么：通知与写确认顺序不保证。
- 【确认】清理失败会 `CLEANUP_FAILED` 并封死后续配网（`pair` 返回 CLOSED）。`Provisioning.kt::retire/finish`。为什么：GATT 资源可能仍被原生层占用，不能安全开新链路。
- 【确认】`Provisioning` 自身无锁，依赖单一串行 owner；Android 侧把所有 GATT 回调 `handler.post` 到主线程，并检查 `gatt === source`。`Provisioning.kt` 类注释、`AndroidProvisioningLink.kt::post`。为什么：状态机大量 check-then-act。
- 【确认】Android GATT：API 33+ 用显式字节重载并检查 `BluetoothStatusCodes.SUCCESS`，旧版设置 `characteristic.value`；同时覆写新旧 `onCharacteristicChanged`；连接成功后延迟 500ms 再 `discoverServices()`；不请求 MTU；只对 aa23 写 CCC 并只接受 aa23 的结果通知；成功判据是通知字节严格等于 `"success"`。`AndroidProvisioningLink.kt`。为什么：对齐反编译基准与不同 Android 版本的回调差异。
- 【确认】扫描过滤：名称以 `MagicCast` 开头或广播含 `0xb81d`；40 秒截止、最多 32 个候选；用 Candidate 对象身份而不是地址判断过期选择。`DongleBlePairer.kt::recordCandidate/pair`。为什么：兼容两种识别方式；地址会复用。
- 【确认】权限矩阵：S+ 请求 `BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT`、`ACCESS_FINE_LOCATION`；更早只请求 `ACCESS_FINE_LOCATION`；权限只在进入页面时请求一次，被拒绝后没有再次请求/解释/设置入口。`DongleBlePairer.kt::requiredPermissions`、`DongleScreen.android.kt`。为什么：SSID 读取需要定位；BLE 扫描本身不需要。S+ 只请求 FINE 不请求 COARSE 在 Android 12+ 可能被系统忽略【推测】。

### 3.7 应用、历史、截屏与持久化（features/apps/history/screenshot + 平台存储）

- 【确认】Apps 的 RPM 流程：`CmdLaunchSth(launch_type=1, action=yunos.appstore.startprocessservice)` 唤醒 → 等 `ModuleAvailability` → 发 SYSTEM_REQUEST(40) → 收到 SYSTEM_RESPONSE(41) 才 ready → 发 LIST_REQUEST(4)。`features/apps/.../Apps.kt::sendListStep/advanceList`、`RpmCodec.kt`。为什么：唤醒不等于模块就绪；顺序错了会被当成模块缺失。
- 【确认】列表请求的 `requestId` 跨页保持不变；页必须匹配「模块引用 + TV 回显的 requestId」；`isFinished`/`isInterrupt` 是单调终结事实。`Apps.kt::startRefresh/acceptPage`。为什么：TV 以 requestId 关联持续回页；乱序/重复页不能撤销终结。
- 【确认】一个非法应用项会让整页无效（`mapNotNull` 内的非局部返回），而不是跳过该项；帧级解码失败则忽略该帧，最终由 10 秒 deadline 报 TIMEOUT。`RpmCodec.kt::apps`、`Apps.kt::receive`。为什么：没有 requestId 的坏帧无法安全归因；页级字段错误必须终结该读取。
- 【确认】合并后应用上限 1024；响应体 10..262144 字节；包名/显示名 ≤256 UTF-16、版本名 ≤128；`apps` 兼容数组/单对象/缺失。`Apps.kt::acceptPage`、`RpmCodec.kt::decode/apps`。为什么：防止异常 TV 造成无界内存。
- 【确认】安装结果码：Install `result=2` 是“下载已开始”，`0` 是 ACKNOWLEDGED，其他 REJECTED；Open/Uninstall `0` 才是 CONFIRMED。`Apps.kt::operationStage`。为什么：`2` 不代表安装完成。
- 【确认】安装状态推送 requestId 为 0，不关联任何操作；相同内容的通知不能去重（没有事件 ID）。`Apps.kt::observeInstallation`。为什么：内容相同不代表事件相同。
- 【确认】最多 8 个副作用槽；取消/超时只撤销 writer，槽位要等真实写结算才释放；列表超时后真实写仍占槽；超时会 `idc.suspectUnresponsive(session)`。`features/apps/.../AppsResources.kt`、`Apps.kt::deadline`。为什么：协程取消不等于原生写停止；半开连接需要探活。
- 【确认】卸载确认令牌 30 秒、一次性、绑定目标与模块；确认时先 dismiss 再检查截止。`Apps.kt::askUninstall/confirmUninstall`。为什么：过期令牌不能被重复使用。
- 【确认】History 是唯一业务持久化：Java `Properties` 文本、`schema=1`、字段 `ip/name/model/uuid/mac/projectionPort`、总长 ≤8192 字节；不保存 `ibVer/ibSid`。`features/history-api/.../HistoryStorage.kt::TargetRecordCodec`。为什么：只记忆端点线索，能力每次握手重新获取。
- 【确认】History 只读一次；读前/读中已有新 `Remember` 则旧磁盘结果被丢弃；恢复提议是一次性引用身份令牌。`features/history/.../History.kt::loadOnce/finished/confirmRestore`。为什么：用户意图优先于磁盘快照。
- 【确认】写入严格串行，待写只保留最新；2 秒预算从开始算，超时后原生 I/O 仍占槽；关闭时从私有状态捕获最新记录做尾写，未保存返回 `Failed("HistoryPersistence",1)`。`History.kt::start/timedOut/closing/close`。为什么：不能伪造保存成功；也不能用 UI 值代替权威状态。
- 【确认】新文件存在即权威：即使它是 Forget 写的空记录，也不会再回退旧 `device-history` 键；旧键保留，回退旧版本仍可能看到旧值。`clients/shared/.../platform/HistoryStorage.kt::loadLegacyHistory`、`AndroidHistoryStorage.kt`、`DesktopHistoryStorage.kt`。为什么：避免旧值覆盖用户显式 Forget。
- 【确认】Android 用 `AtomicFile` + `fd.sync()` + 提交后回读比对；Desktop 用同目录临时文件 + `fd.sync()` + `ATOMIC_MOVE`，不支持原子移动就 FAILED。`AndroidHistoryStorage.kt::replace`、`DesktopHistoryStorage.kt::replace`。为什么：不能把半写文件当成功。
- 【确认】截屏版本门用当前 IDC 会话的 `rcsVersion >= 2100200800`；null 为 UNKNOWN（允许尝试），低于门限为 UNSUPPORTED。`features/screenshot/.../Screenshot.kt::availability/reconcileContext`。为什么：该值来自 IDC LoginResp，不能用 IB/Android 版本代替。
- 【确认】截图请求 ID 在会话内单调递增、不复用；Burst 先预留完整范围；匹配键是「具体 session + TV 回显的 cmdReqID」；应答可以先于 Written 到达；重复应答不重复计数。`Screenshot.kt::start/receive`。为什么：截图应答没有别的请求身份。
- 【确认】Burst 固定 5 帧、300ms 间隔，按“上一帧写结算后”调度；单帧 10s、Burst 20s 固定 deadline；摘要四类互斥（received/notWritten/unavailable/unconfirmed）。`Screenshot.kt::start/written/finish`。为什么：单 writer 不能并发；慢写不能延长总预算。
- 【确认】图片预算 8 MiB 同时计原始待解码与缓存；最多 2 个 `ImageRead`、每个最多一个打开的流；最多 2 组未真正停止的截取 worker；原始字节 `copyOf()` 后再解码。`Screenshot.kt::retainRaw/retain/acquireImage/captureGroups`。为什么：解码前后都可能占内存；取消不等于 native 解码停止。
- 【确认】解码在模块 dispatcher（默认 IO）执行，不在控制回合；超时后 `idc.suspectUnresponsive(session)`。`Screenshot.kt::receive/decoded/deadline`。为什么：平台解码可能阻塞；半开连接需要探活。
- 【确认】保存与捕获独立，保存固定指定 `ImageRef`；保存超时只把 UI 标记 Unconfirmed，原生槽要等 worker 真正结束。`Screenshot.kt::save/close`。为什么：用户点的是屏幕上的那张图；取消协程不等于写文件停止。
- 【确认】Android `isDecodable` 限制 4,194,304 像素；Desktop 只要求宽高 >0。`PlatformImage.android.kt`、`PlatformImage.desktop.kt`。为什么：两端资源风险不一致；【推测】桌面可能 OOM。
- 【确认】Android 截图保存到 `MediaStore` 的 `Pictures/TVLink`，`RELATIVE_PATH` 是 API 29+ 列；Manifest 没有 `WRITE_EXTERNAL_STORAGE`。`PlatformImage.android.kt::AndroidScreenshotImages.save`。为什么：【推测】API 23–28 上保存可能因权限失败（minSdk 23）。

### 3.8 共享 UI 与双端宿主（clients/shared、clients/android、clients/desktop）

- 【确认】Android Activity 声明 `configChanges="orientation|screenSize|keyboardHidden"` 并配合 ViewModel，旋转不重建连接；没有 `SavedStateHandle`/`rememberSaveable`，进程死亡后只靠历史恢复。`clients/android/.../AndroidManifest.xml`、`MainActivity.kt`。为什么：遥控/投屏不能因旋转断连；进程死亡无法保存全部状态。
- 【确认】返回键白名单：仅在 Main 且（有 moreSub 或 tab ≠ REMOTE）时拦截；DevicePicker 与遥控根交给系统退出。桌面 `BackHandler` 是空实现。`clients/shared/.../ui/App.kt::canBack`、`Platform.android.kt`、`Platform.desktop.kt`。为什么：避免误拦截用户退出。
- 【确认】`AppViewModel.onPause` 只 `rc.setForeground(false)`；发现、投屏 HTTP 服务、体感传感器不在暂停时停止。`AppViewModel.kt::onPause`、`RemoteScreen.kt::MotionPanel`。为什么：后台仍可能保持 Socket/供片/读传感器。
- 【确认】桌面手工创建 `ViewModelStore` 并在组合销毁时 `clear()`，以触发 `onCleared()`；关窗只置位，等待 `requestClose().await()` 后才 `exitApplication()`。`clients/desktop/.../Main.kt::main`。为什么：桌面没有 Activity 的 ViewModelStore；关闭要等报告。
- 【确认】桌面便携包是 shadow fat jar + `TVLink.bat`，不含 JRE，启动器优先 `%JAVA_HOME%`；排除 `META-INF/*.SF/DSA/RSA` 避免 manifest 签名异常。`clients/desktop/build.gradle.kts`。为什么：分发形态与用户运行前提。
- 【确认】提示 `AppNotice` 用单调 id；`LaunchedEffect(currentNotice?.id)` 在 Snackbar 上挂起，新提示取消旧提示，因此“最新优先”。`AppViewModel.kt::AppNotice/showNotice/dismissNotice`、`App.kt`。为什么：相同文本的第二次提示不能被第一次的延迟关闭吞掉；代价是中间消息可能看不到。
- 【确认】截图预览用 `produceState` 在 IO 读字节，但 `ByteArrayImage` 的解码仍在组合阶段（主线程）。`ScreenshotScreen.kt::ScreenshotPreview`、`PlatformImage.*.kt::ByteArrayImage`。为什么：大图会掉帧【推测】。
- 【确认】投屏进度条乐观更新：拖动显示 override；松手后 2.5s 内每 200ms 比较轮询位置（±3s 容差），到位交还轮询，否则回退。`CastScreen.kt::SeekBar`。为什么：轮询周期 1s + TV seek 关键帧吸附。
- 【确认】`key(visit)`/`key(selectionId)`/`remember(selectionId)` 用于把“会话身份”编码进 Compose 状态，换目标/换访问即丢弃旧状态。`MainShell.kt`、`RemoteScreen.kt`、`AppsScreen.kt`。为什么：旧确认框/旧输入不能作用到新目标。
- 【确认】品牌脉冲动画在未搜索时也常驻运行 `rememberInfiniteTransition`。`DevicePickerScreen.kt::BrandMark`。为什么：小的性能浪费【推测】。
- 【确认】Android `allowBackup="false"`；没有 cleartext/networkSecurityConfig；targetSdk 36。`clients/android/.../AndroidManifest.xml`、`clients/android/build.gradle.kts`。为什么：历史/偏好不进入系统备份；原始 Socket 与入站 HTTP 不受明文策略影响，未来客户端 HTTP 会受影响【推测】。

### 3.9 设备、固件与逆向知识（docs/re、docs/history）

- 【确认】TVLink 只支持 IDC `ver=0` 明文；强制 `ver=1` 加密的固件不支持，原 App 的 seed 封装依赖闭源 native。`docs/architecture/connection.md`「当前连接切片与迁移范围」、`IdcConnection.kt::awaitLogin`、`docs/re/01` §5。为什么：遇到加密固件需要重做密钥派生，不是改开关。
- 【确认】13510 正式控制口、13511 探测口的分工是从原 App 用法推断；TV 端是否两端口都接受正式连接未确认。`docs/re/01` §2/§5。为什么：发现失败不能断定设备不在线。
- 【确认】登录身份是自报字符串，电视端没有证据校验；模块是否存在取决于固件。`docs/re/05`「LAN 鉴权」、`docs/history` 07-22。为什么：不要指望改客户端名解锁模块。
- 【确认】`LoginResp.udpPort` 在原 App 与 TVLink 都没有业务消费方。`IdcConnection.kt::applyLoginResp`、`docs/re/01` §3/§5。为什么：不要为这个字段编造 UDP 业务。
- 【确认】投屏端口的权威来源是 IDC LoginResp 的 ddh `mediaprojection.projectionport`；mDNS TXT 只是提示；原 App 默认 13520，实测某 TV 13520 关闭/13521 开放。`docs/re/01`、`docs/re/04`「端口校准」、`IdcLane.kt::buildConnectedTarget`。为什么：写死端口会在部分固件上完全投不了。
- 【确认】IB 下行帧恒为 `reserve=0/checksum=0`；IB `sid` 有符号；hello JSON 带空格、`cur_app` 以 `\0` 结尾。`docs/re/02` §2.2、`IbChannel.kt::parseHello`。为什么：接收侧校验 checksum 会让 IB 必死；字节级解析必须容忍这些怪癖。
- 【确认】IB 版本 < 3.13 时 OK/BACK/MENU/HOME/POWER/VOL± 回退 IDC，手柄键不回退；IDC `OpCmd_Key` 回退 07-15 未命中、07-20 复测 VOL_UP 有效。`docs/re/02` §1/§3/§5、`IbData.kt::needIb313`。为什么：不能凭一次未命中断言回退不可用。
- 【确认】原 App 的 mDNS 只用来拿 IP+MAC，随后对 13511 做 IDC 探测；完整设备信息仍由 IDC 获取。`docs/re/01` §1。为什么：mDNS 不是设备信息权威来源。
- 【确认】某型号 TV 不监听 13511，但 IB 3988 仍开放，可作为兜底发现。`Discovery.kt::probeHost` 注释。为什么：同时探 IB 是必要的，不是冗余。
- 【确认】截图能力门限 `2100200800` 来自 IDC LoginResp 首个 int；IB `3.29`、Cast `server_vers 3.2.0`、Cast `server_code 2100302020` 是完全不同的版本域。`docs/re/04` §6、`docs/history`「TV-A 的环境线索」。为什么：任意两个版本不能互相比较。
- 【确认】07-15「截图后断连=需要加密」的解释已被推翻；07-20 正确 connKey 与帧格式的明文截图成功（JPEG 229,090 字节）。`docs/history` 07-15/07-20、`docs/re/04` §6。为什么：不要因为一次断连就加加密层。
- 【确认】RPM 模块线上名 `com.yunos.idc.appstore`；M638_ALI 固件没有它，应用管理在该机结构性不可行；原 App 没有原生应用管理 UI。`docs/re/05`「rpm」、`docs/history` 07-22。为什么：这是固件限制，不是客户端 bug。
- 【确认】`GetListResponse.apps` 在单应用场景可能是对象而不是数组；`SystemInfo.lang` 在原 App 被序列化到 `"packageName"` 键下（原 App bug）。`docs/re/05`「线上细节」、`RpmCodec.kt::apps`。为什么：严格按数组/字段名解析会丢数据。
- 【确认】URL 推装只是把 APK URL 交给电视，`InstallResponse.result=2` 表示下载已开始；`Cmd_LaunchSth` 不能任意拉起包（`extra_str` 被当 intent data URI，非法 action 可致断连）。`docs/re/05`、`docs/history` 07-25。为什么：不要显示“已安装”或把 LaunchSth 当打开应用。
- 【确认】ASR 模块名 `com.yunos.tv.asr:etao`；必须完整会话帧；电视 NLU 对导航类指令有限制；IME 由电视发起，被测固件可能没有 IME 能力。`docs/re/02` §5/§6、`docs/re/03`「C」、`docs/history` 07-25。为什么：客户端修正解码不等于设备功能可用。
- 【确认】手机端 STT 路线已放弃（GoogleRecognitionService 无网/语言包/AppOps 问题，error 9+12）。`docs/history` 07-25。为什么：双端只用文本转发，不代表电视 ASR 云链路可离线。
- 【确认】MagicCast 设备过滤、GATT UUID、18 字节分包、明文凭据、`"success"` 通知均来自原 App；配网没有真实硬件验证。`docs/re/03`「A」、`docs/architecture/provisioning.md`。为什么：假 GATT 只能验证状态机，不能证明广播/GATT/通知。
- 【确认】多台实测 mDNS 不可靠（07-15 无应答、Windows `WinError 10065`）；代码失败时继续子网扫描。`docs/history`、`Discovery.kt::runMdns`。为什么：没有 mDNS 不等于没有设备。
- 【确认】原 App `/24` 遍历从自身末位 -10 起单向环形枚举 253 个地址、每 50ms 一台；TVLink 是 24 线程、以自身为中心、IDC/IB 各 1200ms。`docs/re/01` §1、`Discovery.kt::runSubnetScan`。为什么：扫描速度/覆盖范围不同，不能照搬原 App 的时序假设。
- 【确认】原 App 主页是 Weex 远程渲染，UI 信息架构“不可考”；云端服务是否仍可用未验证；RE 证据依赖被 gitignore 的 APK/反编译产物。`docs/re/reference/original-ui.md`、`cloud-services.md`、`.gitignore`。为什么：这些文档只能当参考，不能当产品规范或现行服务契约。

---

## 4. 需迁移的数据

> 当前产品真正持久化的用户数据只有「最近成功目标」历史。截图输出与投屏缓存是用户文件/缓存，不是配置。

| 数据 | 位置/文件名 | 格式与版本 | 字段 | 迁移规则 | 新实现是否需要读 |
|---|---|---|---|---|---|
| Android 历史（新） | 应用 `filesDir/history.properties`（`AtomicFile`） | Java `Properties` 文本；`schema=1`；≤8192 字节 | `schema`、`ip`、`name`、`model`、`uuid`、`mac`、`projectionPort` | `schema=1` 且 ip 有效 → 恢复；无 ip → 空；未知 schema → Unsupported；损坏 → Corrupt；IO → Failed | **需要**（保住 Android 老用户历史） |
| Desktop 历史（新） | `%USERPROFILE%\.tvlink\history.properties` | 同上 | 同上 | 同上；文件 >8192 直接 Corrupt；读取前先看长度 | **需要**（保住桌面老用户历史） |
| Android 旧历史 | `SharedPreferences("device-history")` | 平台 XML 偏好 | `last.ip`、`last.name`、`last.model`、`last.uuid`、`last.mac`、`last.projectionPort` | 仅当新文件不存在时导入；name 缺省 ip；port 非法为 0；`isValidTarget` 失败为 Corrupt；不删除旧键 | 建议读（一次性兼容）；不读则老用户丢失上次设备 |
| Desktop 旧历史 | Java Preferences 节点 `app/tvlink/device-history` | JVM Preferences | 同上 | 同上 | 建议读（同上） |
| 设置 | 无 | — | — | 没有主题/语言/上次页面/遥控模式/音量等持久化 | 否 |
| 截图输出 | Android `MediaStore` `Pictures/TVLink/tv-shot-<millis>.jpg`；Desktop `~/Pictures/TVLink/...` | JPEG | 用户相册文件 | 不是应用配置；新实现不需要读，但不能删除用户文件 | 否（除非做“历史截图”功能） |
| 投屏缓存 | Android `cacheDir/cast/cast-*.cache` | 临时文件，无索引/TTL | 主媒体/封面副本 | 进程死亡后可能残留；新实现可清理，无需迁移 | 否 |
| 桌面历史临时文件 | `~/.tvlink/history-*.tmp`（原子写失败时可能残留） | 临时文件 | — | `load` 不扫描它们；新实现可清理 | 否 |

迁移硬规则（【确认】来自 `HistoryStorage.kt`/`History.kt`）：

- 先读新文件；只有新文件不存在才读旧键（Android 捕获 `FileNotFoundException`，Desktop `!file.exists()`）。
- 新文件中的显式空记录（`schema=1` 无 ip）表示用户已经 Forget，不能再回退旧键。
- 旧键不要删除；代码明确接受“回退旧版本仍看到旧值”。
- 未知 schema 不得猜字段；旧行为是 `Unsupported`。
- 记录必须整体成功或保留前一条完整记录；不能写半条。
- `Properties` 按 ISO-8859-1 转义写出（非 Latin-1 字符变 `\uXXXX`），并带日期注释；不要按 UTF-8/JSON 假设解析。
- 只迁移显示/连接线索；不要迁移 `ibVer`/`ibSid` 等运行期凭据。

---

## 5. 可复用的部分

> 「可原样搬运」指算法/数据模型/契约不依赖旧架构；条件是该条件仍成立。

| 可复用项 | 位置 | 搬运条件 |
|---|---|---|
| IDC 线格式层：`IdcConst`、LPString/LPBytes、全部包模型、宽松 JSON | `core/protocol/.../idc/IdcPackets.kt` | 保留“未知包 → RawIdcPacket”“JSON 失败 → 空对象”的容错语义 |
| IDC 读帧策略：失步拆连、单帧解析失败跳帧、1 MiB 上限 | `IdcConnection.kt::readPacket` | 帧边界完整与 body 解析失败必须继续分开处理 |
| IDC 写端模式：单线程 FIFO + 普通/管理双配额 + 可取消回执 | `IdcConnection.kt::beginConnect/enqueue/WriteTask` | 仍使用阻塞 socket；保留关闭时 discard |
| VConn 寿命模型：SYN 只写一次、撤销共享最终许可 | `IdcVConn.kt` | 模块通道仍由单一 FIFO 拥有 |
| 心跳/ping 探活算法 | `IdcConnection.kt::startHeartbeat/ping/dispatch` | 电视仍回显 seq；保留 maxOf 与双预算 |
| IB 帧编解码与 hello/ver 解析 | `IbChannel.kt::encodeFrame/readHeader/parseHello/parseVer` | 接收侧继续不校验 checksum；sid 用有符号 int |
| IB 批次校验与三分类结果 | `IbChannel.kt::writeBatch/WriteResult` | 保留“部分写出即关闭” |
| `RcKey` 键码表（IB/Android/needIb313） | `core/protocol/.../ib/IbData.kt` | 固件键码语义不变 |
| 控制回合/单调时钟/关闭报告 | `core/coordination/.../ControlLoop.kt` | 仍采用单写者回合模型 |
| 三级租约与“许可-撤销同锁” | `core/connection/.../DeviceSelection.kt::TargetLease` | 所有最终写路径都必须 acquire |
| 会话引用模型（selectionId + connectionId + moduleId + instanceId） | `DeviceSelection.kt`、`IdcInbound.kt::ModuleRef` | 编号只在同一 owner 内递增且不复用 |
| 有界入站 + 引用计数 observation | `IdcInbound.kt` | 消费者必须 close；保留全局帧额度 |
| 连接槽表 + RETIRING + 单一等待意图 | `IdcLane.kt::startAttempt`、`IbLane.kt::start` | 槽释放必须等创建任务与协议资源真正停止 |
| 关闭门与截止/结算分离 | `IdcLane.kt::closeInBackground/close`、`AppShutdown.kt` | 调用者能承受 Failed 后继续等待 |
| 统一队列 + 关键结果策略 | `AppStore.kt::offer/offerCritical` | 领域 emit 必须返回 Boolean 并承担 false 的资源释放 |
| 导航访问身份（visit id + ProvisioningPage 句柄） | `AppNavigation.kt`、`AppStore.kt::openProvisioningPage` | 异步页面结果必须携带 visit id 并核对 |
| 目标校验（IP 字面量、UTF-8 字节上限、代理项） | `TargetValidation.kt::isValidTarget` | 产品仍只支持直连 IP |
| mDNS 解析器（PTR 门禁、压缩名、TXT/SRV/A 折叠） | `features/discovery/.../Mdns.kt` | 仍只支持 IPv4；保留 foreign-service 过滤 |
| 子网探测序列（Long 算术、就近窗口、/31 /32） | `DiscoveryNetwork.kt::probeHosts` | 调用方自己限流 |
| 扫描寿命模式（epoch/scanId、单槽 pending、stop 保留候选） | `Discovery.kt` | 所有状态同一把锁；取消依赖协作式超时 |
| Wi-Fi 路由状态机 | `WifiDiscoveryRoutes.kt` | 保留 linkedMap 新旧启发式与 null SSID 语义 |
| `RcKey` 路由/模式意图/必要回中状态机 | `RcController.kt` | 保留 IB writer 预算与“先排空、再回中、再切模式” |
| `InputSession` 不变量（单写者、合并、边沿封段、节流、deadline、结算三元组） | `InputSession.kt` | 仍使用 `IbWriter.writeBatch` 的整批/零帧/未确认语义 |
| 手柄轴映射与体感定点化 | `InputSession.kt::toFrame/toWireAxis/motion` | 电视仍按 0..255/128 居中；横屏需先补交换 |
| IME 包结构与双长度上限 | `IdcPackets.kt::Ime*`、`ImeController.kt::fitsInput` | IDC 协议不变 |
| Cast 控制帧解析（严格 Content-Length、短正文/超长正文处理） | `CastController.kt::readContentLength/readBody/readMessage` | 保留 CRLF/LF 兼容与 64 KiB 上限；建议补 chunked/UTF-8 |
| Cast 请求序列化与应答交接 | `CastController.kt::requestRaw/respQueue` | 保留“先武装再写”与超时判死 |
| Range 解析/206/416 | `MediaHttpServer.kt::readRange/resolveRange/serveEntry` | 保留单区间语义与 `Content-Range: bytes */total` |
| 注册表 + 读者租约 + 监听代际 | `MediaHttpServer.kt`、`PreparedCastMedia.kt` | 保留引用计数，否则退休会提前删文件 |
| Android 选媒流水线（SAF、缓存复制、封面提取、NonCancellable 收尾） | `PlatformPicker.android.kt::prepareMedia/extractAlbumArt` | 保留 ViewModel 作用域与单次释放 |
| BLE 配网状态机（分片、重试、早到结果、清理失败） | `Provisioning.kt` | 调用方串行投递事件；Link.write 一次接纳对应一个回调 |
| Android GATT 适配器（主线程串行、API 33 显式写、500ms discover） | `AndroidProvisioningLink.kt` | 仅 Android；UUID/“success”协议不变 |
| `TargetRecordCodec` 与历史存储语义 | `HistoryStorage.kt`、`History.kt` | 若要读旧记录，必须保留 schema=1/Properties/8192/结果枚举 |
| `RpmCodec`（帧格式、类型常量、页级拒绝、安装状态映射） | `features/apps/.../RpmCodec.kt` | 保留 `apps` 非局部返回的整页拒绝语义 |
| Apps 槽位/写结算（取消/超时不等于原生停止） | `AppsResources.kt` | 保留 retire 与真实回执释放 |
| Screenshot 图片记账（8 MiB、2 读取、单流、引用身份） | `Screenshot.kt::ImageEntry/RawImage/RetainedRead` | 保留预算与引用身份 |
| Screenshot 请求 ID/帧摘要 | `Screenshot.kt::start/finish/decoded` | 保留会话内单调、Burst 预留、四类互斥摘要 |
| 平台桥 expect/actual（`platformName`、`BackHandler`、`hasMotionSensor`、`MotionSensor`、`keyVibrate`、`DongleScreen`、`ByteArrayImage`、`platformScreenshotImages`、`CastMediaPicker`、`platformDiscovery`、`platformHistoryStorage`、`KeyValueStore`） | `clients/shared/...` | 仍用 expect/actual 区分 Android/Desktop |
| 测试夹具（回环 TV、脚本化 IB、可控时钟、假 GATT、ConnectionDriver/ChannelPeers/LoopbackTv） | 各模块 `src/test`/`testFixtures` | 观察公开契约，不冻结私有资源表形状 |
| `scripts/smoke_tv.py`（从 Kotlin 源读取协议常量，模拟真实怪癖） | `scripts/smoke_tv.py` | 保留“常量单一来源”与负 sid/零 checksum/对象数组等怪癖 |
| `scripts/desktop_smoke.py` + `DesktopSmoke.java`（隔离会话、内存 Preferences、stop 标记、寿命租约） | `scripts/` | 与业务无关，可整套复用 |
| `scripts/verify.py`、`scripts/source_edit.py`、`.githooks/pre-commit`、CI 三 job 结构 | `scripts/`、`.github/workflows/build.yml` | 保留按模块反馈与“证明/不证明”的边界 |

---

## 6. 未决问题

### 6.1 需要产品决策

1. 【确认】IB 自动重连无次数上限（掉线 1s、失败后每 5s），IDC 最多 2 次；是否统一/设上限。`IbLane.kt::schedule`、`IdcLane.kt::scheduleReconnect`。
2. 【确认】历史没有 Forget UI；`AppStore.forgetHistory()` 无调用者。是否补入口，以及断开后是否仍自动直连。`AppStore.kt::forgetHistory`、`SettingsScreen.kt`。
3. 【确认】返回键语义：Cast/More 根页按返回会回到遥控页，而不是留在原 tab 或退出。`AppNavigation.kt::applyAction`。
4. 【确认】按键没有长按/连发，触控板没有滚动，也没有原 App 的手势→方向键翻译。`RcController.kt`、`RemoteScreen.kt`、`docs/architecture/remote.md`。
5. 【确认】40ms 指针/手柄节流与 UI 摇杆无死区是 TVLink 自己的选择，原 App 无时间节流、死区 0.10；手感需真机对比。`InputSession.kt::Kind`、`toWireAxis`。
6. 【确认】体感编码假设竖屏；横屏/平板是否交换 x/y。`InputSession.kt::motion`。
7. 【确认】提示是“最新优先”，高频提示会覆盖重要提示；是否改成有界队列/分级。`App.kt::LaunchedEffect(currentNotice?.id)`。
8. 【确认】桌面窗口不保存尺寸/位置；是否需要持久化。`clients/desktop/.../Main.kt::main`。
9. 【确认】投屏最多保留 2 份内容包，`uncertain` 会一直占容量到退出投屏；是否给“强制放弃未确认媒体”的出口。`CastFeature.kt::hasContentCapacityLocked`。
10. 【确认】缓存删除失败是粘性的，本次进程内后续选媒全部拒绝；是否需要清理/重试入口。`CastPicker.kt::recordCacheReleaseFailure`。
11. 【确认】`DongleSettingService.netDiagnosis` 只发不收；是否需要结果展示。`DongleSettingService.kt::netDiagnosis`。
12. 【确认】BLE 配网 UI 固定 `security=2, hotel=0`；是否需要开放网络/WEP/EAP/酒店模式。`Provisioning.kt::encode`、`DongleBlePairer.kt::pair`。

### 6.2 需要真机/硬件验证

13. 【确认】没有一台带 `com.yunos.idc.appstore` 模块的设备；应用列表/打开/卸载/推装未验证。`docs/history/device-validation-2026-07.md`、`docs/re/05`。
14. 【确认】没有真实 MagicCast 硬件；BLE 配网与魔投设置只有假 GATT/单测。`docs/architecture/provisioning.md`。
15. 【确认】方向盘实际方向、体感姿态、音乐封面、`/rate`、seek 单位未全部真机验收。`docs/history`。
16. 【确认】IME 在被测固件缺失；解码布局修正是否能在其他固件工作未知。`docs/history` 07-25。
17. 【确认】强制 `ver=1` 加密的固件没有验证；TVLink 也没有 AES 路径。`docs/architecture/connection.md`。
18. 【确认】截图在未知 `rcsVersion`/强制加密/不同固件下的行为未验证。`docs/architecture/screenshot.md`。
19. 【推测】Android 6–9 截图保存可能失败（`RELATIVE_PATH` + 无 `WRITE_EXTERNAL_STORAGE`）。`PlatformImage.android.kt::save`、`AndroidManifest.xml`。
20. 【推测】targetSdk 36 的 edge-to-edge/IME 处理不完整；双层 Scaffold 可能重复消费 insets。`MainActivity.kt`、`App.kt`、`MainShell.kt`。
21. 【推测】Android 12+ 只请求 FINE 不请求 COARSE；S+ 的 `WifiInfo.getSSID()` 可能抛 SecurityException 逸出。`DongleBlePairer.kt::requiredPermissions`、`PlatformDiscovery.kt`。
22. 【推测】Windows 多网卡下 `localLanAddress()` 可能选到 VPN/虚拟网卡，影响 `/24` 扫描与 Cast 媒体地址。`LanAddress.kt`。
23. 【推测】`MediaHttpServer` 的零拷贝回退在部分写出后抛异常时会重复字节。`MediaHttpServer.kt::tryZeroCopy`。
24. 【推测】桌面解码没有像素上限，超大截图可能 OOM。`PlatformImage.desktop.kt::isDecodable`。
25. 【推测】mDNS 在 Windows/Android 上绑定 5353 是否总成功；Android 未授权定位时 SSID 是否可读。`Mdns.kt::discoverOnce`、`PlatformDiscovery.kt`。

### 6.3 已知架构债/实现缺口

26. 【确认】`AppStore.closeTasks` 把 Connection/Screenshot/Apps 的 Failed 转成无限 `awaitStopped()`；若资源永不停止，`closing.settlement` 永不发布。`AppStore.kt::closeTasks`、`AppShutdown.kt::settle`。
27. 【确认】ASR 16K 文本校验与 JSON 转义后的 64K 传输上限口径不一致；超时可能不发 `record_stop`。`AsrTextService.kt::isValidText/execute`。
28. 【确认】IME 失败无提示、只在遥控 tab 渲染、最终文本写失败时动作帧不发。`ImeController.kt`、`RemoteScreen.kt`。
29. 【确认】截图保存用 `latest` 而非预览的 `displayed`；解码失败时预览空白。`ScreenshotScreen.kt`。
30. 【确认】Apps 页面只显示最后一条操作/安装观察；安装对话框无条件关闭。`AppsScreen.kt`。
31. 【确认】`RcController.destroy` 不回中、`ImeController.destroy` 不发完成动作。`RcController.kt::destroy`、`ImeController.kt::destroy`。
32. 【确认】`AppViewModel` 直接 `new` 大多数服务，屏幕依赖具体 VM 类型，测试替换点有限。`AppViewModel.kt`。
33. 【确认】README 的「支持」语义容易误读；建议改成“代码路径 / 真机已验证 / 固件依赖”三列。`README.md`。
