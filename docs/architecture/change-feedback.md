# 模块、修改与反馈

这里描述当前编译依赖和实际反馈（五个 Gradle 逻辑工程通过 [settings.gradle.kts](../../settings.gradle.kts) 映射到 `clients/android`、`core/` 与 `acceptance/`）。编译边界按消费者和需要隐藏的职责确定。AppControl 的参与范围由共同提交的需求决定。 [应用协作](application.md#参与条件) · [构建入口](../development.md#构建与提交)

## 所有权与实际编译图

每个领域集中自己的规则、私有业务状态、结果和资源。App只取得明确上下文及不可变view，不解释pending或业务工作步骤。领域无反向AppView依赖，不按全局rules/runtime/services横切所有功能。

| 工程 | 当前职责 | 允许的项目依赖 |
|---|---|---|
| protocol | 单一 IDC/IB 编码与阻塞传输 | 无 |
| connection | 设备发现、选台、通道寿命、有效路由与写句柄 | protocol（implementation） |
| application | AppControl 串行回合与统一快照；遥控/投屏/截屏/应用/历史/ASR/系统属性领域所有者；产品契约（commonMain） | connection、protocol（均为 implementation） |
| androidApp | Android 入口、Compose 宿主（TvLinkHost）与平台服务实现 | application |
| acceptance | 平台替身与回环电视的产品级验收（仅经 createApp/TvLinkApp） | application |

UI（宿主与验收）从 application 获得动作和只读快照，应用承担领域装配和协作。平台能力由 PlatformServices 契约定义，Android 宿主提供具体适配器。

IDC、IB 共享各自的单一传输实现。DeviceLink（:connection）拥有会话和恢复，消费者经 AppControl 取得各分支的访问接口。后续边界由具体局部修改和需要隐藏的职责决定。

## 普通修改的材料与实证

| 修改 | 需要理解 | 不应要求理解 |
|---|---|---|
| 截图截止/连拍完成 | Screenshot契约、实现/测试、截图回显 | AppControl执行步骤、Apps、Connection恢复政策 |
| 图片保存目的地 | ScreenshotImages读取/结果契约、对应平台适配器 | 截图帧表与目标选择 |
| 共享探活资格/预算 | IdcAccess/Connection、协议活性与消费者测试 | 页面实现 |
| Apps分页/刷新 | Apps契约、所属实现/反馈、RPM分页语义 | AppStore或其他领域pending |
| 输入死区/节流 | Remote契约、流规则、IB样本语义 | Store应用状态、Connection重连 |

截图截止已纳入 `:application:testAndroidHostTest`。Apps 的刷新修正已由[现行契约与回归](apps.md#迁移范围和反馈)承接。Remote 的节流修正在 `InputSessionTest` 用可控时钟单独复现和核对，只涉及 `:application` 中的输入流和测试。

不限制代理只能阅读固定数量文件；应让领域本身在有限范围内可理解/可检验。若普通修改需要读取App隐藏进度、复制对方状态或增加协调器，先登记接口缺口并重新设计，不用旁路满足表格。

## 运行反馈与成本

| 入口 | 检查内容 | 使用时机 |
|---|---|---|
| `:protocol:testAndroidHostTest` | IDC/IB 编解码、真实回环写入、ACK 探活、来源、FIFO 与交付/释放额度 | 协议、写入、绑定或探活契约变化 |
| `:connection:testAndroidHostTest` | 选台/租约、双通道恢复、有效路由、mDNS 解析与异源过滤、有界子网探测、Wi‑Fi 换网失效 | 发现扫描、选台、通道寿命或有效路由修改 |
| `:application:testAndroidHostTest` | 各领域动作/快照、来源、截止及资源；RPM 就绪/分页/确认；发布后执行、换台一致快照、队列压力、截止报告和迟到结算 | 领域政策、应用提交、交付或关闭契约变化 |
| `:acceptance:testAndroidHostTest` | 经 createApp/TvLinkApp 的产品级回环验收（发现/连接/遥控/投屏/截屏/应用/设置全路径） | 用户路径、产品契约或装配变化 |
| `:androidApp:testDebugUnitTest` | TvLinkHostViewModel 状态流与单调提示装配、遥控提示翻译、平台存储/清理与截屏交接 | 宿主 UI、ViewModel 装配或连接消费者修改 |
| `checkDomainContracts` | UI、应用及领域的真实正反编译用例 | 编译边界/公开接口变化和完整check |
| `checkArchitecture` | 实际跨项目依赖、Android与协议反向导入 | 工程依赖变化和完整check |
| `check`及Android构建 | 所有测试、ktlint、detekt、lint及装配（`:androidApp:assembleDebug`） | 完成跨模块任务 |

模块测试使用真实ControlLoop检查错回合与update重用，不把guard换成恒通过fake。可控发现输入用于业务时序，真实回环另核对相同发送/回显/撤销承诺；不把fake成功当真实传输成功。

编译用例使用当前 Kotlin 编译器及消费者实际 classpath（宿主 debug 编译类路径、验收 `androidCompileClasspath` 与 application/connection/protocol 的 `androidCompileClasspath`）。正例核对宿主与验收均可装配 `PlatformServices`/`createApp`、执行 `TvLinkApp` 动作并读取 `AppSnapshot` 全部领域视图，且 `:application` 可访问 DeviceLink/Protocol 类型、`:connection` 可访问 Protocol 类型、`:protocol` 具备协程基础依赖；反例核对宿主/验收直接引用 `:connection`（DeviceSelection/SocketDiscovery/EffectiveRoute）或 `:protocol`（IdcTransport/IdcCodec/IbTransport）、直接构造内部实现（NoticeQueue/ControlLoop/CastController/CastFeature/MediaHttpServer/ScreenshotService/AppsService/RcController），以及 `:connection`/`:protocol` 反向引用 `AppSnapshot` 的精确拒绝诊断（`unresolved reference` / `cannot access 'class ...'`）。用例定义集中在根构建的 `checkDomainContracts`（当前共 25 项：8 正例 + 17 反例）。

不建设完整字节码角色检查器、公共签名快照平台或通用 OwnerPool 来承载域间协调。源码 import 检查只报告它确实覆盖的规则；不能声称其识别任意全限定绕路。依赖图检查曾误判 KMP 自依赖，现只检查跨项目边；真实非法消费者仍由编译 fixture 拒绝。

完整编译 fixture 有额外成本，所以仅接入共享 check；普通领域修改先跑所属模块本地单测（KMP 模块 `:module:testAndroidHostTest`、宿主 `:androidApp:testDebugUnitTest`）。构建缓存/UP-TO-DATE与实际新执行分别记录，不重复全套测试来增加通过次数。测试断言公开可观察行为，不冻结 private 表、work 枚举或方法拆分。

## 接口可以被推翻

声明改动属于内部政策、页面动作/view，还是模块协作契约。跨模块调整同时给出旧承诺、新承诺、拥有者、消费者、反馈与迁移；消费者和检查随契约在同一差异内改变。

若检查迫使增加无实际职责的参数/层，先评估规则。当前Screenshot的关闭截止观察必须独立于被堵塞的图像worker，局部调度注入抑制由不返回worker的实际测试约束；旧协议布尔字段保留命名的局部抑制避免仅为类型解析风格改名破坏全部消费者。没有全局关闭质量规则。

通用 owner 三方确认协议不再作为架构设计方案，替代约束和失败范围见[生命周期](lifecycle.md)。后续真实独立恢复需要可以重开契约；不能为了沉没成本维护不必要公共接口，也不能仅改断言让坏接口通过。

## 独立审查

新上下文只获得任务/用户纠正、相关契约及旧/新差异、实际差异、执行证据和未决问题。使用任务开始时的工作区作为比较点，避免把此前未提交的文档清理冒充本轮实现差异。

审查分别判断标准与任务契约，不继承作者长篇辩护或预期结论。发现项注明实现违约、设计缺陷、证据缺口或范围变化。修复后以实际新差异和重跑证据复核；审查通过不表示用户确认整套架构或未覆盖领域完成。
