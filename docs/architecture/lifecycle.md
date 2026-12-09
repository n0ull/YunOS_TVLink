# 关闭、交付与资源归属

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


应用回合负责 Connection、History、Screenshot 和 Apps 的交付。应用关闭汇总这四个拥有者与已装配的七个共享服务。各拥有者仍负责本地撤销、资源上限与实际释放。

## 取舍与影响范围

已确立以拥有者内部的来源身份、有限资源表和幂等 `discard` 完成交接；不采用全局 `OwnerRef` / `OwnerChannel`、三方确认（`businessAck` / `localQuiescent` / `deliveryDrained`）或跨领域 `ownerEpoch` 复用协议。App 无需学习槽开启、三方确认与重启协议。

保留的约束是：接纳前占额度；撤销与最终许可共享短同步点；实际停止才归还；交付失败/丢弃释放原资源；旧结果不推进新业务；关闭采用同一绝对 deadline。它们分别由 Connection、Screenshot 及 AppStore 承担并通过真实竞争反馈核对，不可删减。

影响 application、change-feedback、Connection 与其余领域的生命周期引用。后续领域若需要独立故障恢复，先在所属模块定义具体状态、资源上限和终止输入，列出消费者与失败范围；不得恢复旧三方确认协议，也不能仅为通过检查另建协调层。

## 当前可运行的交付

AppStore有一条128项普通队列，公开动作满时同步Busy，不建立等待协程。领域的emit返回Boolean；true只表示输入已归应用队列，false时拥有者负责释放该输入。App在处理完或关闭丢弃已接纳输入时调用所属领域discard，不能反射拆包或查询私有pending。

业务完成、物理交付释放和资源实际停止分别判断。CommandObservation.close释放交付持有及对应帧额度，不意味着截图取得图片；Screenshot可以把有界复制后的原始图片转入自己的解码/缓存额度。所有权转移与拒绝路径幂等，不能两边都假定对方会释放。

关键结果遇到队列满时记录 ResultQueueFull 并触发应用故障关闭。关闭请求独立于普通队列，完成撤销步骤后由 `AppStore.closing` 发布关闭状态。这个政策接受整应用停止带来的可用性代价，省去跨领域的故障隔离和重启协议。

领域结果只携带所属session/operation等具体身份；应用只路由，不改成当前身份。迟到/重复结果由所属领域忽略或释放。每个生产者拥有有限资源/在途额度，不能用无界worker、等待者或无限结果缓存绕过应用队列。

Connection与Screenshot现有默认数值由各自契约维护，coordination不持有全局资源表。正常业务状态只在控制回合变化；资源资格可在物理死亡或关闭请求时即时撤销，避免业务队列尚未消费时继续发送。

## 关闭结果与单一截止

```kotlin
sealed interface CloseReport {
    data object Closed : CloseReport
    data class Failed(val owner: String, val unsettled: Int) : CloseReport
}
```

Closed 要求报告范围内的 worker、writer、读取、订阅、Socket 和交付实际结算，并履行 History 等持久化义务。拥有者按实际释放归还额度。Failed 提供拥有者和未结算数，截止时以仍待完成的关闭任务计数。

AppViewModel 在首次 `AppStore.start(stopServices)` 一次性交接 Remote、IME、Properties、DongleSettings、ASR、Cast 和 Discovery 的具名收尾动作。它们仍使用各自的 destroy 与 awaitStopped。无附加服务的装配者直接调用 `start()`。

用户退出、宿主最终清理和应用故障都进入 `requestClose()`。第一次请求封入口，将单调时间加 5 秒作为共同绝对截止，再逐个撤销当前选台和截图等资源资格。截止观察独立于撤销。请求返回同一份 Deferred。收尾作用域独立于等待者和 ViewModel。共享服务在撤销后即可并行收尾，控制回合终结四个领域的 pending 和队列交付后，这四个拥有者开始各自的 close(deadline)。控制循环自身的关闭任务等待控制协程退出。

