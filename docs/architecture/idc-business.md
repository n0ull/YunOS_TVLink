# Properties、ASR与Dongle设置

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


SysPropService、AsrTextService 与 DongleSettingService 已进入独立的 `idc-business` 工程，包名为 `app.tvlink.device`。各服务在构造时安装固定的 IdcAccess 订阅，通过 StateFlow 提供反馈，经 destroy/awaitStopped 结算资源。

装配者经 `shared` 接入三个服务，为它们提供 IdcAccess 和已提交的 ConnectionChange。属性应答解码保留 `cmdReqID`，SysPropService 按会话和请求回显完成读取。同一会话内缺少匹配回显时以未确认结束，断开或换台会清除旧查询。调用者随 `protocol`、`idc-business` 和 `shared` 重编译。 [属性协议](../re/05-idc-modules.md)

页面经各服务自己的动作入口提交请求，并观察带来源的只读结果。应用提供已提交的连接上下文及限定 `IdcAccess`。各服务持有自己的业务状态、请求、失效和释放，装配者将收尾交给共同关闭。以下各节仅描述现行实现与验证范围。 [应用协作](application.md#独立拥有者的交接)

## Properties

- **入口与视图**：`SysPropService(idc, connection, dispatcher)` 暴露 `val state: StateFlow<PropertyQuery>`（`Idle` / `Loading` / `Unconfirmed` / `Result(key, value)`）与 `fun getProp(key: String, expectedSelectionId: Long): Boolean`。
- **校验与单飞**：仅提供只读查询；接纳前校验 `key` 非空白、字符长度与 UTF-8 字节数均 `<= 1024` 且不含 NUL，同时核对当前有效 `IdcSessionRef`、`expectedSelectionId` 与无在途请求（每次仅保留一个在途请求，不支持并发或本地取消入口）。
- **请求匹配与超时**：先预留绑定会话的 `IdcWriter`，随后发送带单调 `cmdReqID` 的 `SysPropReq`（写与等待应答共享 5 秒超时）；响应按当前绑定会话及确切 `cmdReqID` 匹配并交回原 `key`。连接切换或断开时经 `reconcile` 撤销在途请求并复位为 `Idle`；超时后以 `Unconfirmed` 结束。

## ASR文本指令

- **入口与视图**：`AsrTextService(idc, connection, dispatcher)` 订阅模块 `IdcModuleKey(MODULE_NAME)`（`MODULE_NAME = "com.yunos.tv.asr:etao"`），暴露 `val delivery: StateFlow<TextDelivery?>`（`TextDelivery(source, isSubmitted)`）与 `fun sendText(text: String, expectedSelectionId: Long): TextSubmission`（`ACCEPTED` / `BUSY` / `UNAVAILABLE` / `INVALID_INPUT`）。
- **校验与单飞**：接纳前检查文本非空白且字符长度与 UTF-8 字节数均 `<= 16_384`；一次只接纳一个发送任务（已有在途任务返回 `BUSY`），无当前在线模块返回 `UNAVAILABLE`。
- **三段发送与结算**：先在当前模块绑定会话预留单个 `IdcWriter`，在 5 秒总预算内依次经 `writeModule` 写出 `record_start` → 等待 `150ms` → `asr_streaming`（转义文本）→ 等待 `150ms` → `record_stop`。三步均本地 `Written` 且原模块仍在线才报告 `isSubmitted = true`（仅表示本地写出，不代表电视执行完成）；会话切换、模块下线或 `destroy()` 撤销 `writer` 并取消任务，清除过时 `delivery`。

## Dongle设置

- **入口与视图**：`DongleSettingService(idc, connection, clock, dispatcher)` 同时订阅 `IdcModuleKey(MODULE_NAME)` 与 `IdcModuleKey(MODULE_NAME, "immersive")`（`MODULE_NAME = "com.ali.ott.dongle.setting"`），暴露 `val view: StateFlow<View>`（`View(module, info, isSubmitted)`）、`adjustResolution(expected, index)`、`netDiagnosis(expected)`、`ask(expected, command)`、`confirm(id)` 与 `dismiss(id)`。
- **二次确认与单飞发送**：`DongleDisruption` 枚举限定 `REBOOT`、`FACTORY_RESET` 与 `RECONNECT`；`ask` 颁发绑定当前 `ModuleRef` 与 30 秒单调截止的单令牌 `DongleConfirmation`，超时、离页 `dismiss` 或上下文失效立即撤销。分辨率切换按已观察 `SysInfo.resolutions` 下标校验。最多仅一个本地发送任务在途（5 秒写超时），手动操作写出后通过 `View.isSubmitted` 报告本地提交事实；不设排队重放队列。
- **自动系统信息与观察解析**：模块初次切换上线通过 `hasInfoDemand` 自动合并请求一次 `getSysInfo`；收到的 `SysInfo` 载荷经 `parseResponse` 校验 `messageType == "SysInfo"` 且来源为当前绑定 `ModuleRef` 后更新 `View.info`，作为设备观察呈现而非完成某个请求。

## 生命周期与验证

- 三个服务均在构造时安装固定订阅并在 `connection` 变化时同步调用 `reconcile` 清理旧会话状态、撤销旧 `writer` 与在途任务；`AppStore` 关闭时由 `AppViewModel` 调用各自的 `destroy()` 与 `awaitStopped()` 结算。
- `:application:testAndroidHostTest` 覆盖 `AsrTextServiceTest`（模块名常量、JSON 编码与转义、真实回环 `sendText` 三段发送与 `ModuleRef` 收敛）与 `DongleSettingServiceTest`（模块名与 `SysInfo` 字段/非目标包过滤）；`:androidApp:testDebugUnitTest` 中的 `ModuleSubscriptionTest` 核对三者跨模块同选台并行订阅与断开清理。
