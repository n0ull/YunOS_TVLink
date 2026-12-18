# 02 遥控协议

方向键能用，音量键却没反应时，先核对遥控通道的版本，再看电视控制通道能否接手。下文以[原版应用](README.md#反编译来源)为依据。另见 [IDC 帧格式](01-device-discovery.md#2-idc-协议基础与握手)和[文本指令](05-idc-modules.md#2-asr语音文本转发vconn)。

> 原 App 的体感和 IDC 远程输入法 Rinput（`10600`–`10900`）均在 TVLink 的[非目标](../spec.md#5-非目标)之列。

## 1. 双通道与按键路由

原版应用在 `IbRc.sendKeyEventIf` 中决定按键走哪条连接。判断时先看[键值表](#3-键值映射表)里有没有对应的 Android 键码，再看 IB 是否能发送这个键。

| 按键 | IB 可用时 | IB 不可用时 |
|---|---|---|
| 没有 Android 键码，如手柄键、魔键 | 走 IB | 无法发送 |
| 有 Android 键码，不要求特定 IB 版本 | 走 IB | 回退 IDC |
| 有 Android 键码，要求检查 IB 版本 | 3.13 及以上走 IB，低于 3.13 回退 IDC | 回退 IDC |

原版用 `mAndroidVal == 0` 表示没有 Android 键码，`mNeedCheckIbVer` 标记需要检查版本的按键，版本号 3.13 对应整数 `313`。TVLink 在版本未知时的处理见 [S7](../spec.md#s7-遥控按键与长按)。

- **IB（InputBoost，TCP 3988）** 用 `PROTO_MOUSE` 发按键，也承载鼠标和摇杆输入。
- **IDC（TCP 13510）** 用 `OpCmd_Key`（10500）回退。报文体依次为两个整数，Android 键码和操作类型（0 单击、1 按下、2 松开）。原版只用单击。如果回退时 IDC 也不可用，原版丢弃该键。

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
6. 原 App 首连失败不自动重连，已建立后断线从 1 秒起步、每 5 秒重试。TVLink 对 IDC 和 IB 使用同一套有次数上限的[重连规则](../spec.md#s5-掉线与重连)。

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

在 [8 月 18 日实测的 IB 3.29 设备](../history/device-validation-2026-07.md)上，观察到的下行帧均为 `reserve=0, checkSum=0`。TVLink 接收时依据 `magicNum` 和 `size` 范围确定帧界，不按上行 checksum 规则拒绝这些下行帧。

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

除静音外，键码来自原版应用的 `IbPublic.IbKey(ibVal, androidVal, needCheckIbVer)` 和 `RcUtil`。静音键码来自独立的电视实测。

| 按键 | IB 码 | Android 码 | 备注 |
|---|---|---|---|
| 上 / 下 / 左 / 右 | `103` / `108` / `105` / `106` | `19` / `20` / `21` / `22` | |
| OK (`ENTER`) | `28` | `23` | 需 IB ≥ 3.13 |
| 返回 (`ESC`) | `1` | `4` | 需 IB ≥ 3.13 |
| 菜单 (`MENU`) | `139` | `82` | 需 IB ≥ 3.13 |
| 主页 (`HOME`) | `172` | `3` | 需 IB ≥ 3.13 |
| 电源 (`POWER`) | `116` | `26` | 需 IB ≥ 3.13 |
| 音量− / + | `114` / `115` | `25` / `24` | 需 IB ≥ 3.13 |
| 静音切换 | `113` | `164` | [真机实测](../history/device-validation-2026-07.md#12-月-14-日静音切换)，再按恢复原音量 |
| 魔键 (`MAGIC`) | `193` | `0` | 仅 IB |
| 手柄 A / B / X / Y | `306` / `305` / `307` / `304` | `0` | 仅 IB |
| 手柄 LT / LB / RT / RB | `310` / `308` / `311` / `309` | `0` | 仅 IB |
| 手柄 SELECT / START | `296` / `312` | `0` | 仅 IB |

原版应用用 `SecExceptionCode` 混淆常量表示手柄键码。表中的整数已与真机核对，不能套用标准 Linux input-event 键码。

## 4. 触控板、方向盘与摇杆

TVLink 的[触控板](../spec.md#s8-触控板与手柄)使用鼠标相对位移。查原版应用的鼠标报文时，应从方向盘视图追踪。

- **原版触控板（`TouchpadView`）** 把手势翻译成方向键，滑动超 80dp 触发，`>=10000px/s` 时连发 2 次，单击发 ENTER。
- **原版方向盘（`SteeringwheelView`，5.3.1 复核）** 是横屏游戏控制器，左侧 A/X，右侧 B/Y。空白区单击发鼠标左键按下和松开，拖动发与手指同向的相对位移（`263`）。[Android GestureDetector](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/GestureDetector.java) 传给 `onScroll` 的距离是上次坐标减去当前坐标。原版将其截为整数再取负，例如手指向右移动 10px，回调为 `-10`，发出的 X 位移为 `+10`。
  - 轮盘图像按加速度计 Y 轴读数旋转。另一路 `IbSensor.enable(null, false)` 启用横屏体感。传感器存在且通道可用时，通过 IB 发送加速度（`257`）和陀螺仪（`260`）三轴数据，每类发送间隔至少 50ms。电视端的游戏支持情况未经实机验证。
- **摇杆（`JoystickView` / `RcStickView`）**：
  - UI 归一化范围 `[-100, +100]`，`RcStickView` 死区阈值 `10`（变化 `>=10` 或回中触发）。
  - 轴号：左摇杆 `axis 0(X)` / `1(Y)`，右摇杆 `axis 2(X)` / `5(Y)`。
  - 值映射：`|v| < 5` → `128`；否则 `((v / 100) + 1) * 255 / 2`（`[-100, 100] → [0, 255]`，中点 `128`）。

## 5. 关键反编译出处

方向盘复核使用 `com.yunos.tvhelper` 5.3.1（`versionCode=2100500301`，APK SHA-256 为 `8b092745915a108404c3957f38facee1296d431674a0ca0697de2ee09d91c773`）。布局见 `res/layout/rc_steeringwheel{,_top,_bottom}.xml`，体感发送见 `com/yunos/tvhelper/inputboost/biz/sensor/IbSensor.java`。其余记录的来源见[反编译来源](README.md#反编译来源)。

- `com/yunos/tvhelper/inputboost/biz/rc/IbRc.java`、`inputboost/api/IbPublic.java`、`inputboost/biz/IbBizBu.java`
- `com/yunos/tvhelper/inputboost/biz/main/{IB,comm/IbConn,packet/IbPacket,protocol/IbType}.java`
- `com/yunos/tvhelper/ui/rc/main/{RcUtil,rcpad/TouchpadView,rcpad/SteeringwheelView,rcpad/JoystickView,view/RcStickView}.java`
- `com/tmalltv/tv/lib/ali_tvidclib/packet/IdcRawPacket_OpCmd_Key.java`
