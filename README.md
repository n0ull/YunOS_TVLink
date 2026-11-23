# TVLink

[![Build & Test](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml/badge.svg)](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml)

TVLink 是面向 YunOS 电视／盒子的局域网控制客户端，使用 Kotlin Multiplatform（Compose Multiplatform）实现，支持 **Android** 与 **Windows Desktop**。项目基于 `com.yunos.tvhelper` v5.2.2 的协议逆向分析进行原创实现，不包含原 App 的代码、素材或商标。

## 功能与验证

| 功能 | Android | Desktop |
|---|:---:|:---:|
| mDNS 与子网发现 | 按 Wi-Fi IPv4 前缀 | /24 |
| 按键、触控板、手柄、方向盘 | 支持 | 支持 |
| 体感遥控 | 支持 | — |
| 远程文字输入、文本语音指令 | 支持 | 支持 |
| 本地媒体投屏与播放控制 | 支持 | 支持 |
| 电视截屏、显示与手动保存 | 支持 | 支持 |
| 应用列表、打开、卸载、URL 推装 | 支持 | 支持 |
| MagicCast BLE 配网 | 支持 | — |

「支持」表示当前版本具备对应代码路径；实际可用性取决于电视端开启的通道、固件版本与内置模块。 [历史实测记录](docs/history/device-validation-2026-07.md)

## 目录结构

源码按**终端入口／基础设施／业务领域**收拢到三个顶层目录，并在 [settings.gradle.kts](settings.gradle.kts) 中通过 `projectDir` 保留各 Gradle 逻辑模块名：

```text
YunOS_TVLink/
├── clients/               # 平台入口与共享 UI
│   ├── android/           # :androidApp — Android 宿主（MainActivity、权限、清单）
│   ├── desktop/           # :desktopApp — Windows 桌面宿主与无 JRE 便携打包
│   └── shared/            # :shared — 共享 Compose UI、AppViewModel 与 expect/actual 平台桥接
├── core/                  # 核心基础设施与协同
│   ├── protocol/          # :protocol — IDC / IB 线协议编解码与阻塞 Socket 传输
│   ├── coordination/      # :coordination — 控制回合守卫（ControlAccess）、单调时钟与关闭报告
│   ├── connection/        # :connection — 设备选台、通道寿命、并发预算与 IdcAccess / IbAccess
│   └── application/       # :application — AppStore 串行状态发布、跨领域协调与统一关闭
├── features/              # 独立业务领域（API 与实现隔离）
│   ├── discovery/         # :discovery — mDNS 组播与子网主动探测、Wi-Fi 路由状态机
│   ├── cast/              # :cast — 投屏控制长连接与内嵌 HTTP/Range 供片服务
│   ├── remote/            # :remote — 五种遥控模式、连续输入节流流（InputSession）与 IME
│   ├── idc-business/      # :idc-business — 系统属性查询、ASR 文本指令与 Dongle 设置
│   ├── provisioning/      # :provisioning — MagicCast BLE 配网凭据分片与状态机
│   ├── apps-api/ apps/    # :apps-api / :apps — 电视应用列表、打开、卸载确认与推装
│   ├── history-api/ history/         # :history-api / :history — 最近目标读写与启动恢复提议
│   └── screenshot-api/ screenshot/   # :screenshot-api / :screenshot — 电视截屏、缓存与保存
├── docs/                  # 架构契约、ADR、开发约定与协议逆向文档
├── scripts/               # Python 标准库校验、桌面回环冒烟与单元回归测试
└── gradle/                # Gradle Wrapper 与版本配置
```

## 当前产品基准

Android 和桌面壳各自创建并持有 ViewModel 生命周期后，进入共享 UI 入口 `App(vm)`。核对具体行为时，建议从宿主入口沿实际调用链追踪到对应领域模块与测试。

- [Android MainActivity](clients/android/src/main/java/app/tvlink/MainActivity.kt)
- [桌面 main](clients/desktop/src/jvmMain/kotlin/app/tvlink/desktop/Main.kt)
- [共享 App](clients/shared/src/jvmCommonMain/kotlin/app/tvlink/ui/App.kt)
- [职责与源码入口](docs/architecture.md#职责与阅读入口)

## 构建与运行

Android 客户端需要 **Android 6.0（API 23）** 或更高版本。

环境要求 **JDK 17**、**Android SDK Platform 37.2** 与 **Android Build Tools 37.0.0**。在仓库根目录 `local.properties` 中配置 `sdk.dir`。Windows 使用 `gradlew.bat`，Unix 使用 `./gradlew`。

```bash
# 运行全部模块测试、ktlint、detekt、Android lint 与契约/架构检查
./gradlew check

# 构建 Android Debug APK（输出：clients/android/build/outputs/apk/debug/androidApp-debug.apk）
./gradlew :androidApp:assembleDebug

# 直接运行桌面端
./gradlew :desktopApp:run

# 构建桌面便携包（不含 JRE，输出：clients/desktop/build/distrib-no-jre/TVLink-no-jre/）
./gradlew :desktopApp:distribNoJre
```

开发期间可按修改影响范围运行单模块验证或工具检查，完整说明见[按变更选检查](docs/architecture/change-feedback.md#运行反馈与成本)与[构建与提交检查](docs/development.md#构建与提交)。

## 使用

1. 确保手机／电脑与电视处于同一局域网。
2. 应用启动后优先尝试按最近历史恢复；若无可用历史，可在设备页点击搜索或手动输入 IP。
3. 选台后并行建立 IDC 与 IB 连接，各功能页按实际握手状态与电视内置模块开放；可在设置页分别重试两个通道。投屏使用独立控制与 HTTP 连接。
4. 投屏时选择本地图片、音频或视频，电视通过客户端内置的局域网 HTTP 服务回拉媒体流。
5. 截屏先在页面中解码预览，点击「保存」后写入本机目录。

如需核对客户端版本升级时旧格式历史数据的导入与回退细节，见[历史存储迁移](docs/architecture/history.md#本次破坏性迁移与存储反馈)。

## 文档

- 架构概览、模块分工与各领域契约入口见[架构索引](docs/architecture.md)。
- 本地检查脚本、桌面回环测试与 Git 钩子见[开发约定](docs/development.md)。
- IDC／IB／Cast／RPM／BLE 报文结构与逆向依据见[协议与逆向证据](docs/re/README.md)。
- 阻塞 Socket 与稳态写队列设计见[I/O 线程模型 ADR](docs/adr/0001-io-threading-model.md)。
- 过往实机测试观察与已知硬件差异见[2026 年 7 月设备验证记录](docs/history/device-validation-2026-07.md)。

## 范围与许可

项目范围聚焦局域网控制与本地媒体互操作；账号、支付、云端搜索、推送和弹幕属于原 App 云端功能，不包含在本项目中。当前图片投屏采用单片选择（图片预载、缩放与多点触控如有需求再评估），双端语音入口采用文字转发。 [固件兼容性](docs/architecture/connection.md#当前连接切片与迁移范围) · [设备侧语音实测](docs/history/device-validation-2026-07.md)

本项目用于学习协议与私人设备互操作，与原 App 厂商无关联。私人学习用途，未开源许可；未经授权不得用于商业分发。
