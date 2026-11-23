# 模块、修改与反馈

这里描述当前编译依赖和实际反馈（各 Gradle 逻辑工程目录通过 [settings.gradle.kts](../../settings.gradle.kts) 映射到 `clients/`、`core/` 与 `features/`）。编译边界按消费者和需要隐藏的职责确定。AppStore 的参与范围由共同提交的需求决定。 [应用协作](application.md#参与条件) · [构建入口](../development.md#构建与提交)

## 所有权与实际编译图

每个领域集中自己的规则、私有业务状态、结果和资源。App只取得明确上下文及不可变view，不解释pending或业务工作步骤。领域无反向AppView依赖，不按全局rules/runtime/services横切所有功能。

| 工程 | 当前职责 | 允许的项目依赖 |
|---|---|---|
| protocol | 单一IDC/IB编码与阻塞传输 | 无 |
| coordination | ControlAccess/控制回合、时钟、CloseReport | 无 |
| connection | 目标拥有者、具体IDC/IB分支、IdcAccess/IbAccess与校验 | protocol、coordination |
| screenshot-api | 动作/view/图片读取和平台图片能力 | connection |
| screenshot | 截图完整业务及资源 | screenshot-api（传递取得实际使用的协议/coordination） |
| history-api | 历史view、存储契约及记录格式 | connection |
| history | 恢复提议、持久化顺序与关闭尾写 | history-api |
| apps-api | 应用管理动作、视图和字段接纳 | connection |
| apps | RPM 就绪、请求、分页、刷新、确认及发送资源 | apps-api |
| remote | 遥控模式控制、连续输入会话与 IME | connection |
| cast | 投屏控制通道、HTTP 零拷贝供片、选媒槽与媒体缓存引用计数 | connection |
| discovery | 设备扫描寿命、mDNS 解析、子网探测与 Wi‑Fi 路由状态机 | protocol |
| idc-business | 属性查询、ASR 与 Dongle 设置 | connection |
| provisioning | BLE 配网的分片、连接步骤与结果 | 无 |
| application | 目标/IDC/IB、History、Screenshot、Apps 与导航的回合及发布，连同已装配共享服务的统一关闭报告 | screenshot-api、history-api、apps-api 为 api，三个领域引擎为 implementation |
| shared | 纯 UI、薄 `AppViewModel` 装配与平台 actual | application、cast、connection、discovery、remote、idc-business 为 api，coordination 为 implementation，Android 适配器依赖 provisioning |
| androidApp / desktopApp | 平台启动/生命周期 | shared及各自平台依赖 |

Screenshot、History 和 Apps 的 API 与引擎分开编译。UI 从 application 获得动作和只读视图，应用承担引擎装配和协作。平台能力由实际消费者定义，Android 和 Desktop 提供具体适配器。

IDC、IB 共享各自的单一传输实现。Connection 拥有会话和恢复，消费者从 AppStore 取得各分支的访问接口。Cast 与 mDNS 已分别迁入 `:cast` 与 `:discovery`；后续边界由具体局部修改和需要隐藏的职责决定。

## 普通修改的材料与实证

| 修改 | 需要理解 | 不应要求理解 |
|---|---|---|
| 截图截止/连拍完成 | Screenshot契约、实现/测试、截图回显 | AppStore执行步骤、Apps、Connection恢复政策 |
| 图片保存目的地 | ScreenshotImages读取/结果契约、对应平台适配器 | 截图帧表与目标选择 |
| 共享探活资格/预算 | IdcAccess/Connection、协议活性与消费者测试 | 页面实现 |
| Apps分页/刷新 | Apps契约、所属实现/反馈、RPM分页语义 | AppStore或其他领域pending |
| 输入死区/节流 | Remote契约、流规则、IB样本语义 | Store应用状态、Connection重连 |

截图截止已纳入 `:screenshot:test`。Apps 的刷新修正已由[现行契约与回归](apps.md#迁移范围和反馈)承接。Remote 的节流修正在 `InputSessionTest` 用可控时钟单独复现和核对，只涉及 `remote` 模块中的输入流和测试。

不限制代理只能阅读固定数量文件；应让领域本身在有限范围内可理解/可检验。若普通修改需要读取App隐藏进度、复制对方状态或增加协调器，先登记接口缺口并重新设计，不用旁路满足表格。

## 运行反馈与成本

| 入口 | 检查内容 | 使用时机 |
|---|---|---|
| `:screenshot:test` | 从动作/协作接口检查view、来源、截止及资源 | 普通截图政策修改；不编译应用/UI |
| `:protocol:test :connection:test` | IDC／IB 编解码、真实回环写入、ACK、来源、FIFO与交付/释放额度 | 协议、写入、绑定或探活契约变化 |
| `:history:test` | 晚读取、一次性恢复、串行存储/取消额度与关闭尾写 | 历史政策修改；不编译App/UI |
| `:apps:test` | RPM 就绪、分页、刷新、确认、旧来源及关闭 | 应用管理业务修改 |
| `:remote:test :idc-business:test` | 模式/传感器门限、输入顺序、回环控制与 IME；ASR 回环发送与 Dongle 设置应答解析 | 遥控模式、持续输入、IME 或 IDC 服务修改 |
| `:discovery:test` | mDNS 解析与异源过滤、有界子网探测、`stop`/重启竞态、Wi‑Fi 换网失效与前缀上限 | 发现扫描、mDNS、子网探测或路由状态机修改 |
| `:cast:test` | 投屏控制通道帧长/轮询、HTTP 零拷贝/Range/416/限额、选媒槽、建连/停止并发与伴随封面生命周期 | 投屏状态、选媒槽、控制协议或 HTTP 供片修改 |
| `:provisioning:test` | 假 GATT 与时钟核对配网订阅、写入、超时、重试和释放 | BLE 配对顺序或凭据分片修改 |
| `:application:test` | 发布后执行、换台一致快照、队列压力、截止报告和迟到结算 | 应用提交、交付或关闭契约变化 |
| `:shared:desktopTest` | 薄 `AppViewModel` 状态流与单调 `AppNotice` 装配、遥控提示翻译与平台存储/清理 | 共享 UI、ViewModel 装配或连接消费者修改 |
| `checkDomainContracts` | UI、应用及领域的真实正反编译用例 | 编译边界/公开接口变化和完整check |
| `checkArchitecture` | 实际跨项目依赖、Android与协议反向导入 | 工程依赖变化和完整check |
| `check`及双端构建 | 所有测试、ktlint、detekt、lint及装配 | 完成跨模块任务 |

模块测试使用真实ControlLoop检查错回合与update重用，不把guard换成恒通过fake。可控IdcAccess用于业务时序，真实回环另核对相同发送/回显/撤销承诺；不把fake成功当真实传输成功。

编译用例使用当前 Kotlin 编译器及消费者实际 classpath。UI 可读取 Screenshot、History 和 Apps 的视图以及 `Discovery.state` / `CastFeature.state`，应用可装配三个引擎并取得 `IdcAccess` 和 `IbAccess`。反例核对 UI 引用引擎或内部类（`Mdns`、`FoundDevice.scanId`、`CastController`、`MediaHttpServer`）、读取私有状态、外部消费者取得原生 IDC 连接，以及领域反向引用 AppView 的拒绝诊断。用例定义集中在根构建的 `checkDomainContracts`（当前共 21 项）。

不建设完整字节码角色检查器、公共签名快照平台或通用 OwnerPool 来承载域间协调。源码 import 检查只报告它确实覆盖的规则；不能声称其识别任意全限定绕路。依赖图检查曾误判 KMP 自依赖，现只检查跨项目边；真实非法消费者仍由编译 fixture 拒绝。

完整编译 fixture 有额外成本，所以仅接入共享 check；普通领域修改先跑独立 `:module:test`。构建缓存/UP-TO-DATE与实际新执行分别记录，不重复全套测试来增加通过次数。测试断言公开可观察行为，不冻结 private 表、work 枚举或方法拆分。

## 接口可以被推翻

声明改动属于内部政策、页面动作/view，还是模块协作契约。跨模块调整同时给出旧承诺、新承诺、拥有者、消费者、反馈与迁移；消费者和检查随契约在同一差异内改变。

若检查迫使增加无实际职责的参数/层，先评估规则。当前Screenshot的关闭截止观察必须独立于被堵塞的图像worker，局部调度注入抑制由不返回worker的实际测试约束；旧协议布尔字段保留命名的局部抑制避免仅为类型解析风格改名破坏全部消费者。没有全局关闭质量规则。

通用 owner 三方确认协议不再作为架构设计方案，替代约束和失败范围见[生命周期](lifecycle.md)。后续真实独立恢复需要可以重开契约；不能为了沉没成本维护不必要公共接口，也不能仅改断言让坏接口通过。

## 独立审查

新上下文只获得任务/用户纠正、相关契约及旧/新差异、实际差异、执行证据和未决问题。使用任务开始时的工作区作为比较点，避免把此前未提交的文档清理冒充本轮实现差异。

审查分别判断标准与任务契约，不继承作者长篇辩护或预期结论。发现项注明实现违约、设计缺陷、证据缺口或范围变化。修复后以实际新差异和重跑证据复核；审查通过不表示用户确认整套架构或未覆盖领域完成。
