# 协议与逆向证据

对象：`com.yunos.tvhelper.apk` v5.2.2（versionCode 2100500202，minSdk 21 / targetSdk 26）。原分析使用apktool解资源与jadx解Java，共约890个自有类；不包含第三方SDK布局的UI清单。
TVLink据此实现原创的局域网客户端，不复制代码、素材或商标。反编译能说明原App发送/解析什么，不能单独证明电视固件支持什么。

| 修改主题 | 权威材料 |
|---|---|
| mDNS、IDC发现/登录、身份与心跳 | [01 发现与连接](01-device-discovery.md) |
| IB、键码、路由、IME、输入 | [02 遥控](02-remote-control.md) |
| MagicCast BLE、在线Dongle设置、ASR | [03 Dongle与语音](03-dongle-ble-asr.md) |
| Cast控制、HTTP供片、截图 | [04 投屏与截图](04-local-projection-screenshot.md) |
| RPM、VConn、Cmd及LAN鉴权 | [05 IDC业务](05-idc-modules.md) |
| 原App mtop、签名、账号、推送 | [云端参考](reference/cloud-services.md) |
| 原App Activity、布局与导航 | [UI参考](reference/original-ui.md) |

主要链路是发现后使用IDC控制/模块通道、IB输入、Cast控制及本地HTTP供片；BLE仅用于配件配网。具体端口、帧和版本阈值只在所属报告维护。
IDC直发Cmd与VConn业务并列，不能把所有局域网业务都当成VConn。原App云端链路依赖mtop、SecurityGuard、ACCS及远程页面；其存在不扩大TVLink范围。

## 证据边界

修改协议前读取对应报告，保留反编译出处、捕获日期、设备与固件；不能用新架构假设改写线上事实。
“本地写完”“电视确认”“观察到画面”和“本地stub通过”分别记录。未知项留在所属主题，不升级为全固件兼容或不可用的结论。
有日期的实测见[2026 年 7 月设备记录](../history/device-validation-2026-07.md)。
兼容性判断使用具体握手与运行证据。现行 IDC 明文协商的适用范围见[客户端契约](../architecture/connection.md#当前连接切片与迁移范围)。
