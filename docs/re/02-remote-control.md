# 02 遥控协议

来源：`com.yunos.tvhelper` v5.2.2 反编译（`jadx_out/sources/`）。本页维护 IB（InputBoost）协议、键码、触控板／方向盘／摇杆与 IDC 按键回退事实；IDC 基础帧格式见[01 报告](01-device-discovery.md#2-idc-协议基础与握手)，ASR 见[05 报告](05-idc-modules.md#2-asr语音文本转发vconn)。

> 原 App 另含体感（`PROTO_G_SENSOR=257` / `PROTO_GYRO_SENSOR=260`）与 IDC 远程输入法 Rinput（`10600`–`10900`），两者已移出 TVLink 产品范围（见[产品规格](../spec.md#5-非目标)），本页不再展开。

## 1. 双通道与按键路由

遥控指令有两条通道，由 `IbRc.sendKeyEventIf()` 按规则二选一：

| 通道 | 端口 | 用途 |
|---|---|---|
| **IB (InputBoost)** | TCP **3988** | 主通道：按键、鼠标、摇杆 |
| **IDC 主控通道** | TCP **13510** | 按键回退通道（`OpCmd_Key`，packetId **10500**） |

按键路由规则（`IbRc.sendKeyEventIf`）：

- **IB 分支**：`mAndroidVal == 0`（手柄键、魔键，仅走 IB）**或**（IB 可用 且（`!mNeedCheckIbVer` 或 `ibVersion >= 313`））→ 发 IB `PROTO_MOUSE`。
- **IDC 回退分支**：`mAndroidVal != 0` 且（IB 不可用 **或**（需版本校验 且 `ibVersion < 313`））→ 发 IDC `IdcRawPacket_OpCmd_Key(10500)`，体为 `int keyCode(Android 码) + int op(0=click, 1=down, 2=up)`（原 App 仅用 `click=0`）。
- 两者均不可用则丢弃。

## 2. IB 通道协议（InputBoost）

### 2.1 连接、握手与保活（`IB` / `IbConn`）

1. 向 `电视IP:3988` 建立 TCP 连接（原 App 超时 6s）。
2. 发送 `REQ_HELLO (1)`；电视回 `RSP_HELLO (0x10000001)`，body 为 JSON `{"ver":"x.xx","sid":n}`：
   - `sid` 经 JSON `getInt("sid")` 读取为**有符号 32 位整数**，负值原样参与上行 checksum 异或，不可限制为正数或缺失补 0。
   - 原 App 要求非空 `ver`；TVLink 允许未知 `ver` 继续握手属自身兼容政策。
   - `isAvailable` 由 `RSP_HELLO` 直接驱动；`RSP_MODULEINFO (264)` 在原 App 中无解析 handler。
3. 随后依次发送 `REQ_MODULEINFO (8)`（空 body）与 `REQ_CHANGETYPE (280)`（body `[%d]`：`DEFAULT=32`、`JOYSTICK=1`、`MOTIONPAD=0`）。
4. **保活**：hello 后 `10s` 发首包，此后每 `15s` 发 `REQ_KEEPALIVE (0)`，回包 `0x10000000`。
5. 电视端主动推送 `PROTO_CURRENTAPP (274)`，body 为 `{"cur_app":"..."}`（实测以 `\0` 结尾）。
6. 原 App 重连策略：首连失败不自动重连；已建立后断线 1s 起步、每 5s 重试（TVLink 统一收口为 5s→15s×2，见[产品规格](../spec.md#s5p0掉线与重连)）。

### 2.2 二进制帧格式（`IbPacket`）

20 字节大端头 + ASCII 文本 body（无加密）：

```text
[0..3]   int32 magicNum = 0x11228899 (287475865)
[4..7]   int32 size     = body 长度
[8..11]  int32 type     = 命令字
[12..15] int32 reserve  = 随机数（连接期生成）
[16..19] int32 checkSum = (size + reserve) XOR sid
[20..]   byte[size] body
```

**接收侧关键实测结论**：真机下行所有帧恒为 `reserve=0, checkSum=0`，**接收侧不得校验 checksum**，帧界仅校验 `magicNum` 与 `size` 范围（详见[设备验证记录](../history/device-validation-2026-07.md)）。

### 2.3 指令消息

| type | 名称 | body 格式 | 说明 |
|---|---|---|---|
| `263` | `PROTO_MOUSE` | `[evType,code,dx,dy,pressed]` | 按键：`[1, ibKey, 0, 0, down?1:0]`；鼠标左键：`[1,272,0,0,1]` + `[1,272,0,0,0]`；鼠标移动：`[2,0,dx,dy,0]`（相对像素位移，无归一化） |
| `296` | `PROTO_JOYSTICK` | `[{"axis":a,"value":v},...]` | 摇杆轴快照 |
| `280` | `REQ_CHANGETYPE` | `[mode]` | 切换输入模式 |
| `274` | `PROTO_CURRENTAPP` | `{"cur_app":"..."}` | 电视推送当前前台应用 |
| `0` / `1` / `8` | `keepalive` / `hello` / `moduleinfo` | 空 body | 链路管理 |
| `272` | `PROTO_MULTITOUCH` | `{"mt_pc":n,"mt_dt":[...]}` | 原 App 无 UI 调用方的预留包型；`272` 同时是 `PROTO_MOUSE` 中的鼠标左键码 `BTN_LEFT`，语义独立 |

## 3. 键值映射表

来源：`IbPublic.IbKey(ibVal, androidVal, needCheckIbVer)`、`RcUtil`。

| 按键 | IB 码 | Android 码 | 备注 |
|---|---|---|---|
| 上 / 下 / 左 / 右 | `103` / `108` / `105` / `106` | `19` / `20` / `21` / `22` | |
| OK (`ENTER`) | `28` | `23` | 需 IB ≥ 3.13 |
| 返回 (`ESC`) | `1` | `4` | 需 IB ≥ 3.13 |
| 菜单 (`MENU`) | `139` | `82` | 需 IB ≥ 3.13 |
| 主页 (`HOME`) | `172` | `3` | 需 IB ≥ 3.13 |
| 电源 (`POWER`) | `116` | `26` | 需 IB ≥ 3.13 |
| 音量− / + | `114` / `115` | `25` / `24` | 需 IB ≥ 3.13 |
| 魔键 (`MAGIC`) | `193` | `0` | 仅 IB |
| 手柄 A / B / X / Y | `306` / `305` / `307` / `304` | `0` | 仅 IB |
| 手柄 LT / LB / RT / RB | `310` / `308` / `311` / `309` | `0` | 仅 IB |
| 手柄 SELECT / START | `296` / `312` | `0` | 仅 IB |

手柄键码在原 App 中引用了 `SecExceptionCode` 混淆常量（非标准 Linux input-event 码），已核对真实整型值并与真机实测一致：A=`306`、B=`305`（非 304）、X=`307`、Y=`304`、LT=`310`（非 307）、LB=`308`、RT=`311`、RB=`309`、SELECT=`296`、START=`312`。

## 4. 触控板、方向盘与摇杆

- **原 App 触控板（`TouchpadView`）**：本质为手势→方向键翻译器（滑动超 80dp 触发方向键，`>=10000px/s` 连发 2 次；单击发 ENTER）。TVLink 不采用该手势翻译，改为真实鼠标板 + 方向键面板（见[产品规格](../spec.md#s8p0触控板手柄方向盘)）。
- **方向盘（`SteeringwheelView`）**：原 App 唯一真实鼠标模式——拖动发 `sendMouseMoveIf(-dx, -dy)`（方向取反，无归一化），单击发左键 down/up。
- **摇杆（`JoystickView` / `RcStickView`）**：
  - UI 归一化范围 `[-100, +100]`，`RcStickView` 死区阈值 `10`（变化 `>=10` 或回中触发）。
  - 轴号：左摇杆 `axis 0(X)` / `1(Y)`，右摇杆 `axis 2(X)` / `5(Y)`。
  - 值映射：`|v| < 5` → `128`；否则 `((v / 100) + 1) * 255 / 2`（`[-100, 100] → [0, 255]`，中点 `128`）。

## 5. 关键反编译出处

- `com/yunos/tvhelper/inputboost/biz/rc/IbRc.java`、`inputboost/api/IbPublic.java`、`inputboost/biz/IbBizBu.java`
- `com/yunos/tvhelper/inputboost/biz/main/{IB,comm/IbConn,packet/IbPacket,protocol/IbType}.java`
- `com/yunos/tvhelper/ui/rc/main/{RcUtil,rcpad/TouchpadView,rcpad/SteeringwheelView,rcpad/JoystickView,view/RcStickView}.java`
- `com/tmalltv/tv/lib/ali_tvidclib/packet/IdcRawPacket_OpCmd_Key.java`
