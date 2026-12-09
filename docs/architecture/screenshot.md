# Screenshot 接口

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


状态：唯一业务状态、请求关联、截止和图片资源由 `screenshot` 拥有；UI 动作、视图与图片读取能力位于 `screenshot-api`。应用协作与编译隔离分别见[application](application.md)及[修改反馈](change-feedback.md)，报文与版本依据见[截图协议](../re/04-local-projection-screenshot.md)。

## 使用入口

```kotlin
sealed interface ScreenshotAction {
    data class Capture(val expectedSelectionId: Long) : ScreenshotAction
    data class Burst(val expectedSelectionId: Long) : ScreenshotAction
    data class Save(val image: ImageRef) : ScreenshotAction
    data class Cancel(val operationId: Long) : ScreenshotAction
}
```

页面通过AppStore提交动作；Accepted仅表示入队。当前固定1280×720、JPEG q90，Burst为5帧、间隔300ms；这是TVLink政策，原App的数量见RE材料。不保留未实现的CaptureOptions/BurstOptions签名。

ScreenshotView只有availability、capture、latest、save和lastRejection。availability为NO_CONNECTION/UNSUPPORTED/UNKNOWN/AVAILABLE：按本次IdcContext的会话及rcsVersion判断。低于RE门限明确拒绝；未知不声称支持，允许用户明确尝试；重连重新推导，不沿用旧版本。AVAILABLE表示通过客户端版本门，不保证电视实际响应。

CaptureProgress为Idle、Running、Finished。Running带operationId、原SelectedTarget、planned、received；第一帧不解除忙状态。Finished带同一身份/来源、四类互斥计数及结束原因：

| CaptureFrameSummary | 确定程度 |
|---|---|
| received | 匹配应答已被本地接纳为图片，不保证每个平台呈现成功 |
| notWritten | 尚未调用写入，或传输明确NotWritten |
| imageUnavailable | 匹配应答存在，但图片为空、不可解码或不能接纳 |
| unconfirmed | 已写但无图、部分写失败、取消时仍未结算等其余结果 |

计数非负且合计planned（1或5）。结束原因为ALL_FRAMES_SETTLED、DEADLINE_EXCEEDED、CANCELLED、TARGET_CHANGED、CONNECTION_ENDED、CLOSED。全部结算不等于全部有图；有部分图片不覆盖超时/取消原因。后来的旧应答不倒写Finished或新操作。

latest为ScreenshotImage(ref, source)，不含JPEG。最近图片跨换台保留，页面标注原设备/先前连接，不冒充新电视画面。SaveProgress与capture独立，结果为Saved(message)/Failed(reason)/Unconfirmed；换台或新图不能把指定保存A替换为B。

lastRejection为有限枚举，包括忙、不可用、低版本、目标已变、缓存不足、请求ID耗尽、旧资源仍结束、保存忙、图片失效/忙。它表示最近拒绝，应用级瞬态提示由 AppViewModel 的单调序号 AppNotice 统一发布。

## 应用协作

```kotlin
class Screenshot(/* ControlAccess, IdcAccess, clock, ScreenshotImages, emit, ... */) {
    val initialView: ScreenshotView
    fun handle(context: IdcContext, input: ScreenshotInput, time: Long): ScreenshotUpdate
    fun afterCommit(update: ScreenshotUpdate)
    fun acquireImage(ref: ImageRef): ImageReadAdmission
    suspend fun close(deadline: Long): CloseReport
}
```

handle与afterCommit必须位于同一应用ControlLoop的串行回合。Update绑定本模块/本回合，后续handle前必须afterCommit；afterCommit幂等，只调度后台工作。业务状态、帧表和工作项不出模块，旧view不可变。App只路由截图输入，不拆解packet或解释帧进度。

ScreenshotInput公开Action/ContextChanged/Closing；应答、解码、写入、计时与保存结果只有引擎内部能构造。构造时安装固定截图订阅，不在reader处理图像。emit返回是否已接纳；拒绝或丢弃时由Screenshot.discard释放输入携带资源，不依赖停止后的Store。物理交付额度释放与业务完成是两回事。