`AppStore.closing` 在撤销许可后发布，独立于控制回合。report 是首次完整结果或独立 watchdog 在截止时给出的结果，也是 `requestClose().await()` 的返回值。截止报告先交付等待者，随后更新呈现状态。settlement 在全部收尾动作返回后记录最终结果。迟到成功可以更新 settlement，原 report 继续记录截止失败。未持久化的 History 记录或收尾异常保留为 Failed。关闭中的资源直到实际释放前仍占原额度。

## 双端宿主

- Desktop 的关闭按钮触发同一次应用收尾，等待 report 后退出窗口。截止或真实失败会带拥有者诊断退出，等待期间保留 UI。
- Android 使用 Activity 的 ViewModelStore，在 ViewModel 最终清理时启动异步收尾。Activity 释放组播锁，页面销毁负责 BLE 和传感器等原生资源。AppStore 在请求关闭时撤销配网页的 GATT 许可。Activity 销毁无需在主线程等待 report，返回到后台和配置变化沿用 Activity 生命周期。系统终止进程时，应用无法承诺异步收尾继续运行。有可用历史时，冷启动可恢复已提交记录。
- Cast 的已启动原生选择器尚未交付媒体时，关闭封住回调槽并丢弃迟到结果。已经开始的文件准备继续计入 Cast 收尾。媒体和封面缓存要在来源流关闭后才交接，复制或流关闭失败由创建者回收。缓存删除失败会封住新选媒，并在 Cast 关闭中报告失败。

## 迁移范围

应用和 UI 消费者改读 `AppStore.closing`，替换 `AppView` 的 isClosing、failure、closeReport 和公开的 closingDeadline。主机通过 `AppViewModel.requestClose()` 等待 AppStore 的同一结果，对外返回 Deferred。两个壳创建 ViewModel 并调用 `App(vm)`。Desktop 关窗从即时退出改成等报告或共同截止。Android 的主动返回仍由系统处理。Cast 缓存释放回调返回是否实际释放，封面适配器向 Cast 交付删除失败，双端实际声明随同迁移。存储格式与线上协议沿用现行版本。

## 各拥有者的资源结算职责

- Connection 负责源与世代核对、固定会话或模块的最终许可、有限候选及关闭中连接。物理死亡先撤销再交付。现有服务由 AppStore 装配到各自使用的访问接口。 [Connection 契约](connection.md)
- 业务领域：私有pending与资源分开，超时/取消结算自己的等待；副作用不自动重放。有限执行槽在关闭中继续占用，是否延后重试由该领域决定。
- History 的关闭尾写仅持久化自身状态，使用共同截止。双端存储适配器和实际运行范围见 [History](history.md#本次破坏性迁移与存储反馈)。
- 原生媒体/BLE/文件适配器：结果未交接时由桥释放，交接后由接收者释放。逻辑取消不提早复用无身份回调槽；共享应用结束后晚回自行释放。

宿主可保留尚未回调的原生选择器，前提是它的交付资格和共享资源已解除。持有 Socket、GATT、文件及普通 worker 的任务仍由实际拥有者负责结算。共享关闭报告的范围是已装配的共享拥有者，Android 原生资源销毁按各宿主入口取证。

这几项是具体领域持续承担的结算职责；软件可控回调、真实平台运行与电视固件证据分别记录，不将所有原生问题归为等待电视。

## 反馈与修订

普通模块修改先跑所属test。触及写入/关闭/交付时，同时跑实际适配器、受影响消费者、应用集成与项目check。受控依赖只验证控制逻辑；回环核对真实FIFO、阻塞关闭、请求回显与额度。

反馈针对公开契约：压力不无限创建资源，旧结果不能推进新操作，关闭后流不可读，取消后worker仍占槽，截止如实Failed。测试不冻结私有资源表形状，也不要求调用者实现通用owner握手。

Screenshot的截止观察器使用独立Default调度，而不是继承可能被阻塞的图像执行调度；这处局部InjectDispatcher抑制有不返回worker的截止测试约束。不在公共构造函数增加一组只为满足风格检查的配置。

本设计将故障恢复与资源结算权保留在各具体拥有者内部并接受可运行的有限反馈约束；新增需求必须给出真实失败路径、影响范围与迁移，不借通用抽象绕开拥有者边界。
