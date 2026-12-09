# Apps 接口

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


`apps-api`、`apps` 与 AppStore 构成现行产品路径。桌面隔离窗口已有 Apps 和本地对端的运行证据，真实电视 RPM 固件兼容性需结合目标设备内置 `appstore` 模块情况确定。
依赖仅为[IDC使用接口](connection.md)、单调时钟与[RPM协议事实](../re/05-idc-modules.md)。分页、就绪、请求匹配和刷新归Apps；应用不理解SYN或RPM包。

## 页面契约

apps-api提供AppsAction、AppsView、TvApp、操作结果及UninstallConfirmation。
动作是Refresh(expectedSelectionId)、Open(expectedSelectionId, packageName)、Install(expectedSelectionId, packageName, url)、AskUninstall(expectedSelectionId, packageName)、ConfirmUninstall(confirmationId)、DismissConfirmation(confirmationId)与Cancel(operationId)。
`isValidAppsAction`在AppStore入队前检查包名非空、无控制字符且UTF-8最多256字节；URL为无userinfo的http/https绝对地址，UTF-8最多8192字节。超限或非法返回INVALID_INPUT，不截断、不创建pending。

AppsView只提供来源、NO_CONNECTION/WAITING_FOR_MODULE/WAITING_FOR_SYSTEM_INFO/READY、应用列表、刷新状态、确认、有限操作结果与安装观察。空列表只有成功完成列表时表示电视返回空结果；它不证明模块缺失。
AppsRefresh为Idle、Running(operationId, isPreparing)、Finished(operationId, problem?)。刷新失败或中断保留上次完整列表；当前请求未完成的页不冒充完整缓存。操作与观察均保留确切来源，旧目标记录不得被展示成新目标的当前安装状态。
确认固定目标、包名及私有模块资格，一次使用，30秒过期；模块失效、目标或IDC变化均撤销。页面仅渲染令牌内容，不能自行保存包名后按确认时“当前电视”执行。
Cancel只停止本地等待与后续写资格；已写出的电视副作用可能继续，不宣称远端撤销。

## 应用协作与状态拥有者

```kotlin
class Apps(/* control, idc, clock, emit, dispatcher */) {
    val initialView: AppsView
    fun handle(context: IdcContext, input: AppsInput, time: Long, pageVisitId: Long?): AppsUpdate
    fun afterCommit(update: AppsUpdate)
    suspend fun close(deadline: Long): CloseReport
}
```

构造仅安装固定模块订阅，不发网络。AppsInput的执行事实只能由模块自身构造；应用只路由Action、ContextChanged及Closing。输入丢弃时必须由Apps.discard释放Payload，AppStore已在普通输入/关闭队列丢弃路径接线。
Apps在同一[应用控制回合](application.md)保存唯一业务状态；AppsUpdate只返回view与不透明提交工作。应用发布一次AppView后才调用afterCommit；worker只报告写结果/截止，不自行推进准备步骤。
RpmCodec集中编解码，AppsResources保留实际未结算写及定时任务；它们是私有具体拥有者，不构成公共Manager或通用运行框架。

pageVisitId是应用拥有的当前Apps页面资格，每回合与IDC上下文一起传入。相同visit幂等；重新组合、回前台不制造新visit。导航已由`AppStore.navigate(NavigationAction)`拥有：页面资格与选择/上下文在同一控制回合接纳，队列满时navigate返回BUSY且页面不变，不再由ViewModel先切页面再单独接纳。
页面先进入、IDC未就绪时保留一次读取需求；就绪前离页清除需求。已经开始的读取可完成缓存，离页不取消全局副作用。页面保持Apps时换台/重连，对新来源产生一次读取需求。
页面没有 `LaunchedEffect(getAppList)`，ViewModel 不在安装结果后调用刷新。页面访问资格由 `AppStore` 在控制回合统一传入 `Apps`，不额外保留页面转发层。

## 就绪、请求与分页

Apps按真实模块键订阅；name/category的独立身份由Connection维护。重复online保留实例与就绪状态；同键多个编号在线时先使用已选实例，失效后才选择其他实例并重新准备，不假设全局模块唯一。
刷新在有效IDC上先预留唯一列表/准备槽。模块缺失时在本次10秒总预算内唤醒一次并等待；上线后先请求系统信息，真实应答与本地写结算均到达后再读取列表。已经就绪的同实例直接读取。
唤醒不是成功，SYN由writeModule负责。无法准备时明确结束，其他模块/独立通道继续可用。