接纳动作时校验expectedSelectionId并固定目标/session/writer。每帧只使用该writer，不重查当前电视。同一IDC会话的真实cmdReqID在1至Int.MAX_VALUE内不复用；Burst接纳前预留完整ID范围，耗尽拒绝整次，不强制重建共享IDC。匹配键为具体session加真实回显ID；本地operationId不能补造线上身份。

允许应答先于Written；重复不重复计数；较大的帧号更新latest后，较小晚回仅结算计数。writer按帧顺序等待实际写入结算，不能把send入队当Written。新目标或同目标IDC替换在同一个截图转换中终结旧操作。

## 截止、资源与保存

deadline携带operationId；旧计时不结束新操作。默认单次10秒、连拍20秒，从接纳动作回合的单调时间起算；全帧结算可提前结束。取消/终结同步撤销writer，再发布结果；已获传输许可的字节不能回收。

超时只结束本操作，再通过IdcAccess.suspectUnresponsive报告捕获的session。Connection合并探活并决定恢复；截图不直接关闭当前连接，也不自动重放请求。

| 资源政策 | 实际约束 |
|---|---|
| 截取 | 一个业务操作，最多2组未真正停止的截取worker；第三次拒绝为RETIRING |
| 图片 | 原始待解码与缓存合计8MiB；持有读取的旧图继续计量 |
| 读取 | 最多2个ImageRead，每个最多一个同时打开的流 |
| 保存 | 一个业务保存，原生worker未停止时仍占槽；额外退休计时组上限2 |
| 保存等待 | 从接纳起5秒；超时/取消显示Unconfirmed，不伪造原生释放 |

资源不足在接纳前拒绝，已取消但仍在解码的原始字节也参与此判断；匹配在途单帧无法接纳时只计imageUnavailable，其他帧继续原截止。解码在后台执行，不在控制回合调用平台代码。原生解码/保存不返回时，取消不归还其资源额度。原始图片释放后解除字节/回调引用；关闭既等待worker停止，也核对原始图、缓存及读取实际排空。

ImageRef为身份不透明引用，只有引擎登记的引用有效；伪造引用得到Expired。acquireImage只同步保留指定资源，不读取业务状态或做磁盘I/O。结果为Acquired(ImageRead)/Expired/Busy/Closed。ImageRead提供size、openStream、幂等close；关闭使已经打开的流不可读并解除释放回调。读取结束/页面失效由呈现端释放；最新图片替换不关闭已经交接的读取。

ScreenshotImages提供isDecodable(bytes)与挂起save(ImageRead)。平台只取得指定图，不访问Store/选台。Android与Desktop适配器必须各自核对解码/保存行为，纯fake不能证明原生兼容。

close先撤销资格/订阅，强制结束共享图片读取并取消任务；与应用使用同一绝对deadline。只有实际worker停止才Closed；否则Failed并保留原额度，awaitStopped等待迟到停止。当前关闭报告包含owner名称与未结算数量；完整应用关闭汇总见[生命周期](lifecycle.md)。

## 破坏性范围与反馈

删除旧ScreenshotService、ShotFeature、ShotUiState与JPEG事件消费；AppViewModel/页面一次迁为动作、view及ImageRead。IDC send新增结算、握手版本进入IdcContext、截图应答保留cmdReqID；报文格式不变。低版本从盲发改为明确拒绝，保存不再由页面直接取字节执行。无持久化截图缓存或用户数据迁移。

普通截止和完成政策由本模块实现、[截止契约](#截止资源与保存)和模块测试约束。App 只发布视图，Connection 只提供传输契约。

运行入口为`:application:testAndroidHostTest`，不编译AppStore/Apps/UI；真实传输适配另跑`:protocol:testAndroidHostTest :connection:testAndroidHostTest`，应用发布跑`:application:testAndroidHostTest`，共享回归与双端构建另行运行。测试涵盖乱序/重复/缺帧、旧结果/计时、同目标重连、应答先于Written、四类摘要、低/门限/未知版本、读/图像预算、不可解码、原生不返回、保存A与新图B、关闭与错误控制上下文。可控对端通过不升级为固件回显可靠或原生平台实测通过。
