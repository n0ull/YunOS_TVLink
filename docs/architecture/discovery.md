# Discovery 接口契约

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


现行发现位于 `:connection`（DeviceLink，包名 `app.tvlink.link`），含设备扫描寿命、mDNS 解析、子网主动探测、候选归并与 Wi‑Fi 路由状态机；宿主只经 `PlatformServices.wifiObservations` 注入平台观测并观察 `AppSnapshot.devices`，生产发现由 DeviceLink 装配，UI 不持有发现协议或网络监听细节。 [Discovery 实现](../../core/connection/src/androidMain/kotlin/app/tvlink/link/Discovery.kt) · [协议依据](../re/01-device-discovery.md)

## 模块边界与公开面

- **项目依赖**：仅依赖 `implementation(project(":protocol"))` 与协程库；不依赖 `:application`、`:connection`、Android SDK 或 Compose。
- **公开类型**：
  - `Discovery(network: DiscoveryNetwork? = null)`：暴露 `state: StateFlow<DiscoveryState>`，以及 `start(scanSubnet = true)`、`stop()`、`destroy()`、`awaitStopped()`、`resolve(candidate)`。
  - `DiscoveryState(isScanning: Boolean = false, devices: List<Discovery.FoundDevice> = emptyList())`。
  - `Discovery.FoundDevice`：公开 `ip`、`name`、`mac`、`model`、`uuid`、`projectionPort`、`source`、`ibVer`、`ibSid`；`scanId` 保持模块内 `internal`。
  - `DiscoveryNetwork`、`DiscoveryNetworkUpdate(hasWifi, subnet, isWifiInvalidated)`、`DiscoverySubnet(address, prefixLength)` 与 `WifiDiscoveryRoutes<NetworkId>`，供 Android 平台适配器注入路由变化并回调应用失效通知。
  - `localLanAddress()`：返回本机优先 `wlan*` 的 IPv4 局域网地址，供发现与投屏地址解析复用。
- **模块内封装**：`internal object Mdns`（mDNS 查询组包/解码）与测试注入点（`mdnsProber`、`hostProber`、`joinFinished`、`reportProbe`）均保持 `internal`，不向 UI 暴露。

## 扫描寿命与探测策略

- **双通道发现**：A) mDNS 组播查询 `_alitv_remote_control._tcp.local`（`listenMs = 5000`）；B) 有界子网扫网，使用 24 线程固定池（`disc-probe`）对目标主机按 IP 顺序探测 IDC DETECT（端口 `13511`，`timeoutMs = 1200`）与 IB HELLO（端口 `3988`，`timeoutMs = 1200`）。
- **mDNS 解析与归并**：同一报文作为整体解析答案区与附加区，按 PTR 实例查找 SRV/TXT，实例 TXT 优先于服务名兼容线索；A 记录按 SRV 主机名匹配，主机名变化且无新 A 记录时回退报文源地址。`Mdns` 地址变更时撤回该发送者旧贡献，若同一 IP 另有直接探测结果则保留直接探测字段并清空原 `projectionPort` 提示。
- **单槽扫描与边界上限**：
  - 候选上限 `MAX_CANDIDATES = 256`，单轮子网主动探测上限 `MAX_PROBES = 254`。
  - `start()` 递增 `epoch` 并清空当前候选；若上一轮 worker 尚未退出，保留至多 1 份 `pending` 请求并中断旧 worker，`finish` 等待全部 `workers` `join` 退出后再启动新轮次。
  - `stop()` 取消 `pending` 并中断在跑探测，保留当轮已发现候选。
  - `destroy()` 先封入口、停止探测，再注销 `networkSubscription`；`awaitStopped()` 阻塞至全部 worker 与订阅退净（`workers.isEmpty()` 且无遗留未注销订阅）。
  - 设备页点击卡片时通过 `AppViewModel.connectTo` 调用 `Discovery.resolve(candidate)` 校验 `scanId == epoch` 与 `!isClosed`，仅提交当轮仍有效的目标快照给 `AppStore.choose`。

## 当前换网与前缀迁移

`AppViewModel` 通过 `platformDiscovery(::onWifiRouteInvalidated)` 装配发现；Desktop 返回无路由监听的 `Discovery()`（沿用 `localLanAddress()` 与 `/24` 主动扫网）。Android 适配器在初始化检查（`AndroidPlatform.isInitialized`）通过后订阅 `ConnectivityManager` 的 `TRANSPORT_WIFI` `NetworkCallback`，由 `WifiDiscoveryRoutes` 串行消化平台事件：

- 已知有效 SSID 变为另一已知有效 SSID，或当前 Wi‑Fi `Network` 实际 `onLost` 时，发出 `isWifiInvalidated = true`，Android 适配器先交付 `DiscoveryNetworkUpdate` 使 `Discovery` 递增 `epoch`、清空候选并中断旧扫描（已退出的旧 worker 晚回结果不会写回新状态），再通知 `AppViewModel.onWifiRouteInvalidated()` 执行统一断连与回退。
- 同一活动网络的重复回调及短暂不可读的 `<unknown ssid>` 保留现有候选与 `scanId`；无可用 Wi‑Fi 时退回默认接口 mDNS（不做推定 `/24` 扫网），一旦可用 Wi‑Fi 进入等待 IPv4 阶段即撤销先前的回退候选并暂停默认接口 mDNS，待 `LinkProperties` 提供有效 IPv4 与前缀后再按实际子网启动扫网（广于 `/24` 时按邻近本机的至多 254 个可用主机窗口探测）。

## 验证入口

- `:connection:testAndroidHostTest`：覆盖 `MdnsTest`（PTR/SRV/A/TXT 解析与异源过滤）、`DiscoverySubnetScanTest`（全 `/24` 探测、`stop` 快速中断、重启等待旧 worker、跨轮晚回过滤、mDNS 迁址分离）与 `DiscoveryNetworkTest`（断网/复网使旧卡失效、同网络保留、实际前缀上限与订阅注销）。
- `:androidApp:testDebugUnitTest`：`SelectionFeedbackTest` 校验过期候选调用 `AppViewModel.connectTo` 时给出失效提示且不建立选台目标，以及换网统一断开恢复流程。
- `:checkArchitecture` 与 `:checkDomainContracts`：校验 `:discovery` 仅依赖 `:protocol`、无 Android 导入，并编译验证 UI 可读取 `Discovery.state`、拒绝外部直接访问 `Mdns` 与 `FoundDevice.scanId`。
