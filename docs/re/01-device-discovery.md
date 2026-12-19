# 01 设备发现与 IDC 基础协议

搜不到电视时，先区分「没收到设备线索」和「有地址，但探测失败」。原版应用从两条路径找地址，最终都要向电视发起 IDC 探测。TVLink 还可以通过 IB 找到设备，见 [S1](../spec.md#s1-发现设备)。

## 1. 发现机制（双通道并行，无 SSDP/UPnP/NsdManager）

[原版应用](README.md#反编译来源)的 `DevmgrBizBu.search()` 只在 Wi-Fi 下运行。检索反编译目录 `jadx_out/sources/com/yunos`，未发现 `M-SEARCH`、`ssdp`、`239.255.*` 或 `NsdManager`。

### 通道 A：mDNS 组播发现

- 组播地址 `224.0.0.251`（`MDNSConstants`），端口 **UDP 5353** 为硬编码字面量（`MDNSManager`）。
- 服务名：`_alitv_remote_control._tcp.local`。
- 查询报文：标准 DNS 报文（12 字节头 + 1 个 `ANY` Question），由 `MDNSManager.SearchThread` 发送 1 次。
- 响应解析（`DNSMessage.parse`）逐条读取 Answer：
  - **PTR** → 设备名（服务名前缀）
  - **SRV** → 遥控服务端口
  - **A/AAAA** → IP；UDP 包源地址先作初值，A/AAAA 存在时覆盖它
  - **TXT** → `deviceid`（MAC）、`projectionPort`（投屏端口线索）
- 原 App 过滤条件：包长 `>= 180` 且 `< 2048`，`name`/`ip` 非空。
- **关键事实**：原 App 中 mDNS 只用来拿 IP 与 MAC，拿到后立刻对该 IP 的 **TCP 13511** 发起 IDC 探测（`DevmgrBizBu.handleDnsDevAdd`），完整设备信息仍由 IDC 握手获取。

### 通道 B：/24 网段 TCP 遍历探测（`IdcTraversal`）

- 取本机 IPv4 的 `/24` 前缀，从自身末位 `-10`（`<10` 时从 0）起单向环形枚举 253 个地址（跳过 `.0` 与自身），每 `50ms` 一台对 **TCP 13511** 发起 `IdcDetector.detect()`。
- 单台探测 = 一次完整 TCP 建连 + `DETECT` 登录握手，收到 `LoginResp` 即判定为设备并断开。

### 原 App 触发与重连节奏

- 亮屏/回前台按当前 SSID 查历史直连；Wi-Fi 恢复触发全量 `search()`，切到非 Wi-Fi 清理设备列表并取消遍历。
- 断线重连：首次 `5s`（`retryConnect`），之后 `15s`（`mReConnectRunnable`），最多 `2` 次（`MAX_RETRY_CONNECT_COUNT`）。

## 2. IDC 协议基础与握手

### 通道与端口

| 端口 | 用途 | 出处 |
|---|---|---|
| TCP **13510** (`IDC_TCP_PORT`) | 正式控制连接 | `IdcConst` |
| TCP **13511** (`IDC_TCP_PORT_2`) | 探测／遍历专用 | `IdcConst` |
| 投屏端口 | `LoginResp` 中 `ddhParams["mediaprojection"]` 的 JSON 字段 `projectionport`（全小写），原 App 缺省 **13520**（非 mDNS TXT 的 `projectionPort`）；实测部分固件监听 **13521**，见[设备验证记录](../history/device-validation-2026-07.md) | `LprojBizBu`、`MediaConstants` |

### 报文格式（`BaseIdcPacket` / `IdcPacketHeader`）

16 字节大端头 + 包体：

```text
[0..3]   int32 magic    = 130311 (0x1FD07)
[4..7]   int32 key      = 登录前为 -130324；登录后为 LoginResp 分配的 connKey
[8..11]  int32 packetId = 报文类型
[12..15] int32 length   = 整包总长（含 16 字节头）
[16..]   byte[] body    = 参数体（LPString / LPBytes 等；启用加密时为 AES 密文）
```

### 握手、加密与心跳（`IdcComm`）

**发布 APK 时要区分两套身份。** [Android 构建配置](../../clients/android/build.gradle.kts)决定安装包的应用 ID 和版本。[TVLink 的 `IdcCodec.encodeLogin`](../../core/protocol/src/commonMain/kotlin/app/tvlink/protocol/IdcCodec.kt) 当前固定发送 `name="app.tvlink"` 和 `app_ver_code=1`，不会随 APK 版本自动变化。[已有实测](../history/device-validation-2026-07.md#1-真机实测记录)仅比较了特定固件对两个登录名的回应，无法据此断定所有电视都要求或忽略这两个字段。

1. 原版应用通过 TCP 连接电视 `13510` 后发送 **LoginReq (`10000`)**，体为 JSON。
   - `name`（手机包名）、`app_ver_code`、`client_type="Android"`、`dev_name`
   - `login_type`：`NORMAL=1`、`DETECT=2`、`QRCODE=3`
   - `login_magic_number`（仅 `QRCODE` 扫码配对）
   - `encryption_algorithm_ver=1`、`encryption_algorithm_detail`（阿里 SecurityGuard 加密后的 `{seed, digest}`）
2. 加密协商（`LoginEncryptionResp (10090)`）：
   - 仅当协商启用加密并完成种子交换后设置 `mSecretKey`；加密门控为 `mSecretKey != null`（与包头 `key` 字段独立）。
   - 算法：`AES/CBC/PKCS5Padding`，`key = IV = 16 字节派生密钥`（`CipherUtils`）。
   - 派生方式（`IdcEncryptionHelper.getAesSecret`）：固定初始密钥 `a31c5c871c597d133cb15cd68fefdc1a` 前 4 字节（小端）替换为 `clientSeed ^ 51550860 (0x03129A8C) ^ serverSeed`，再做 `HmacSHA256(全量, 全量)` 取前 16 字节。
   - **明文分支**：`encryption_algorithm_ver=0` 时走无加密明文分支（`IdcComm`）。Handshake 明文帧放行 `10000`/`10090`/`10100`。
3. 收到 **LoginResp (`10100`)**：包含 `ver`（首个 int，截图版本门依据）、`connKey`、`udpPort`、JSON（`dev_name`/`dev_model`/`dev_uuid`/`dev_os`/`dev_os_ver`）与 `ddhParams`，连接进入 established。
4. **心跳**：登录后立即发首包，此后每收到一次 `10200` 回包延时 `20s` 发下一包；回包 `seq` 不匹配触发断连。
5. **多路复用**：建连后同一条 TCP 承载两类业务——VConn 虚拟连接（`VConnSyn`/`VConnData`/`VConnFin`）与直发 `Cmd` 请求响应，见[05 IDC 业务模块](05-idc-modules.md)。
6. **WAN 不可达**：`IdcDevInfoInner` 构造硬编码 `mDevType = LAN`，原 App 实际仅走 LAN。

## 3. 原 App 设备信息数据模型

`DevmgrPublic.DevInfo` 与底层 `IdcPublic.IdcDevInfo` 的关键字段来源：

| 字段 | 含义 | 来源与怪癖 |
|---|---|---|
| `ip` / `name` / `deviceModel` | IP / 设备名 / 型号 | `LoginResp` |
| `mac` | MAC 地址 | 仅 mDNS TXT `deviceid` 携带 |
| `uuid` | 设备唯一 ID | `LoginResp.dev_uuid`；缺失时原 App 用 `name+mac` 拼并置 `handworkUuid=true` |
| `projectionPort` | 投屏端口 | `DevInfo` 中恒为 0（mDNS TXT 的 `projectionPort` 被丢弃）；实际投屏业务从 `IdcDevInfo.mDdhParams` 读取 |
| `ddhParams` | 能力参数表 | 落在底层 `IdcDevInfo.mDdhParams`（`IdcDevInfoInner.setLoginResp`） |

## 4. 关键反编译出处

- `com/yunos/tvhelper/devmgr/biz/DevmgrBizBu.java`（`search`、`connect`、`handleDnsDevAdd`、`retryConnect`）
- `com/yunos/tvhelper/devmgr/biz/mnds/{MDNSManager,MDNSConstants,DNSMessage}.java`
- `com/yunos/tvhelper/idc/biz/traverse/IdcTraversal.java`、`idc/biz/detect/IdcDetector.java`
- `com/yunos/tvhelper/idc/biz/comm/{IdcComm,IdcDevInfoInner}.java`、`idc/biz/IdcUtils.java`
- `com/yunos/tvhelper/localprojection/biz/LprojBizBu.java`、`core/MediaConstants.java`
- `com/tmalltv/tv/lib/ali_tvidclib/{IdcConst,helper/IdcEncryptionHelper}.java`
- `com/tmalltv/tv/lib/ali_tvidclib/packet/{BaseIdcPacket,IdcPacketHeader,IdcPacket_LoginReq,IdcPacket_LoginResp,IdcPacket_LoginEncryptionResp}.java`
- `com/tmalltv/tv/lib/ali_tvsharelib/all/utils/CipherUtils.java`

## 5. 未确认项

- **SecurityGuard 闭源加密**：`staticSafeEncrypt`/`staticSafeDecrypt` 位于 native 闭源 SDK，无法在客户端复刻；TVLink 固定使用 `ver=0` 明文分支。
- **13510 与 13511 的 TV 端差异**：用法分工来自原 App（连接 13510、探测 13511），电视端是否两端口等价未确认。
- **`LoginResp.mUdpPort`**：Java 层零业务消费方，仅编解码与日志打印，用途未确认。
- **mDNS 包长下限 `>=180`**：属原 App 经验过滤值，非协议强制。
