# TVLink 架构与契约

按任务进入所属领域的契约和源码。各契约仅记录唯一的现行设计与验证入口。各 Gradle 逻辑模块通过 [settings.gradle.kts](../settings.gradle.kts) 映射到 `clients/`、`core/` 与 `features/`。 [正常产品入口](../README.md#当前产品基准) · [协议证据](re/README.md)

## 设计目的与判断方式

可靠地控制Android/Desktop同一局域网中的YunOS设备。一次常见修改应能在所属模块和少量明确依赖内理解责任、完成改动，并由可运行反馈指出违反的承诺。
模块需要集中隐藏实际复杂性；缩短任务描述、限制阅读文件数不能代替模块深度。跨模块调整允许，但必须明确旧承诺、新承诺、拥有者、消费者和需要更新的反馈。
若实现必须绕接口、复制状态或增加协调层，应修订接口或领域划分，必要时推翻已经投入的方案。

用正常产品切片、实际差异和可运行反馈比较设计。形式化证明路线已终止，不再单独维护证明模型。

## 职责与阅读入口

普通修改从一行开始，沿实际调用阅读明确依赖。按变更选[运行反馈](architecture/change-feedback.md#运行反馈与成本)。

| 变更内容 | 拥有者与契约 | 源码起点 |
|---|---|---|
| 应用装配、导航、共同提交 | AppViewModel 以 StateFlow 暴露 `AppView` 与带单调序号的全局提示 `AppNotice` 并管理服务生命周期；AppStore 发布不可变应用快照并维护启动恢复资格。 [应用协作](architecture/application.md) | [AppViewModel](../clients/shared/src/jvmCommonMain/kotlin/app/tvlink/ui/AppViewModel.kt) · [AppStore](../core/application/src/main/kotlin/app/tvlink/application/AppStore.kt) |
| 选台、首连、重连、会话许可 | Connection 管理目标和 IDC／IB 的独立寿命。 [Connection](architecture/connection.md) | [DeviceSelection](../core/connection/src/main/kotlin/app/tvlink/device/DeviceSelection.kt) |
| IDC／IB 报文与阻塞传输 | protocol 管理线格式和传输。 [RE](re/README.md) · [I/O 契约](adr/0001-io-threading-model.md) | [IdcConnection](../core/protocol/src/main/kotlin/app/tvlink/proto/idc/IdcConnection.kt) · [IbChannel](../core/protocol/src/main/kotlin/app/tvlink/proto/ib/IbChannel.kt) |
| 遥控模式、连续输入、文字输入 | remote 持有模式控制、输入流与 IME，shared 保留提示翻译与 UI。 [Remote](architecture/remote.md) | [RcController](../features/remote/src/main/kotlin/app/tvlink/device/RcController.kt) · [InputSession](../features/remote/src/main/kotlin/app/tvlink/device/InputSession.kt) · [ImeController](../features/remote/src/main/kotlin/app/tvlink/device/ImeController.kt) |
| 投屏控制、媒体替换和 HTTP 供片 | cast 持有 CastFeature、CastPicker、控制通道、HTTP 供片与媒体缓存引用计数；shared 仅保留页面收集与平台选媒桥接。 [Cast](architecture/cast.md) | [CastFeature](../features/cast/src/main/kotlin/app/tvlink/cast/CastFeature.kt) |
| 原生选媒与缓存交接 | 平台适配器向 Cast 交付准备结果。 [平台媒体](architecture/media-access.md) | [Android 选媒](../clients/shared/src/androidMain/kotlin/app/tvlink/ui/widgets/PlatformPicker.android.kt) · [桌面选媒](../clients/shared/src/desktopMain/kotlin/app/tvlink/ui/widgets/PlatformPicker.desktop.kt) |
| 截图期限、请求关联、保存交接 | Screenshot 管理请求、图片和读取额度。 [Screenshot](architecture/screenshot.md) | [Screenshot](../features/screenshot/src/main/kotlin/app/tvlink/screenshot/Screenshot.kt) |
| 应用操作、RPM 就绪、分页和刷新 | Apps 管理请求和设备观察。 [Apps](architecture/apps.md) | [Apps](../features/apps/src/main/kotlin/app/tvlink/apps/Apps.kt) |
| 属性查询、ASR、Dongle 设置 | 各 IDC 业务持有自己的请求和观察。 [IDC 业务](architecture/idc-business.md) | [idc-business](../features/idc-business/src/main/kotlin/app/tvlink/device/) |
| 扫描、候选与解析 | discovery 持有扫描寿命、mDNS 解析与 Wi‑Fi 路由状态机，向选台入口交付解析后的候选。 [Discovery](architecture/discovery.md) | [Discovery](../features/discovery/src/main/kotlin/app/tvlink/discovery/Discovery.kt) |
| 历史和启动恢复 | History 处理一次恢复提议、原子存储和尾写。 [History](architecture/history.md) | [History](../features/history/src/main/kotlin/app/tvlink/history/History.kt) |
| BLE 配网 | Provisioning 管理配网序列，Android 桥持有原生扫描与 GATT。 [Provisioning](architecture/provisioning.md) | [Provisioning](../features/provisioning/src/main/kotlin/app/tvlink/dongle/Provisioning.kt) · [DongleBlePairer](../clients/shared/src/androidMain/kotlin/app/tvlink/dongle/DongleBlePairer.kt) |
| 应用退出和资源交接 | AppStore 汇总关闭，实际资源由各拥有者结算。 [生命周期](architecture/lifecycle.md) | [AppStore.requestClose](../core/application/src/main/kotlin/app/tvlink/application/AppStore.kt) · [双端宿主](../README.md#当前产品基准) |

壳拥有平台实现与宿主生命周期；共享UI使用动作、只读view及明确交接的输入/读取句柄。平台能力按实际消费者注入。
协议模块负责具体编解码和阻塞传输，不拥有选台、页面或业务恢复政策；不增加通用Socket基类、Feature基类或Effect插件系统。

## 方案的核心约束

首版工程基线采用按域独立拥有状态与能力的分工：Cast 通过 `permitsTarget` 统一目标许可，各 IDC 业务通过 `IdcAccess` 隔离原生连接。

每个领域保有唯一权威业务状态。AppStore 串行提交需要在同一版呈现的跨模块事实，或必须共同接纳或撤销的应用资格。先提交不可变 AppView，再安排已接纳的外部工作。 [参与条件和参与表](architecture/application.md)

固定来源和最终许可足以保障正确性时，模块在自己的入口和寿命内推进业务。InputSession 持有键边沿、合并段和释放预留。应用提供页面、目标或关闭等约定的交接事实。

选台有独立selectionId；同IP重选也建立新身份。恢复连接不新建选台；attemptId、connectionId、operationId、模块实例和媒体引用各有寿命。
发现信息不能替代实际连接事实；没有可靠证据时不强行建立全局DeviceId。运行期身份不持久化、不复用。
所有选台入口并行首次尝试IDC/IB；能力独立开放，首连失败不自动重试。具体恢复和手动策略由Connection维护。
业务操作固定发起时的来源，不在晚回/执行时重新取“当前电视”。最终许可与同步撤销共享短同步点，I/O在锁外；已获许可的字节不承诺回收。

Android Wi-Fi 路由失效在同一应用回合撤销启动恢复资格并断开当前选台，同步撤销 `permitsTarget` 并退回设备页，不再在旧 `selectionId` 上保留半活选台或单独的原路由许可。 [应用协作](architecture/application.md#当前产品切片) · [Connection 目标许可](architecture/connection.md#独立资源的目标许可)

结果须区分入队、已写出、电视确认与来源明确的观察。真实回显能关联才完成请求；无ID歧义不能靠本地代际伪造解决。
资源、普通队列和等待者有界；关闭中仍计额度。共同关闭使用一个绝对deadline，失败如实报告并隔离，不能把取消Job说成已释放。
所有限额是各拥有者可修订的工程政策，不是电视协议事实。

## 迁移与审查

工作改变参与范围时，按动作写出需要共同提交的事实、对应消费者、迁移方式和可运行反馈。 [应用协作](architecture/application.md#参与条件)
局部变更使用所属模块反馈，契约变更同时核对编译边界和实际消费者。 [编译依赖](architecture/change-feedback.md#所有权与实际编译图) · [独立审查](architecture/change-feedback.md#独立审查)