线上requestId在同IDC会话内不复用；每一步捕获ModuleRef、真实requestId和预期类型。模块编号复用后旧请求不继续，也不重放副作用。原生无标记迟包不能凭本地实例制造线上身份。
请求使用pageSize=100，跨页保持同一个requestId，按包名合并，后到同包信息覆盖先前信息。isFinished/isInterrupt为单调终结事实；isInterrupt优先报告中断。无匹配回显的页不得修改新列表。
最多1024应用；响应体最多256KiB，包名/显示名最多256 UTF-16单元、版本名128。字段或项数不合法时终结该读取，保留旧完整列表。请求ID耗尽明确拒绝，不复用ID或无限建立截止任务。

## 刷新、副作用与确定程度

同一来源只保留一个列表/准备请求。手动Refresh在进行中合并；包变化发生在请求期间记一次后续刷新，完成后再查一次。多个在途变化只合并一份需求。
没有可依赖事件身份时，相同包名/状态/正文不能作永久去重：前一刷新已经完成后，新到的同内容安装/卸载通知仍触发新请求。观察可以覆盖相同呈现值，不能据此丢掉读取需求。

Open/Install/Uninstall分别关联，最多8个副作用发送上下文。没有就绪实例时立即NotReady，不隐藏缓存并在恢复后重放。断线、模块失效或换台终结本地等待；超时可在发布后最佳努力报告该旧IDC疑似无响应，由Connection决定探活/恢复。
Written仅说明本地写完。安装result=2为DOWNLOAD_STARTED；result=0为ACKNOWLEDGED，均不表示安装完成。安装状态推送是来源明确的观察，不完成另一个新请求；INSTALLED/UNINSTALLED观察触发Apps内部刷新。打开/卸载的匹配成功应答可标为CONFIRMED，表示电视确认该请求。
结果保留8个在途及8个已结束记录；安装观察按包名保留最多32项。超时为结果未确认，本地取消不能显示成电视明确失败或取消成功。

## 资源与关闭

列表/准备占1个槽，副作用占8个槽；写入、排队、取消/关闭后仍未结算的真实写继续占额度。新请求在创建pending/worker前同步Busy；不把取消协程当原生写已停止。
刷新准备/列表共10秒，副作用应答10秒，确认30秒，均为工程政策。每个writer最多一次在途write，下一准备步骤必须等前次实际结算；早到应答只保留事实。
beginClose同步封住接纳、撤销订阅/writer/确认和定时任务；正在等原生写的worker等待真实结算。close使用AppStore共同的绝对deadline，未停报告Failed，awaitStopped继续等待实际释放。它不关闭共享IDC来掩盖局部取消。

## 迁移范围和反馈

破坏性范围：新增apps-api/apps编译工程、AppView.apps及AppStore动作/页面/关闭接线；删除shared/RpmService和旧请求ID丢弃解析；替换AppsScreen/ViewModel消费与集成夹具。消费者改用AppsAction/AppsView，删除页面直接刷新和成功回调后二次刷新；电视报文和历史存储格式不变，无用户数据转换。
相关依赖检查同步限制apps→apps-api、application实现依赖apps而只向UI导出apps-api。UI不能编译Apps引擎或读取私有pending；普通分页/刷新政策不改Store、Connection或UI动作形状。

`:application:testAndroidHostTest` 覆盖页面需求、准备与分页、旧请求和模块、操作应答、未处理与已处理的确认过期、失败路径保留后续刷新、在途额度及关闭。相同正文、无事件身份的终态通知在刷新结束后重新到达时，现行回归 `identicalUnidentifiedPackageChangesAfterACompletedRefreshCannotBeDiscarded` 要求重新读取。shared 另用真实 IDC 对端检验与设备设置并行消费；导航接纳由`application`的`appsNavigationPublishesItsLoadDemandInTheSameRevision`与队列压力回归覆盖。

独立审查涉及三个公开行为。未投递过期事件时仍核对绝对截止，见 `expiredConfirmationCannotBeUsedBeforeTheTimerInputIsProcessed`。页面和加载需求在同一版发布，见 `appsNavigationPublishesItsLoadDemandInTheSameRevision`。失败路径保留一次刷新，离页时撤销访问需求，见 `queuedPackageRefreshSurvivesAnInvalidPageAndWaitsForThePreviousWrite` 与 `leavingThePageClearsAPackageRefreshDemandWhileAListIsInFlight`。
