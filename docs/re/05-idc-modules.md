# 05 局域网IDC业务模块

来源：`com.yunos.tvhelper` v5.2.2反编译。由原05报告拆出，本地业务、证据与有日期的复核保留于此；[云端资料](reference/cloud-services.md)仅作原App参考。
协议身份/登录见[发现与IDC](01-device-discovery.md)，截图见[投屏与截图](04-local-projection-screenshot.md)。文中的原App能力不等于TVLink已实现或所有固件支持。

## 3. 局域网 IDC 协议上的业务模块

idc 模块 = **设备互联框架**（非测速/诊断）。发现/连接细节见[01报告](01-device-discovery.md)。

### rpm（Remote Package Management，远程应用管理）
**手机遥控电视端 AppStore**（`rpm/biz/main/RPM.java`）。消息类位于 Java 包 `com.yunos.tv.appstore.idc.datapacket`——**注意这只是包名**：IDC 模块线上名为 **`com.yunos.idc.appstore`**（`com/yunos/tv/appstore/idc/IdcConstant.java:6`、`rpm/biz/observer/RpmObserver.java:16`；字符串 `com.yunos.tv.appstore` 在 APK 内零字面量）。全部命令经 VConn 发 JSON 包：

| 包（ID） | 方法 | 参数 | 用途 |
|---|---|---|---|
| IdcPacket_GetSystemInfo (40) | `doGetTvSystemInfo` | 空 JSON 体 | 取电视系统信息（**兼作 RPM 就绪门**） |
| IdcPacket_GetListRequest (4) | `doGetAppList` | `pageSize`（默认 10） | 电视应用列表 |
| IdcPacket_GetAppInfoRequest (2) | `doGetAppInfo` | `packageName`、`iconType`（`JPEG`/`PNG`） | 应用详情 |
| IdcPacket_InstallRequest (7) | `doInstallByUrl` / `doInstallByPackageName` | byUrl：`packageName+apkUrl+appName+iconUrl+apkSize`(String)；byPackage：`packageName+versionNeeded`(int) | **推装 APK**：只把 URL 下发给电视，电视端自行下载安装——文件不经过手机 |
| IdcPacket_UpdateRequest (20) / IdcPacket_UninstallRequest (11) | `doUpdate` / `doDeletePackage` | `packageName` | 更新/卸载 |
| IdcPacket_InstallCancelRequest (10) / ContinueDownloadRequest | — | `packageName` / 空体 | 取消/续传 |
| IdcPacket_OpenAppRequest (14) | `doOpenByUri/PackageName` | `uri` 或 `packageName` | 远程打开应用 |

⚠ **ContinueDownload 线上值为 21**（`IdcPacket_ContinueDownloadRequest.java:7,17` `super(21)`），与 `UpdateResponse`(21) 撞号，靠收发方向消歧（手机→TV=续传，TV→手机=更新响应）；常量 `ID_CONTINUE_DOWNLOAD=24`（`AbsIdcDataPacket.java:15`）是**死常量**，全仓零引用。

**开启模块流程**（`RpmObserver.java:24-27,75-80`）：

1. **唤醒**：`launchRemoteService("yunos.appstore.startprocessservice")`——即 `Cmd_LaunchSth`(20400)，体为单 LPString JSON `{"launch_type":1,"action":...,"extra_str":...}`（launch_type 取枚举 ordinal：activity=0 / service=1 / activity_new=2，`IdcPacket_Cmd_LaunchSth.java:17-21,35-37`）
2. `tryOpenModule("com.yunos.idc.appstore", listener)`——等电视广播 `ModuleAvailability`(20000)，body 字段 `m_name/m_ver/m_extprop/m_id/isOnline`；`m_name` 可为 `{"name","category"}` JSON，原 App 双分支解析（`IDC.java:360-368`）
3. 模块上线后 `IdcRemoteModule` 构造即自动发 `VConnSyn{"mid":m_id}`（`IdcRemoteModule.java:32,105-110`）
4. `doGetTvSystemInfo` 作就绪门：`isAvailable() = mSystemInfo != null`（`RpmObserver.java:115-117`）

2026-11-17重新核对用户提供的v5.2.2 APK：`IDC.parseModuleKeyFromFullName`对JSON形式分别读取`name`与`category`，不满足完整JSON键时按原字符串名处理；`IdcPublic.IdcModuleKey`的相等判断同时包含两者。裸名称里的冒号不由这条解析路径拆分，不能把`name/category`擅自拼成`name:category`或丢弃category。该事实不证明任何固件必然提供这些模块。

