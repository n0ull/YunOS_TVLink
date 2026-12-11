# TVLink

[![Build & Test](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml/badge.svg)](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml)

TVLink 是面向 YunOS 电视／盒子的 Android 局域网遥控客户端，支持 Android 6.0（API 23）及以上，无需云端账号或服务。项目基于 `com.yunos.tvhelper` v5.2.2 的协议逆向分析原创实现，不包含原 App 的代码、素材或商标。

## 功能

- **设备发现与连接**：mDNS 与子网并行扫描、手动 IPv4/IPv6 连接、最近设备历史恢复、IDC/IB 独立通道状态与自动重连。
- **遥控**：按键（方向/音量支持长按连发、电源二次确认）、触控板、Xbox 布局手柄、方向盘，以及面向电视 ASR 模块的文本指令转发（不做本地录音或语音识别）。
- **本地投屏**：通过系统选媒（SAF）投屏图片、视频与音频，内置局域网 HTTP 供片，支持播放控制、进度与音量调节。
- **电视截屏**：单帧与 5 帧连拍、预览与手动保存到 `Pictures/TVLink`。
- **应用管理与系统信息**：电视应用列表、打开、卸载（二次确认）、APK URL 推装与只读系统属性查询。

功能实际可用性取决于电视端开启的通道、固件版本与内置模块，见[实机验证记录](docs/history/device-validation-2026-07.md)。不包含桌面端、体感遥控、IME 电视输入、BLE 配网与任何云端业务，完整边界见[产品规格](docs/spec.md#5-非目标)。

## 构建与运行

环境要求：**JDK 17**、**Android SDK Platform 37.2**、**Android Build Tools 37.0.0**，并在仓库根目录 `local.properties` 中配置 `sdk.dir`。Windows 使用 `gradlew.bat`，Unix 使用 `./gradlew`。

```bash
# 运行全部测试、ktlint、detekt、Android lint 与架构检查
./gradlew check

# 构建 Android Debug APK（输出：clients/android/build/outputs/apk/debug/androidApp-debug.apk）
./gradlew :androidApp:assembleDebug
```

## 使用

1. 将手机与电视接入同一局域网。
2. 首次启动在设备页点击「搜索设备」，或展开「手动输入 IP」直接连接；之后冷启动会自动尝试恢复最近一次成功连接的设备。
3. 连接后在底部标签切换「遥控」「投屏」「更多」（截屏、应用管理、设置）；可在设置页分别重试 IDC/IB 通道、断开当前设备或忘记历史。
4. 投屏由手机本地 HTTP 服务向电视供片；截屏预览后点击「保存」写入本机相册。

## 文档

- 产品场景、外部接口与数据格式：[产品规格](docs/spec.md)
- 模块职责、依赖方向与不变式：[架构说明](docs/architecture.md)
- 关键架构决策记录：`docs/adr/`（如 [I/O 线程模型](docs/adr/0001-io-threading-model.md)、[KMP 与 UI 技术栈](docs/adr/0005-kmp-and-ui-stack.md)）
- 线协议逆向依据与真机记录：[协议逆向索引](docs/re/README.md) · [2026 年 7–8 月设备验证记录](docs/history/device-validation-2026-07.md)
- 完整文档地图、按变更验证命令与内部开发约束：[AGENTS.md](AGENTS.md)

## 许可

本项目仅用于协议学习与个人设备局域网互操作，与原 App 厂商无关联。未作开源许可，未经授权不得用于商业分发。
