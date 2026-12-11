# 协议与逆向证据

分析对象：`com.yunos.tvhelper` v5.2.2（`versionCode` 2100500202，`minSdk` 21 / `targetSdk` 26，原 APK SHA-256：`0f511b9ee0b2725185a4887c8bb9e4048791019ce6bd6640ef09ba61ab29708f`），由 apktool 解资源、jadx 反编译约 890 个自有 Java 类得到。TVLink 据此编写原创局域网客户端，不复制原 App 代码、素材或商标。

本目录仅保留与 TVLink 局域网范围相关的线协议事实；原 App 的云端业务（mtop/ACCS/Weex）、BLE 配网、魔投设置、体感与 IME 不在产品范围内（见[产品规格](../spec.md#5-非目标)）。

## 索引

| 修改主题 | 参考文档 |
|---|---|
| mDNS、网段探测、IDC 帧格式、握手与心跳 | [01 设备发现与 IDC 基础协议](01-device-discovery.md) |
| IB 帧格式、键码、触控板、摇杆、方向盘与 IDC 按键回退 | [02 遥控协议](02-remote-control.md) |
| Cast 控制协议、本地 HTTP 供片与 IDC 截屏 | [04 本地投屏与截屏](04-local-projection-screenshot.md) |
| RPM 应用管理、ASR 文本指令、IDC 直发 Cmd 与 LAN 鉴权 | [05 IDC 业务模块](05-idc-modules.md) |
| 有日期的真机实测与固件差异 | [2026 年 7–8 月设备验证记录](../history/device-validation-2026-07.md) |

## 证据边界

- 反编译只能证明原 App 发送或解析什么，不能单独证明所有电视固件支持该能力。
- 端口、帧格式与版本门限只在所属报告维护，其他文档直接链接。
- 区分「本地写完」「电视确认」「观察到画面」与「本地 stub 通过」；未确认项留在所属文档，不升级为全固件结论。
- TVLink 现行 IDC 仅使用 `ver=0` 明文登录，强制 `ver=1` 加密固件不受支持（见[01 报告](01-device-discovery.md)与[产品规格](../spec.md#5-非目标)）。