**帧格式与分发**：VConn 包 = **int32 packetId + int32 requestId + JSON body**（8B 大端头，`AbsIdcDataPacket.java:13,138-146`；requestId 由 `AtomicInteger` 自动分配，响应回调按 requestId 关联）。`RpmVConn.onRecvPacket`（`RpmVConn.java:103-221`）对首 int32 硬编码 switch，仅处理 3/5/8/9/12/15/21/41；`GetListResponse` 回调跨页保持至 `isFinished || isInterrupt`（:129-132）。外层再经 `IdcPacket_VConnData` 封装：长度前缀 `{"mid":N}` + 原始 payload（`IdcRemoteModule.java:120-134`）。

**线上细节**（复刻需注意）：

- `InstallResponse.result == 2` = 下载已开始（`WindVaneFragment.java:638-644`）；安装进度经 `IdcPacket_AppStatus`(9) 异步推送：`{"appInfo":{...},"appStatus":N,"errorCode":N}`，状态枚举 INSTALLING=2 / DOWNLOAD_PROGRESS=10 / INSTALLED=18 / INSTALL_FAILED=20 / UNINSTALLED=22 等（`IdcPacket_AppStatus.java:11-23`；18→onPackageAdded，22→onPackageRemoved）
- `GetListResponse` 的 `apps` 字段在**单应用场景为 JSON 对象而非数组**（`accumulate` 行为，:45；解码双分支兼容，:62-65）
- 嵌套 `AppInfo` 对象用 `size`/`status` 键（≠ 顶层 `apkSize`/`appStatus`），另有 `versionName/versionCode/time/canRemove/canShow/iconType`（`pojo/AppInfo.java:15-28`）
- `SystemInfo`(41)：`uuid/productId/productVer/productVerName/OSInfo/model/sysVer/frameVer`；**`lang` 序列化在 `"packageName"` 键下**（`pojo/SystemInfo.java:38,51`，原 App bug，解析需容忍）

**鉴权与加密**：报文中**零鉴权材料**——`InstallRequest` 仅上述业务字段（`IdcPacket_InstallRequest.java:24-35`）；IDC 层登录身份为自报字符串（`IdcUtils.java:20-23`，`name="com.yunos.tvhelper"` 可伪造）。加密为**会话级整帧**（登录协商 `encryption_algorithm_ver`；`IdcComm.java:98-100`：ver=0 即走明文继续；原 App 请求 ver=1 但电视可答 0），从不按命令加密。反编译中无任何 TV 端校验调用方签名/白名单的证据。

**调用点现状（v5.2.2）**：原 App **无原生应用管理 UI**，唯一调用方为 H5 桥 `common.installTvApk` → `doInstallByUrl`（`WindVaneFragment.java:455,607-644`）。`doDeletePackage`/`doOpenByPackageName`/`doGetAppList` 零 UI 调用点（API 面见 `rpm/api/RpmPublic.java:30-44`）——这三者的电视端实现仅有响应包定义佐证，属推断，**需真机验证**。

### Cmd 通道直发包（非 VConn；2026-07-28 补录，帧格式对齐 `ali_tvidclib/packet/` 反编译基准）

与 VConn 模块并列的另一半 IDC 业务：`IdcPacket_CmdReqBase` 直请求与若干 TV→手机推送。截图 Req/Resp（20900/21000）帧格式见 04 §6。

