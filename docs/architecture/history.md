# History接口

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


History 持有一次启动读取、最近成功目标的持久化、串行写入、忘记记录和关闭尾写。当前电视和重连由 Connection 管理。

```kotlin
interface HistoryStorage {
    suspend fun load(): StoredTargetResult
    suspend fun replace(target: DeviceTarget?): StorageResult
}

class History(/* control, storage, clock, emit, dispatcher, watchdogDispatcher */) {
    val initialView: HistoryView
    fun handle(input: HistoryInput): HistoryUpdate
    fun afterCommit(update: HistoryUpdate)
    suspend fun close(deadline: Long): CloseReport
    suspend fun awaitStopped(): CloseReport
}
```

呈现/存储契约与 `TargetRecordCodec` 位于 `history-api`，引擎位于 `history` 且仅 `application` 以 `implementation` 依赖；UI 不能编译引用引擎。实际接口包括 `HistoryStorage.load` / `replace(target: DeviceTarget?)`、`StoredTargetResult`、`StorageResult` 与 `HistoryView(target, status, loadFailure)`。

`TargetRecordCodec` 编码的记录带 `schema="1"` 与 `DeviceTarget` 的 `ip`、`name`、`model`、`uuid`、`mac` 和 `projectionPort`，刻意省略运行期身份、通道凭据与模式字段；总长上限 8192 字节。
未知 schema、损坏或无法读取分别返回 `Unsupported` / `Corrupt` / `Failed`，不猜测能力；启动失败只显示原因，不阻塞手动连接/扫描。实际加载超时发布 `HistoryStatus.LOAD_FAILED` 和 `HistoryLoadFailure.TIMEOUT`；普通读取错误同属 `LOAD_FAILED`，不显示成保存 `UNCONFIRMED`。若过时读取仍占槽、阻塞较新的保存，保存不确定按 `HistoryStatus.UNCONFIRMED` 表达。
History 内部保存唯一状态，`HistoryUpdate.view` 公开 `HistoryView`（含最近目标、状态与加载错误）。存储读写最多一个在途；默认读取/写入预算各 2 秒，超时停止并隔离旧操作，不能并发写入。

Startup 在 App 建立后只触发一次 `HistoryInput.Load`。加载完成可通过 `HistoryUpdate.proposal` 提出 `RestoreProposal(loadId, target)`，没有直接调用 Connection 的权力。
提议在下一应用回合通过 `HistoryInput.ConfirmRestore(proposal)` 交回 `History.handle`，由 `HistoryUpdate.restore: DeviceTarget?` 返回一次性结果；`Remember` / `Forget` 或已消费使旧提议失效（返回 `null`），且该确认不再生成新的 `RestoreProposal`。App 再检查启动资格、Running 及有无已处理的手动选择/断开，不读取 `HistoryView` 判断业务有效性。手动意图先被 Store 处理后，晚提议不能接管。
先后以Store串行接纳为准，dispatch的Accepted只表示排队。提议不在后台重新查询当前电视，不在网络恢复/前台恢复时重新触发。
无历史时停留设备页，不自动扫描。历史地址是记忆的端点线索，不保证全局设备身份；正式握手和能力始终重新获取。

Connection 在当前选台首次任一 IDC/IB 被接纳后通过 `ConnectionUpdate.remember: DeviceTarget?` 给出目标记忆事实，应用以 `HistoryInput.Remember(target)` 交付给 History；重复接纳不重复保存，过时成功不能保存旧目标。
History规则串行安排replace，最多一个在途写和一份最新待写记录；多次更新合并成最新版本，不创建无界存储worker。
load期间已有较新Remember/Forget时，旧load结果不覆盖view也不产生恢复提议。写完成只确认其版本，不能把较旧记录重发布成最新。
执行层不自行挑选下一次写；存储结果经内部 `Finished` 输入回到 `History.handle` 后，规则决定是否写最新记录。

replace必须原子替换：成功后可读到完整记录，失败保留前一完整记录或明确报告不确定，不返回成功。存储只允许该串行拥有者写，不提供多写入者版本竞争接口。
同一App运行期的保存版本只用于排序/匹配，不把重启会归零的版本当永久存储CAS条件。
Forget显式清除持久化记录并撤销本轮启动恢复资格；主动Disconnect保留历史，但关闭本轮启动资格。下次启动仍可按历史策略尝试。
关闭尝试在共用deadline内完成已经接纳的最新保存/清除；未持久化必须Failed报告，不能把“已排队”显示成保存成功。
History.handle处理Closing时从自己的私有State捕获最新记录，形成固定本地尾写计划；App不传入view中的记录代替权威值。旧I/O须先真正结束，尾写不越过不确定的存储句柄。它不等待普通业务队列再选下一版本。
业务等待在关闭开始将 `HistoryView.status` 设为 `HistoryStatus.UNCONFIRMED`，最终持久化结果由 `CloseReport` 说明（未持久化或超时报告 `CloseReport.Failed("HistoryPersistence", 1)`）；尾写句柄/worker 也计入关闭回合，不能因为它叫清理就绕过截止时间。

反馈：慢启动读取后手动选台/断开、load与Forget/Remember交错、A写慢而B/C选择成功只最终保存C、原子失败、关闭deadline和旧存储槽未停不能重用。
验证存储介质的行为时使用各平台的实际文件入口。SharedPreferences 和桌面旧偏好用于旧键导入。

## 本次破坏性迁移与存储反馈

删除同步ConnectionHistory.load/save和SavedSelection，AppStore/AppViewModel改注入HistoryStorage；存储I/O不在控制回合或UI初始化路径执行。AppView新增HistoryView，AppStore内部消费一次性RestoreProposal；已处理手动选择/断开或Forget后不再启动恢复。ConnectionUpdate的remember事实只在本轮首次真实接纳时出现。

Android改用应用filesDir的AtomicFile；桌面改用`~/.tvlink/history.properties`，同目录临时文件fsync后ATOMIC_MOVE替换，文件系统不支持原子移动时明确失败。记录最大8192字节；读取、格式校验、未知schema和失败有独立结果。Android提交后回读核对完整记录。两端仅在没有新文件时读取原device-history键；旧记录的地址与显示/投屏端口被保留，mode、sid及运行期身份被丢弃，下一次真实接纳将写入新格式。Forget写入显式空记录，避免下次启动再次导入旧键。原旧键保留，回退旧版本仍可能看到旧值；不承诺双版本同时写入或自动回写。

存储操作只有一个实际worker，超时取消后未返回仍占槽；后续Remember/Forget最多保留一份最新意图。beginClose同步封住新的普通存储worker；已经接纳但尚未执行的记录交给尾写。关闭从私有最新记录捕获尾写，包括普通写已报告失败但尚未保存的记录。尾写不越过旧I/O，未持久化在最终CloseReport保留失败，不因资源停止改为Closed。

原子文件的线程保护由单一 History 拥有者提供。领域测试验证晚到读取、一次性恢复、B/C 合并、超时仍占槽、关闭尾写和未持久化失败；桌面与 Android 适配器亦已覆盖文件读写与终止尾写场景。 [AtomicFile 同步约定](https://developer.android.com/reference/android/util/AtomicFile)
