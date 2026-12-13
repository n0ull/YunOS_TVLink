# TVLink 架构

本文描述 TVLink 的五模块架构。Android 客户端按[规格](spec.md)控制局域网上的一台电视，应用事件共用一个串行回合，每类状态有一个所有者。线协议与固件实测依据见 [docs/re](re/README.md) 与[真机实测记录](history/device-validation-2026-07.md)。

## 模块

| 模块 | Gradle | 职责 · 公共接口 · 拥有的状态 · 允许依赖 |
|---|---|---|
| Protocol | `:protocol` | 拥有 IDC/IB 线协议编解码、IP 字面量校验与规范化，以及每条 Socket 的握手、读取、写 FIFO、心跳／保活与写出结算（`IdcCodec`、`IbCodec`、`IpLiterals`、`IdcTransport`、`IbTransport`）。无项目依赖。 |
| DeviceLink | `:connection` | 通过 `Discovery` 提供发现，通过 `DeviceSelection` 提供选台和通道访问。拥有 `selectionId`、IDC/IB 当前会话与重连调度、IB 在途写入额度、模块实例、扫描世代、Wi-Fi 身份与有效路由。依赖 Protocol。 |
| AppControl | `:application` | 通过 `createApp`、`PlatformServices` 和 `TvLinkApp` 装配应用并接收动作。拥有 `ControlLoop`、`AppSnapshot`（回合末单次发布）、导航、提示队列、启动恢复资格和关闭流程。依赖 DeviceLink、Protocol。 |
| Remote | `:application` | 拥有按键、触控板、手柄、方向盘的模式意图、手势代际和连续输入（`RcController`、`InputSession`）。在应用回合内使用 DeviceLink 通道。 |
| Cast | `:application` | 拥有投屏控制、选媒、HTTP 供片与缓存生命周期（`CastFeature`、`CastController`、`MediaHttpServer`）。使用 DeviceLink 提供的当前选台有效路由生成对应地址族的媒体 URL，按规范化地址校验来源。接收可分段读取、可关闭的媒体来源。 |
| Screenshot | `:application` | 截屏请求、有界图片缓存（保留当前预览与最新帧）与保存（`ScreenshotService`）；拥有请求 ID、帧状态与图片预算；同上 |
| Apps | `:application` | RPM 模块、列表、副作用与 RPM 编解码（`Apps`）；拥有模块就绪、列表、操作槽、卸载确认；同上 |
| TextCommand | `:application` | 文本指令会话与 ASR 编解码（`AsrTextService`）；拥有 ASR 会话；在 AppControl 回合内使用 DeviceLink 访问（同一模块内） |
| SystemProperties | `:application` | 系统属性查询（`SysPropService`）：只读校验、应答匹配与超时；报文类型沿用 Protocol 的 IDC 编解码；拥有属性请求；同上 |
| History | `:application` | 唯一一条最近目标记录（`HistoryStore`）；拥有记录与写入结果；IDC 补写沿用同一选台标识，用户忘记历史后丢弃旧补写；同上 |
| Host | `:androidApp` | Android 入口和 Compose 宿主（`MainActivity`、`TvLinkHost`）。管理权限、Activity 生命周期、组播锁和 Compose 瞬时状态，提供系统网络观测。依赖 AppControl。 |
| Acceptance | `:acceptance` | 提供平台替身和回环电视，通过 AppControl 的产品接口验证外部行为。依赖 AppControl。 |

## 依赖方向

```mermaid
graph TD
  host["Host :androidApp"] --> app["AppControl :application"]
  app --> link["DeviceLink :connection"]
  app --> protocol["Protocol :protocol"]
  link --> protocol
  acceptance["Acceptance :acceptance"] --> app
```

模块沿箭头依赖。DeviceLink 经 AppControl 提供的 `ControlAccess` 投递事件，由 `ControlLoop` 串行处理。

Host 与 Acceptance 通过 `PlatformServices` 提供输入，通过 `createApp` 装配并使用 `TvLinkApp` 执行动作、观察快照。生产发现由 DeviceLink 装配。回环验收直接选回环地址，通过 `ConnectionPorts` 覆盖端口，保持所选地址与实际拨号地址一致。

## 平台能力、共享逻辑和 UI

