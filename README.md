# TVLink

[![Build & Test](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml/badge.svg)](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml)

TVLink 是面向 YunOS 电视／盒子的局域网控制客户端，仅支持 **Android**。逻辑层为单 Android target 的 Kotlin Multiplatform，UI 使用 AndroidX Compose（位于 `:androidApp`）。项目基于 `com.yunos.tvhelper` v5.2.2 的协议逆向分析进行原创实现，不包含原 App 的代码、素材或商标。

## 功能

| 功能 | Android |
|---|:---:|
| mDNS 与子网发现、手动 IP 连接 | 支持 |
| 按键、触控板、手柄、方向盘遥控 | 支持 |
| 远程文字输入、文本语音指令（ASR） | 支持 |
| 系统属性查询 | 支持 |
| 本地媒体投屏与播放控制 | 支持 |
| 电视截屏、显示与手动保存 | 支持 |
| 应用列表、打开、卸载、URL 推装 | 支持 |

实际可用性取决于电视端开启的通道、固件版本与内置模块。[历史实测记录](docs/history/device-validation-2026-07.md)

## 目录结构

仓库只有五个 Gradle 模块（见 [settings.gradle.kts](settings.gradle.kts)）：

```text
YunOS_TVLink/
├── clients/
│   └── android/           # :androidApp — Android 宿主（MainActivity、TvLinkHost、权限与平台服务实现）
├── core/
│   ├── protocol/          # :protocol — IDC / IB 线协议编解码与阻塞 Socket 传输
│   ├── connection/        # :connection — 设备发现、选台、通道寿命与有效路由（DeviceLink）
│   └── application/       # :application — AppControl 串行回合、统一快照与各领域所有者（遥控/投屏/截屏/应用/历史/ASR/系统属性）
├── acceptance/            # :acceptance — 平台替身 + 回环电视的产品级验收（仅经 createApp/TvLinkApp）
├── docs/                  # 架构契约、ADR、开发约定与协议逆向文档
├── scripts/               # Python 标准库校验与回环冒烟夹具、单元回归测试
└── gradle/                # Gradle Wrapper 与版本配置
```

`:protocol`、`:connection`、`:application` 与 `:acceptance` 是单 Android target KMP 模块：纯契约与值类型在 `commonMain`，Socket/线程/文件等平台实现在 `androidMain`，本地单测在 `androidHostTest`。依赖方向为 `androidApp → application → {connection, protocol}`、`connection → protocol`、`acceptance → application`；`connection` 与 `protocol` 对宿主和验收不可见（`implementation` 收紧）。

## 当前产品基准

Launcher 入口 `MainActivity` 挂载新宿主 `TvLinkHost`，由稳定的 `TvLinkHostViewModel` 持有应用生命周期；产品装配经 `:application` 的 `createApp(PlatformServices)`。核对具体行为时，建议从宿主入口沿实际调用链追踪到对应领域模块与测试。

- [Android MainActivity](clients/android/src/main/java/app/tvlink/MainActivity.kt)
- [宿主 TvLinkHost](clients/android/src/main/java/app/tvlink/host/TvLinkHost.kt)
- [宿主 ViewModel](clients/android/src/main/java/app/tvlink/host/TvLinkHostViewModel.kt)
- [产品契约 Contract](core/application/src/commonMain/kotlin/app/tvlink/app/Contract.kt)
- [职责与源码入口](docs/architecture.md#职责与阅读入口)

## 构建与运行

Android 客户端需要 **Android 6.0（API 23）** 或更高版本。

环境要求 **JDK 17**、**Android SDK Platform 37.2** 与 **Android Build Tools 37.0.0**。在仓库根目录 `local.properties` 中配置 `sdk.dir`。Windows 使用 `gradlew.bat`，Unix 使用 `./gradlew`。

```bash
# 运行全部模块测试、ktlint、detekt、Android lint 与契约/架构检查
./gradlew check

# 构建 Android Debug APK（输出：clients/android/build/outputs/apk/debug/androidApp-debug.apk）
./gradlew :androidApp:assembleDebug

# 各模块本地单测（KMP 模块为 testAndroidHostTest，宿主为 testDebugUnitTest）
./gradlew :protocol:testAndroidHostTest :connection:testAndroidHostTest \
          :application:testAndroidHostTest :acceptance:testAndroidHostTest \
          :androidApp:testDebugUnitTest
```

开发期间可按修改影响范围运行单模块验证或工具检查，完整说明见[按变更选检查](docs/architecture/change-feedback.md#运行反馈与成本)与[构建与提交检查](docs/development.md#构建与提交)。

## 使用

1. 确保手机与电视处于同一局域网。
2. 应用启动后优先尝试按最近历史恢复；若无可用历史，可在设备页点击搜索或手动输入 IP。
3. 选台后并行建立 IDC 与 IB 连接，各功能页按实际握手状态与电视内置模块开放；可在设置页分别重试两个通道。投屏使用独立控制与 HTTP 连接。
4. 投屏时选择本地图片、音频或视频，电视通过客户端内置的局域网 HTTP 服务回拉媒体流。
5. 截屏先在页面中解码预览，点击「保存」后写入本机目录。

如需核对客户端版本升级时旧格式历史数据的导入与回退细节，见[历史存储迁移](docs/architecture/history.md#本次破坏性迁移与存储反馈)。

## 文档

- 架构概览、模块分工与各领域契约入口见[架构索引](docs/architecture.md)。
- 本地检查脚本、回环验收与 Git 钩子见[开发约定](docs/development.md)。
- IDC／IB／Cast／RPM 报文结构与逆向依据见[协议与逆向证据](docs/re/README.md)。
- 阻塞 Socket 与稳态写队列设计见[I/O 线程模型 ADR](docs/adr/0001-io-threading-model.md)。
- 过往实机测试观察与已知硬件差异见[2026 年 7 月设备验证记录](docs/history/device-validation-2026-07.md)。

## 范围与许可

项目范围聚焦局域网控制与本地媒体互操作；账号、支付、云端搜索、推送和弹幕属于原 App 云端功能，不包含在本项目中。当前图片投屏采用单片选择（图片预载、缩放与多点触控如有需求再评估），双端语音入口采用文字转发。[固件兼容性](docs/architecture/connection.md#当前连接切片与迁移范围) · [设备侧语音实测](docs/history/device-validation-2026-07.md)

本项目用于学习协议与私人设备互操作，与原 App 厂商无关联。私人学习用途，未开源许可；未经授权不得用于商业分发。
