# Remote与持续输入契约

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


现行 Remote 位于 `:application`（包名 `app.tvlink.app`），包含 `RcController` 与 `InputSession`；DeviceLink 提供 IDC/IB 建连、会话观察与最终传输许可；宿主仅保留面板呈现、提示翻译以及震动适配。 [协议依据](../re/02-remote-control.md) · [IB 写入契约](connection.md#供remote使用的ib接口)

## 模块边界与装配

- `:remote` 依赖 `:connection`（及传递的 `:protocol` / `:coordination`），不反向依赖 `AppStore` 或 Compose。
- `AppViewModel` 构造 `RcController`（注入 `idcAccess`、`ibAccess`、`connectionChanges`、`permitsTarget` 及平台 `hasMotionSensor`）和 `ImeController`，并在 `AppStore` 共同关闭时调用二者的 `destroy` / `awaitStopped`。
- `RemoteFeature` 观察 `RcController.state` 中的 `currentApp` 与 `failure`，经 `permitsTarget(failure.selectionId)` 核对后输出用户提示，并转发语音文本动作给 `AsrTextService`。

## 模式、传感器门限与触控板语义

支持五种 `RemoteMode`，其中触控板按已确认的**「鼠标板 + 方向按钮」混合面板**实现；原 App 的手势滑动→方向键翻译器暂不采用。

| 模式 | IB 模式值 | 接纳条件与无 IB 行为 | UI 与输入表现 |
|---|---|---|---|
| `KEYPAD` | `CHANGETYPE_DEFAULT` (32) | 随时可切；无 IB 时本地完成切换，按键走 IDC 回退 | 方向键/功能键，不支持持续长按 |
| `TOUCHPAD` | `CHANGETYPE_DEFAULT` (32) | 随时可切；无 IB 时本地完成切换 | 上方鼠标板仅在 `isIbReady` 时响应拖动/点击，无 IB 时禁用触控区并提示需要 IB 通道，调用 `mouseMove`/`mouseClick` 返回 `STALE`；下方 6 个方向/确认/返回按钮继续走正常点击路由 |
| `WHEEL` | `CHANGETYPE_DEFAULT` (32) | 需要当前有效 IB 会话；无 IB 时 `setMode` 拒绝为 `UNAVAILABLE` 并保留原模式 | 相对鼠标方向盘，拖动发反向位移，单击发左键点击 |
| `JOYSTICK` | `CHANGETYPE_JOYSTICK` (1) | 需要当前有效 IB 会话；无 IB 时 `setMode` 拒绝为 `UNAVAILABLE` 并保留原模式 | 双摇杆连续轴快照 + 中心死区与松手回中 + 手柄按键 |
| `MOTION` | `CHANGETYPE_MOTIONPAD` (0) | 需要 `hasMotionSensor == true` 且当前 IB 有效；任一不满足时 `setMode` 拒绝为 `UNAVAILABLE`（`!hasMotionSensor` 时不写入 `CHANGETYPE` 且 `motion()` 直接返回 `UNAVAILABLE`） | Android 按实际硬件传感器可用性开放，Desktop 固定不可用；UI 禁用体感分段按钮与启动按钮 |

## 点击路由与连续输入流

- **上下文绑定**：`RemoteInputContext(selectionId, session, modeEpoch)` 固定目标、IB 会话和输入代际。换台、IB 重连、模式切换或进入后台都会封口旧流并递增 `modeEpoch`；UI `pointerInput` 与面板状态按 `input` 重建，不把旧手势带到新连接或新模式。
- **点击路由**：`keyClick` 优先走 IB（`isIbReady && (!key.needIb313 || (ib.version ?: 0) >= 313)`）；存在活跃 `InputSession` 时经 `InputSession.click(down, up)` 作为同批边沿排入当前流，否则通过独立 IB `writer` 发送 `[down, up]` 批次。无可用 IB 或版本低于 3.13 时，`androidVal != 0` 的按键经 `IdcWriter.writeCommand(OpCmdKey(key.androidVal, 0))` 回退 IDC（3 秒超时）；手柄键等 `androidVal == 0` 按键不回退 IDC，返回 `UNAVAILABLE`。
- **连续流与合并屏障 (`InputSession`)**：
  - 单写者有界队列（`CAPACITY = 64`），单次写入与排空时限为 3 秒（`WRITE_TIMEOUT_MILLIS = 3_000`）。
  - 相对位移 `Pointer(dx, dy)` 在最后一个未封口段内使用 `Math.addExact` 累加（溢出拒绝）；`Gamepad(axes)` 与 `Motion(kind, x, y, z)` 按类别保留最新完整快照。
  - 点击边沿（`click(down, up)` 成对在同一批写出）与手柄松手边沿（`release(axes)`）封住前面的采样段，保证边沿前后不跨段合并。
  - 发送节流间隔按 `InputSession` 自有的 `clock.now()` 计算：`POINTER` 40ms、`GAMEPAD` 40ms、`ACCEL` 50ms、`GYRO` 50ms。
  - 记录最后一次完整写出的四轴状态 `hasNonNeutralAxes`，停止时向 `RcController` 与 `awaitDrained()` 交付同一份 `InputSettlement(end, failure, hasNonNeutralAxes)`。

## 模式切换、失败结算与前后台收尾

- **切换序列化**：存在活跃流或 `clicksInFlight > 0` 时进入 `InputTransition`（`isModeChanging = true`），切换期间新的输入或 `setMode` 返回 `BUSY`。先排空旧流及在途独立点击，若 `hasNonNeutralAxes == true` 则在原 IB 写 `neutralGamepadCommand()`，再写入 `REQ_CHANGETYPE`，本地写出成功后才发布新 `mode`。
- **回中兜底**：必要回中无法在原 IB 与截止内完成时，调用 `IbAccess.reportInputLoss(ref)` 撤销该确切 IB 并结束过渡。
- **模式保留与失败分类**：
  - 健康 IB 上模式命令被拒或确定零帧（`NotWritten`）时退出过渡、保留当前已配置模式并恢复 `desiredMode`，允许用户重试；IB 实际掉线时保留 `desiredMode` 意图，待新 IB 建连时重新配置（完成前保持 `isIbReady = false`）。
  - 申请 `IbWriter` 遇到 `Busy` 时按输入完整性规则 `reportInputLoss(ref)` 并报告 `BUSY`；遇到 `Unavailable` 报告 `NOT_SENT` 且不额外撤销连接。
  - 连续流遇到 `NotWritten(QUEUE_FULL)` 时，采样帧按类别推进下一发送时间，成对点击保留未发送失败并继续排空后续边沿，必要回中丢失则结束流并 `reportInputLoss`。`SESSION_UNAVAILABLE`、超时、单 writer 撤销与非法批次结束当前流，部分写出或 `Unconfirmed` 由 Connection 撤销该确切 IB 并报告 `UNCONFIRMED`。
- **失败归属**：写入失败由统一结算路径按发起时的 `selectionId` 归属并核对 `permitsTarget`；同一次选台下 IB 先死仍可提示本次失败，换台、断开或关闭撤销目标许可后抑制旧提示。
- **前后台与离页**：页面 `DisposableEffect` 释放与 `onPause`（`setForeground(false)`）调用 `finishInput`，封口旧流并完成必要回中；回到前台刷新 `modeEpoch`，要求用户重新发起手势。

## IME 文本输入 (`ImeController`)

- 构造时订阅 IDC 的 `ID_IME_START_INPUT` 与 `ID_IME_FINISH_INPUT`，并随 `ConnectionChange` 清理旧会话。
- 仅接纳字符长度 `<= 16_384` 且 UTF-8 字节 `<= 16_384` 的提示、初始文本与输入更新；更换连接或新 `StartInput` 即撤销旧 `IdcWriter` 并取消后台发送任务。
- 同一输入会话通过单写者排空最新全量文本（`ImeTextChange(text, text.length)`，3 秒写超时），点击完成时在原会话写出 `ImeAction(-1)` 并关闭提示弹窗。

## 验证入口

- `:application:testAndroidHostTest`：覆盖 `InputSession` 合并/边沿/节流/回中/零帧分类、`ImeController` 长度与会话隔离、`RcControllerTest` 真实 IB 回环（并行首连、阻塞合并与回中、模式顺序、前后台收尾、部分写出、writer 预算压力与回中超时），以及 `RcControllerFailureTest` 可控夹具回归（含 `hasMotionSensor = false/true` 与无 IB 切入 `TOUCHPAD`）。
- `:androidApp:testDebugUnitTest`：`UiSilentFailureTest` 覆盖无连接点击提示与 `RemoteFeature` 对 `NOT_SENT` / `BUSY` / `UNCONFIRMED` 及撤销选台的提示翻译。