Android 在 [createApp](../core/application/src/androidMain/kotlin/app/tvlink/app/AndroidApp.kt) 中注入平台实现。[AppControl](../core/application/src/commonMain/kotlin/app/tvlink/app/AppControl.kt) 及领域服务在共享层决定如何响应动作。宿主将操作提交给 `TvLinkApp`，订阅 `state` 并渲染快照。系统权限、临时界面状态和 Compose 生命周期由宿主管理。

| 模块 | 共享层决定 | 平台层提供 |
|---|---|---|
| Protocol | 字节序、帧长与报文体、版本、批次准入规则及写出结果类型 | 阻塞流、握手、读线程、写队列、保活及实际结算 |
| DeviceLink | mDNS 报文、子网范围、候选合并、Wi-Fi 身份、选台、会话与重试、有效路由 | 网卡与组播、探测、通道工厂、握手线程、同步原语 |
| AppControl 与领域服务 | 导航、回合末快照、输入与媒体会话、HTTP 响应与读租约、请求匹配、历史策略与关闭顺序 | 回合锁、URI 解析、投屏 Socket、HTTP 监听与文件、历史格式的 JVM 适配 |
| Host | 通过产品契约表达平台输入与输出 | 界面、网络观测、系统选媒、图片、震动与存储 |

未来平台沿用各模块边界实现自己的适配和装配。底层网络能力不穿透到 UI，只有宿主提供的服务进入 `PlatformServices`。共享规则测试与实机验证的边界见 [ADR 0007](adr/0007-shared-domain-logic.md)。

## 不变式

- 领域所有者在应用回合内变更业务状态。`AppSnapshot` 在每个回合结束时统一刷新一次，供界面读取。
- 每个职责由其所属模块提供单一实现。平台能力优先通过接口注入，`expect`/`actual` 仅用于缺少公共接口的极小原语。
- DeviceLink 校验选台与会话，管理 IB 写入额度并交付类型化写出结果。Protocol 负责报文体编码并给出实际写出结果。Remote 依据写出结算推进输入流、已发送的按键和轴状态。
- DeviceLink 持有一份有效 Wi-Fi 身份，合并 Host 发来的重复观测，作废旧扫描并发布一次失效通知。AppControl 在回合内按规格断开、提示与重扫。
- 重试、业务截止和写出时间戳共用注入的 `MonotonicClock`。关闭时各领域立即停止当前任务与连接，AppControl 在 5 秒共同截止内等待历史尾写完成并通过 `CloseReport` 汇报历史持久化结果。

## 隐藏知识的归属

| 知识主题 | 所有者 |
|---|---|
| IDC/IB 帧格式、固定端口、魔数、版本域、报文体 | Protocol |
| IDC 失步拆连/跳帧、写 FIFO 配额、周期心跳、IB 批次与保活、单 Socket 握手时序 | Protocol |
| VConn 寿命、`selectionId`、重连恢复策略、模块实例、当前选台路由 | DeviceLink |
| mDNS 解析怪癖、子网窗口、扫描世代、候选合并 | DeviceLink |
| Android 网络身份观测、组播锁、权限 | Host。SSID 可缺失。 |
| 遥控模式映射、点击路由、回中过渡、`InputSession` | Remote |
| 震动绕过系统开关 | Host |
| 投屏端口、整数速率、轮询、控制帧解析、HTTP 供片与缓存清理 | Cast |
| 系统属性 | SystemProperties；报文编解码归 Protocol |
| ASR 会话 | TextCommand |
| RPM 流程、分页、安装结果、槽位、卸载令牌 | Apps |
| 历史格式、原子写、一次性提议、关闭尾写、IDC 补写 | History |
| 截屏版本门、请求关联、连拍、图片预算、保存 | Screenshot |
| 返回键、提示标识与确认、seek 乐观更新、页面访问身份、主线程解码 | AppControl（回合/提示/seek）、Host（返回键/图片解码/页面） |
| 固件与逆向事实 | 线协议事实归 Protocol，设备端点与扫描策略归 DeviceLink，投屏、应用和 ASR 归各自领域。原始证据留在 `docs/re`。 |

每条隐藏知识归入其所属模块；同一事实不在两个模块各存一份。

## 设计倾向

模块少而深，只为规格场景设计；不做插件机制、通用框架或预留扩展点，出现真实痛点再拆分。