| 包（ID） | 帧格式 | 语义 / 实证 |
|---|---|---|
| `Cmd_LaunchSth`（20400） | **单 LPString**（例外，非 CmdReqBase 子类）`{"launch_type":N,"action":...,"extra_str":...}` | launch_type ordinal：activity=0 / service=1 / activity_new=2。**版本门：activity_new 需 mVer≥2100200600，低于不发**（service 唤醒无门，见上方 rpm 开启流程）。2026-07-25 真机实证：`extra_str` 被 TV 当 intent data URI（非包名/组件），实用价值止于弹「以什么应用打开」选择框；`ACTION_DIAGNOSTIC` 在 M638_ALI 无对应 activity；service 型 + 非法 action 致 TV 断连。**无任意包名拉起语义**——「打开应用」正路是 RPM `OpenAppRequest(14)` |
| `Cmd_SysProp` Req/Resp（21100/21200） | Req：CmdReqBase 双 LPString（参数含 `prop_key`）；Resp：`LPString(cmdReqID)` + `LPString(属性值)`，**无 dummy 段** | 读/写 TV 系统属性。2026-07-25 真机实证：读 `ro.product.model` 回 `M638_ALI`；写路径（`setProp`）留服务层，UI 仅暴露读 |
| `Cmd_PackageInfo` Req/Resp（20500/20600） | CmdReqBase 双 LPString；Resp 键名 **`appIsExist`**（非 `existed`） | 包存在性查询。2026-07-22 阳性对照实证：`com.youku.taitan.tv` → existed=True v11.8.3.24 |
| `Cmd_PathInfo` Req/Resp（20700/20800） | CmdReqBase 双 LPString；Resp 回显 path | 路径信息查询；原 App 无 UI 消费方 |
| `VConnFin`（20300，TV→手机） | VConn 终止通知 | 模块下线双路径之一（另一为 `ModuleAvailability` isOnline=false）；收到即移除模块并置 offline，否则 VConn 拆除后 RPM/ASR 服务继续用死通道 |
| `DevInfoUpdate_DevName`（11000，TV→手机） | `LPString({"dev_name":"…"})` | 设备名更新推送（见 01 §2.6）；body 是 JSON 而非裸串，解析取 `dev_name` 键 |
| `DevInfoUpdateDdhParam`（11100，TV→手机） | `LPString({"ddhparamkey":K})` + `LPBytes(param)` | DDH 参数推送；原 App 亦仅保留，不接入 DevInfo |
| `OpCmdMultitouch`（11200） | `LPString({"evts":[{x_scale,y_scale,id,act}]})` | 预留，无 UI 调用方（与 IB 272 `PROTO_MULTITOUCH` 为独立概念） |
| `OpCmdMouseClick`（10400） | 已废弃空包 | — |

### remoteaccount（远程账号同步）
把手机登录态同步到电视：
- `RacctPacket_login_info`：`{nickname, asoToken, yktk, ykStoken}` —— 下发淘宝 asoToken + 优酷 yktk/stoken。
- `RacctPacket_login_enable/disable`、`RacctPacket_login_update`、`RacctPacket_pay {payURL}`。
- 注：`TbAsoToken.apply()` 为空实现，asoToken 获取路径**不确定**。

### immersive（伴看）
VConn 包 `category="immersive"`，messageType：`setMediaReq/setMediaResp`、`playerActionReq`（`mActionType`, `mPosition`）、`videoInfo`、`danmakuMsg`、`danmakuToggle`、`appState`。

## 4. LAN鉴权

- **LAN 鉴权**：同网段信任 + 加密 seed 协商；扫码登录（QRCODE）时手机在 `IdcPacket_LoginReq.mLoginMagicNumber` 中填入 magic number 并发送至电视（`idc/biz/comm/IdcComm.java:330-337`），由电视端校验（`IdcPacket_LoginReq.java:82-84` 仅 `login_type==QRCODE` 时读取 `login_magic_number`）；非扫码登录不设此字段。

## 5. 关键证据文件

- RPM：`rpm/biz/main/RPM.java:68-201`、`rpm/biz/observer/RpmObserver.java:16-17,24-27,75-80`、`rpm/biz/main/RpmVConn.java:103-221`、`com/yunos/tv/appstore/idc/IdcConstant.java:6`、`com/yunos/tv/appstore/idc/datapacket/AbsIdcDataPacket.java:13,138-146`、`IdcPacket_InstallRequest.java:24-35`、`IdcPacket_ContinueDownloadRequest.java:7,17`、`IdcPacket_Cmd_LaunchSth.java:17-21,35-37`、`ui/h5/fragment/WindVaneFragment.java:455,607-644`

## 6. 源码与设备复核

3. asoToken 获取路径——**已确认为空实现（非不确定）**：`account/biz/tbaso/TbAsoToken.java:15-20` 的 `apply()`/`cancelApplyIf()` 均为空方法。`Racct`（`remoteaccount/biz/main/Racct.java:227-228`）与 `HotMovieProjectionBiz`（`ui/hotmovie/projectionBiz/HotMovieProjectionBiz.java:399-400`）注册的 asoToken 回调**永不被触发**，本 APK 内 asoToken 从未真正获取；`RacctPacket_login_info.asoToken` 字段定义存在，但在此链路下恒为空。

5. ~~RPM：电视固件是否校验 `login.name`、`com.yunos.idc.appstore` 模块是否常驻~~ —— **2026-07-22 真机诊断已落地**：`login.name` 校验**证伪**（同一 TV 对 `app.tvlink` 与 `com.yunos.tvhelper` 两个自报名称的登录广播完全一致，Cmd 通道 8/8 明文应答）；`com.yunos.idc.appstore` 模块**因固件而异**——M638_ALI 固件无此模块（登录广播仅 3 模块，5 个 appstore 候选包名 existed=False），`Cmd_LaunchSth` 唤醒空转，应用管理在该机结构性不可行；协议侧规格见 §3，待提供该模块的设备验证。
