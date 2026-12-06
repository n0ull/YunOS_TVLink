# TVLink 架构

Android 端 YunOS 电视局域网控制客户端。只服务[规格](spec.md)中的场景：同一时刻一台电视、一个串行回合、每类状态一个所有者。旧实现参考见[盘点](redesign/inventory.md)。

## 模块

| 模块 | Gradle | 职责 · 公共接口 · 拥有的状态 · 允许依赖 |
|---|---|---|
| Protocol | `:protocol` | IDC/IB 共用的线协议编解码与传输原语（`IdcCodec`、`IbCodec`、`IdcTransport`、`IbTransport`、`IdcConst`、`IbConst`）；只拥有帧格式与常量；无依赖 |
| DeviceLink | `:connection` | 发现、选台、IDC/IB 会话与入站资源（`Discovery`、`DeviceSelection`、`IdcAccess`、`IbAccess`、`ConnectionChange`、只读 `ControlAccess`、`MonotonicClock`、`CloseReport`）；拥有 `selectionId`、三级租约、连接槽、重试预算、入站帧额度、模块实例、扫描世代、Wi-Fi 失效通知、当前选台的实际路由地址，以及每条通道 Socket 的握手、写队列和写出结果；依赖 Protocol |
| AppControl | `:application` | 串行应用事件回合、界面快照、导航、提示、共同关闭（`TvLinkApp`、`AppSnapshot`、`createApp`、`ControlLoop`）；实现 DeviceLink 需要的 `ControlAccess`，提供同一单调时钟并汇总关闭结果；拥有 `AppView`、导航、带标识的当前提示与队列、启动恢复资格、关闭报告；依赖 DeviceLink、Protocol |
| Remote | `:application` | 按键、触控板、手柄、方向盘与连续输入（`RcController`、`InputSession`）；拥有模式意图、手势代际、连续输入流；在 AppControl 回合内使用 DeviceLink 访问（同一模块内） |
| Cast | `:application` | 投屏控制、选媒、HTTP 供片、媒体缓存与投屏控制编解码（`CastFeature`、`CastPicker`、`MediaHttpServer`）；拥有控制通道、媒体注册表、缓存引用计数、容量；按当前选台地址族生成媒体 URL，来源按规范化地址校验；接收可分段读取、可关闭的媒体来源；同上 |
| Screenshot | `:application` | 截屏请求、图片额度、保存（`Screenshot`）；拥有请求 ID、帧状态、图片预算、读取租约；同上 |
| Apps | `:application` | RPM 模块、列表、副作用与 RPM 编解码（`Apps`）；拥有模块就绪、列表、操作槽、卸载确认；同上 |
| TextCommand | `:application` | 文本指令会话与 ASR 编解码（`AsrTextService`）；拥有 ASR 会话；在 AppControl 回合内使用 DeviceLink 访问（同一模块内） |
| SystemProperties | `:application` | 系统属性查询（`SysPropService`）：只读校验、应答匹配与超时；报文类型沿用 Protocol 的 IDC 编解码；拥有属性请求；同上 |
| History | `:application` | 唯一一条最近目标记录（`HistoryStore`）；拥有记录与写入结果；IDC 补写沿用同一选台标识，用户忘记历史后丢弃旧补写；同上 |
| Host | `:androidApp` | Android 入口、Compose 页面、权限、进程生命周期与平台适配（`MainActivity`、`App`）；拥有 Activity 生命周期、组播锁、Compose 瞬时状态；依赖 AppControl |
| Acceptance | `:acceptance` | 外部接口的验收测试与测试替身；产品契约来自 `:application`；依赖 AppControl |

## 依赖方向

```mermaid
graph TD
  host["Host :androidApp"] --> app["AppControl :application"]
  app --> link["DeviceLink :connection"]
  app --> protocol["Protocol :protocol"]
  link --> protocol
  acceptance["Acceptance :acceptance"] --> app
```

只允许沿箭头依赖，无循环。事件的传递方向相反（DeviceLink → AppControl），但它只经过 AppControl 提供的一次投递入口，不构成模块依赖，也不直接调用应用逻辑。

## 不变式

- **单一所有者**：选台/通道/撤销许可在 DeviceLink；串行事件回合与界面快照在 AppControl；遥控、投屏、截屏、应用、IDC 业务、历史各在自己领域；Host 只持有平台生命周期与 Compose 瞬时状态。
- **单一实现**：没有 api/impl 双模块、新旧并行实现或兼容包装；平台能力优先用接口 + 依赖注入，`expect`/`actual` 只留给没有公共接口的极小原语（如时间戳、平台名），不为它建立类层次。
- **明确入口**：`TvLinkApp`（界面→应用）、`DeviceSelection` 与 `IdcAccess`/`IbAccess`（应用→设备）、Protocol 编解码/传输（设备→线协议）、`MainActivity`（Android→Host）。
- 每条 Socket 的握手、写队列与写出结果只由其传输所有者管理；上层不重复管理同一次写入。
- DeviceLink 定义只读的 `ControlAccess`；AppControl 实现 `ControlLoop` 并在每次输入时传入，领域状态只在当前回合内变更。
- 单调时钟只有一个来源：DeviceLink 声明需要的时钟接口与关闭结果类型，AppControl 传入同一实例并汇总结果。
- 异步结果的资源交付：拒收时由发送方释放；接收后由应用在处理或丢弃时交还（入站帧额度同此规则）。
- 关闭报告只报告实际结算，不报告“已请求”。

## 隐藏知识的归属

| 知识（inventory §3 簇） | 所有者 |
|---|---|
| IDC/IB 帧格式、端口、魔数、版本域、协议事实（3.1、3.9） | Protocol |
| IDC 失步拆连/跳帧、写 FIFO 配额、心跳与 ping、VConn 寿命、IB 批次与保活、握手时序（3.1） | DeviceLink |
| 三级租约、`selectionId`、恢复策略、连接槽、入站额度、模块实例、回合守卫、当前选台路由、单调时钟与关闭结果（3.2） | DeviceLink |
| mDNS 解析怪癖、子网窗口、扫描世代、候选合并（3.3） | DeviceLink |
| Android SSID/网络身份、组播锁、权限、接口选择（3.3、3.8） | Host 观察系统网络身份与链路变化；DeviceLink 只发布一次失效通知；AppControl 按既有规则断开并重扫；SSID 可缺失 |
| 遥控模式映射、点击路由、回中过渡、`InputSession`（3.4） | Remote |
| 震动绕过系统开关（3.4） | Host |
| 投屏端口、整数速率、轮询、控制帧解析、HTTP 供片、缓存引用计数（3.5） | Cast |
| 系统属性（3.6） | SystemProperties；报文编解码归 Protocol |
| ASR 会话（3.6） | TextCommand |
| RPM 流程、分页、安装结果、槽位、卸载令牌（3.7） | Apps |
| 历史格式、原子写、一次性提议、关闭尾写、IDC 补写（3.7） | History |
| 截屏版本门、请求关联、连拍、图片预算、保存（3.7） | Screenshot |
| 返回键、提示标识与确认、seek 乐观更新、页面访问身份、主线程解码（3.8） | AppControl（回合/提示/seek）、Host（返回键/图片解码/页面） |
| 固件与逆向事实（3.9） | 线事实归 Protocol；端口/扫描归 DeviceLink；投屏/应用/ASR 归各自领域；原始证据留在 `docs/re` |

每条隐藏知识归入其所在簇的模块；同一事实不在两个模块各存一份。

## 设计倾向

模块少而深，只为规格场景设计；不做插件机制、通用框架或预留扩展点，出现真实痛点再拆分。
