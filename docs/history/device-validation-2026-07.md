# 2026 年设备验证记录

本页集中记录有日期的真机实测结果与硬件／固件差异，适用范围仅限表中记录的设备与场景，不代表全固件结论。协议反编译出处见[协议逆向索引](../re/README.md)。

> 旧记录使用 TV-A、TV-B 代号且无完整型号清单；`M638_ALI` 为属性查询与 RPM 诊断中实测返回的型号。下表不把未注明机型的测试擅自合并到同一代号。

## 1. 真机实测记录

| 日期 / 设备 | 实际观察 | 边界与后续纠正 |
|---|---|---|
| 07-15，YunOS TV `192.168.1.104`（型号未记） | IB 握手、导航／鼠标／手柄成功；Cast 查询、图片／视频及播放控制返回 200；IDC 登录取得 `connKey` 与投屏端口 `13521` | 200 应答不自动证明全部播放效果；不外推其他固件 |
| 07-15，同设备（Windows 环境） | 未收到 mDNS 应答（Windows 另出现 `WinError 10065`）；TCP 3988 网段探测发现设备 | 证实保留子网扫描路径有实际依据；不能断言设备永不发 mDNS |
| 07-15 → 07-20，同设备 | 07-15 截图断连曾推测需加密；07-20 使用正确 `connKey` 与明文帧截屏成功（JPEG `229,090` 字节） | 推翻「加密墙」推测；但不证明强制 `ver=1` 固件可用 |
| 07-20，TV-A | IDC `OpCmd_Key` 回退发送 `VOL_UP` 触发电视音量 OSD | 07-15 未命中不再作为 IDC 按键不可用的结论 |
| 07-21，实机复测 | 投屏期间轮询 `GET /playback-info` 正常更新状态、总时长与进度 | 方向盘实际方向与音乐封面尚未专门验收 |
| 07-22，`M638_ALI` / TV-A | 登录模块广播仅含 `com.yunos.tv.asr:etao`、`RemoteControlServer` 与 `{"category":"immersive","name":"com.yunos.tv.yingshi.boutique"}`，无 `com.yunos.idc.appstore`；5 个 appstore 候选包均不存在，唤醒无模块广播 | RPM 在该固件结构性不可用，不能以此机验证应用管理；同时实证 JSON 形式 `m_name` 存在 |
| 07-22，同机 | `Cmd_PackageInfo` 查询 `com.youku.taitan.tv` 返回存在（v11.8.3.24）；明文 Cmd 8/8 应答；`app.tvlink` 与 `com.yunos.tvhelper` 自报登录名收到完全一致的广播 | 证伪该条件下 `login.name` 导致 RPM 缺失的假设；不证明所有固件鉴权一致 |
| 07-25，TV-B | ASR 完整会话 `record_start → asr_streaming(finish) → record_stop`（间隔 150ms）执行成功，电视回显「打开优酷」并切前台，聆听卡片正常收起 | 单独发 `finish` 会导致聆听卡片卡死不收；导航类指令存在电视端 NLU 限制 |
| 07-25，手机端 STT | `GoogleRecognitionService` 遇无网／语言包／AppOps 报错（error 9+12） | 放弃手机端语音识别，TVLink 固定只做文本转发 |
| 07-25，实机 | `image` 类型 `POST /setmedia` 经本地 HTTP 供片投图成功 | 不覆盖音频与专辑封面 |
| 07-25，`M638_ALI` | `Cmd_LaunchSth` 的 `extra_str` 触发 intent data URI 选择框；`service` + 非法 action 曾致 TV 断连 | 证实 `LaunchSth` 无任意包名拉起语义，打开应用须走 RPM |
| 07-25，`M638_ALI` | `Cmd_SysProp` 读取 `ro.product.model` 返回 `M638_ALI`，应答体无 dummy 段 | 验证只读属性帧格式 |
| 07-28，TV `192.168.1.105`（IB 3.29） | 端口 `13520` 关闭（Connection refused），`13521` 开放；`GET /server-info` 返回 `server_vers=3.2.0`、`server_code=2100302020`、`protocol_vers=1.0`；`POST /rate?value=` 传小数（如 `1.0`）会挂死电视连接，必须传整数 | 证实 TVLink 投屏端口缺省须依次探测 `13520 → 13521` 且 `/rate` 只发整数 |
| 08-18，YunOS TV（IB 3.29） | IB 下行所有帧（`RSP_HELLO`、`PROTO_CURRENTAPP`、`RSP_MODULEINFO`、`keepalive`）恒为 `reserve=0, checkSum=0`；`RSP_HELLO` JSON 含空格；`cur_app` body 以 `\0` 结尾 | 证实 IB 接收侧**不得校验 checksum**，仅靠 `magic + size` 护界 |

### 12 月 14 日静音切换

同一台电视（IB `3.29`，IDC `2121108324`）上，[两个静音键值](../re/02-remote-control.md#3-键值映射表)均有效。按一次，电视静音并显示静音图标，再按恢复原音量。IB → IB、IDC → IDC 和 IB → IDC 三组操作结果一致。

### 12 月 17 日魔键与系统属性

海尔 `M638_ALI`（IDC `2121108324`）通过明文 IDC 登录，返回 `dev_name=TV`、`dev_model=M638_ALI`、`dev_os=android`、`dev_os_ver=19`。本次收到的三条上线广播与 07-22 相同，含 ASR，未见 RPM。

两条 [Cmd_PackageInfo](../re/05-idc-modules.md#魔键的显示条件) 应答的第二段如下。原版连接此机时未显示魔键，与缺少 mpanel 一致。本次只查包，未发送魔键。

```json
[
  {"existed":false,"pkg":"com.yunos.tv.mpanel","vercode":0},
  {"existed":true,"pkg":"com.yunos.tv.alitvasr","vername":"6.2.30.thin.release","vercode":2100606230}
]
```

`Cmd_SysProp` 逐项读取的结果如下。登录中的 `dev_os_ver` 和系统版本字符串在此机取值不同。

| 属性键 | 返回值 |
|---|---|
| `ro.product.model`、`ro.product.name` | `M638_ALI` |
| `ro.product.brand`、`ro.product.manufacturer` | `Haier` |
| `ro.build.version.release` | `4.4.4-R-20200711.1405` |
| `ro.build.display.id` | `KTU84P test-keys` |

## 2. TV-A 环境线索汇总

- 开放端口：`13510`（IDC）、`13511`（IDC 探测）、`3988`（IB）、`13521`（Cast，`13520` 关闭）。
- 版本域彼此独立：TV-A 为 IDC `mVer=2121108324`、IB `3.29`、Cast `server_vers=3.2.0`（另 07-28 `192.168.1.105` 实测 `server_code=2100302020`），各版本域不可互相比较。
- 该 Cast 固件不主动推送 `POST /event`，客户端必须轮询 `GET /playback-info`。

## 3. 未真机验证项

- 仅通过本地 TCP stub 或回环测试的用例不能视作真机通过证据。
- 尚未在真机完成专项验证的项目：方向盘实际方向、音频专辑封面投屏、带 `com.yunos.idc.appstore` 模块的 RPM 列表／打开／卸载／推装，以及强制 IDC `ver=1` 加密固件的行为。
