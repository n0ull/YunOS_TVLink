# 05 IDC 业务模块与 Cmd 直发包

[IDC 登录](01-device-discovery.md#2-idc-协议基础与握手)成功后，[原版应用](README.md#反编译来源)可以直接发送系统属性查询和[截屏命令](04-local-projection-screenshot.md#5-电视截屏走-idc-命令通道)。应用管理（RPM）和文本指令（ASR）还要等电视广播对应模块，再通过 IDC 上的虚拟连接（VConn）收发消息。因此属性查询成功不能证明电视支持应用管理。

> 原 App 另含云端相关的 `remoteaccount`、`immersive`、魔投设置（`com.ali.ott.dongle.setting`）与 BLE 配网，均不在 TVLink 范围内（见[产品规格](../spec.md#5-非目标)），本页不再展开。

## 1. RPM（远程应用管理，VConn）

IDC 模块线上名为 **`com.yunos.idc.appstore`**（`IdcConstant`、`RpmObserver`；注意 Java 包名 `com.yunos.tv.appstore.idc.datapacket` 不是线上模块名）。全部命令经 IDC VConn 传输。

### 启用流程（`RpmObserver` / `IdcRemoteModule`）

1. **唤醒**：发送 `Cmd_LaunchSth (20400)` 启动服务 `yunos.appstore.startprocessservice`（`launch_type=1`）。
2. **等待上线**：监听电视广播 `ModuleAvailability (20000)`，体含 `m_name`、`m_ver`、`m_extprop`、`m_id`、`isOnline`。
3. **建立 VConn**：模块上线后发送 `VConnSyn`（`{"mid":m_id}`）。
4. **确认就绪**：发送 `GetSystemInfo (40)`，收到 `SystemInfo (41)` 后才可操作。

**怎样识别同一个模块？** 名称和类别共同决定模块身份。只有 `m_name` 是同时包含 `name` 和 `category` 的 JSON 对象时，才分别读取这两个值。其他情况保留完整字符串。例如 `com.yunos.tv.asr:etao` 中的冒号是名称的一部分。依据见 `IDC.parseModuleKeyFromFullName` 和 `IdcModuleKey`。

### VConn 帧格式与命令表

外层由 `IdcPacket_VConnData` 封装（长度前缀 `{"mid":N}` + payload）；内层 RPM payload 为 **8 字节大端头** `int32 packetId + int32 requestId` + JSON body（`AbsIdcDataPacket`），响应按 `requestId` 关联。`RpmVConn.onRecvPacket` 处理的响应包 ID 为 `3/5/8/9/12/15/21/41`。

| 请求包（ID） | 参数 | 用途 |
|---|---|---|
| `GetSystemInfo (40)` | 空 JSON | 取系统信息，兼作 RPM 就绪门（应答 `41`） |
| `GetListRequest (4)` | `pageSize`（原 App 默认 10） | 分页获取应用列表（应答 `5`，跨页保持同 `requestId` 直到 `isFinished \|\| isInterrupt`） |
| `GetAppInfoRequest (2)` | `packageName`、`iconType`（`JPEG`/`PNG`） | 应用详情（应答 `3`） |
| `InstallRequest (7)` | byUrl：`packageName`、`apkUrl`、`appName`、`iconUrl`、`apkSize`(String)；byPackage：`packageName`、`versionNeeded`(int) | 推装 APK：只把 URL 交给电视自行下载（应答 `8`） |
| `UninstallRequest (11)` | `packageName` | 卸载应用（应答 `12`） |
| `OpenAppRequest (14)` | `uri` 或 `packageName` | 远程打开应用（应答 `15`） |
| `UpdateRequest (20)` / `InstallCancelRequest (10)` / `ContinueDownloadRequest (21)` | `packageName` / 空体 | 更新、取消、续传（注意 `21` 与 `UpdateResponse` 撞号，按方向消歧；常量 `ID_CONTINUE_DOWNLOAD=24` 为死常量） |

### 线上怪癖与兼容性边界

- `InstallResponse (8)` 的 `result == 2` 表示**下载已开始**（非已安装）。安装进度与终态通过 `AppStatus (9)` 异步推送：`{"appInfo":{...},"appStatus":N,"errorCode":N}`，常用枚举 `INSTALLING=2`、`DOWNLOAD_PROGRESS=10`、`INSTALLED=18`、`INSTALL_FAILED=20`、`UNINSTALLED=22`。
- `GetListResponse (5)` 的 `apps` 字段在**单应用场景是 JSON 对象而非数组**（需兼容对象与数组两种形态）。
- 嵌套 `AppInfo` 使用 `size`/`status`（区别于顶层 `apkSize`/`appStatus`），另含 `versionName`/`versionCode`/`time`/`canRemove`/`canShow`/`iconType`。
- `SystemInfo (41)` 包含 `uuid`/`productId`/`productVer`/`productVerName`/`OSInfo`/`model`/`sysVer`/`frameVer`，原 App 存在将 `lang` 序列化在 `"packageName"` 键下的 bug，解码须容忍。
- 在原版 5.2.2 和 5.3.1 中，查到的界面调用是 H5 桥 `common.installTvApk` 通过 `WindVaneFragment` 发起 URL 推装。未找到原生应用列表、打开或卸载入口。协议类的存在不能证明电视端实现了这些操作，见[设备验证记录](../history/device-validation-2026-07.md)。

## 2. ASR（语音文本转发，VConn）

IDC 模块线上名为 **`com.yunos.tv.asr:etao`**（`AsrDef.ASR_MODULE_NAME`）。原 App 手机端使用阿里 iDST/ETAO 在线流式 ASR 并将文本经 VConn 转发电视，手机侧无 NLU 或指令映射表，语义理解与执行全在电视端完成。

### VConn 信封与方向差异（`BaseAsrPacket` / `AsrVConn`）

外层复用 IDC VConn，内层为 JSON 信封：

```json
{"asr_name": "<随方向>", "asr_data": {"pk_type": "<消息类型>", "pk_content": {}}}
```

- **手机 → 电视**：`asr_name` 必须为模块全名 `"com.yunos.tv.asr:etao"`。
- **电视 → 手机**：`asr_name` 校验值为 `"ASR_COMMAND"`（`AsrDef.ASR_COMMAND_NAME`），两方向不可混用。
- **模块版本门**：原 App 在电视 ASR 模块版本 `>= 2100300000` 时走 IDST 流式文本模式（`AsrObserver`）。

### 消息类型

- 手机 → 电视：
  - `record_start`、`record_stop`（原字面值，非 `start_record`）
  - `asr_streaming`（IDST 模式）：`pk_content` 含 `result_code`（int）、`question`（文本）、`finish`（**字符串 `"true"`/`"false"`，非布尔**）、`device`（手机型号，键名是 `device` 而非 `model`）
  - `volume`（0–100）、`recognize_result`（旧模式）
- 电视 → 手机：`asr_language`（原 App 仅允许 mandarin）、`asr_mode`。
- **完整会话要求**：原 App 中 `ASR.sendText` 为零调用点死代码；真机实证单独发送 `asr_streaming(finish)` 会让电视「聆听中」卡片卡死不收，必须发完整会话帧 `record_start → asr_streaming(finish) → record_stop`（间隔约 150ms），见[设备验证记录](../history/device-validation-2026-07.md)。

## 3. IDC 直发 Cmd 报文（非 VConn）

与 VConn 并列的直发请求／推送报文（截屏 `20900`/`21000` 见[04 报告](04-local-projection-screenshot.md#5-电视截屏走-idc-命令通道)）：

| 报文（ID） | 帧格式 | 语义与限制 |
|---|---|---|
| `Cmd_LaunchSth (20400)` | **单 `LPString`**（非 `CmdReqBase` 子类）：`{"launch_type":N,"action":...,"extra_str":...}` | `launch_type`：`activity=0`、`service=1`、`activity_new=2`（`activity_new` 需 `mVer >= 2100200600`，`service` 唤醒无版本门）。`extra_str` 被 TV 当 intent data URI，无任意包名拉起能力；打开应用须走 RPM `OpenAppRequest (14)` |
| `Cmd_SysProp` Req/Resp (`21100`/`21200`) | Req：`CmdReqBase` 双 `LPString`（含 `prop_key`）；Resp：`LPString(cmdReqID)` + `LPString(属性值)`，**无 dummy 段** | 系统属性读写；TVLink 仅暴露只读查询 |
| `Cmd_PackageInfo` Req/Resp (`20500`/`20600`) | 双 `LPString`。首段均为 `{"cmdReqID":N}`，第二段请求传 `pkg`，应答含 `pkg`、`existed`，已安装时可带 `vercode`、`vername` | 查询电视端安装包，不依赖 RPM 模块 |
| `Cmd_PathInfo` Req/Resp (`20700`/`20800`) | `CmdReqBase` 双 `LPString` | 路径信息查询，原 App 无 UI 消费方 |
| `VConnFin (20300)`（TV → 手机） | VConn 终止通知 | 模块下线双路径之一（另一为 `ModuleAvailability` `isOnline=false`）；收到即须移除模块并置 offline |
| `DevInfoUpdate_DevName (11000)`（TV → 手机） | `LPString({"dev_name":"..."})` | 设备名更新推送（体为 JSON，非裸串） |
| `DevInfoUpdateDdhParam (11100)`（TV → 手机） | `LPString({"ddhparamkey":K})` + `LPBytes(param)` | DDH 参数更新推送 |
| `OpCmdMultitouch (11200)` / `OpCmdMouseClick (10400)` | 预留 / 已废弃空包 | 无 UI 调用方 |

### 魔键的显示条件

原版 `RcGeneralKeysView` 在 IDC 建连后分别查询 `com.yunos.tv.mpanel` 和 `com.yunos.tv.alitvasr`，两个包均存在才显示[魔键](02-remote-control.md#3-键值映射表)。ASR 模块在线不能代替这两次查询。

旧记录把 RPM 的 `IdcPacket_GetAppInfoResponse` 字段 `appIsExist` 混入了直发命令。`IdcPacket_Cmd_PackageInfo_Resp` 读的是 `existed`，与 [M638_ALI 的正反两条回包](../history/device-validation-2026-07.md#12-月-17-日魔键与系统属性)一致。

## 4. LAN 鉴权

- 局域网 IDC 依赖同网段信任与登录期加密 seed 协商；仅 `login_type == QRCODE` 时携带 `login_magic_number`（`IdcPacket_LoginReq`）。
- RPM 等业务报文不含额外鉴权字段，登录名 `name` 为客户端自报字符串；真机实证 `app.tvlink` 与 `com.yunos.tvhelper` 登录广播一致，未发现基于自报包名的拦截（见[设备验证记录](../history/device-validation-2026-07.md)）。

## 5. 关键反编译出处与未确认项

- RPM 复核使用 `com.yunos.tvhelper` 5.3.1（`versionCode=2100500301`，APK SHA-256 为 `8b092745915a108404c3957f38facee1296d431674a0ca0697de2ee09d91c773`）。`RpmObserver` 使用的模块名、空类别和服务唤醒动作与 5.2.2 一致。
- RPM：`rpm/biz/main/{RPM,RpmVConn}.java`、`rpm/biz/observer/RpmObserver.java`、`com/yunos/tv/appstore/idc/IdcConstant.java`、`datapacket/{AbsIdcDataPacket,IdcPacket_InstallRequest,IdcPacket_ContinueDownloadRequest,IdcPacket_AppStatus,pojo/AppInfo,pojo/SystemInfo}.java`、`ui/h5/fragment/WindVaneFragment.java`
- ASR：`asr/biz/AsrDef.java`、`asr/biz/main/{ASR,AsrVConn}.java`、`asr/biz/main/packet/{BaseAsrPacket,AsrPacket_out_asrStreaming,AsrPacket_out_startRecord}.java`、`asr/biz/observer/AsrObserver.java`
- IDC 模块与 Cmd：`idc/biz/main/{IDC,IdcRemoteModule}.java`、`ali_tvidclib/packet/IdcPacket_Cmd_LaunchSth.java`
- **未确认项**：带 `com.yunos.idc.appstore` 模块的真机固件上，RPM 列表、打开、卸载与 URL 推装的端到端行为尚未在实机验证；电视端 ASR 的 NLU 技能覆盖范围在固件侧，客户端不可见。
