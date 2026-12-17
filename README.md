# TVLink

用 Android 手机或平板遥控 **YunOS 电视或盒子**，也可以把手机里的照片、视频和音乐投到电视上播放。手机和电视通过家里的局域网直接连接，无需注册账号。

支持 Android 6.0 及以上版本。[下载应用并连接电视](#下载与使用)。

## 能做什么

- **遥控电视**　选节目、回到主页、调节音量。按住方向键或音量加减键可以连续操作。部分电视还支持一键静音、触控板和游戏手柄。
- **播放手机里的文件**　选一张照片、一段视频或一首歌，在手机上控制播放进度和音量。请选已保存到本地的文件。暂不支持手机屏幕镜像。
- **保存电视画面**　截一张图或连拍 5 张，点「保存」把正在预览的那张存到手机相册。
- **发送文字指令**　部分电视的语音助手能接收「打开优酷」这样的文字指令。手机不录音，也不能直接在电视的输入框里打字。

**为什么能遥控，却不能投屏或截屏？** 电视可能只开放了部分功能。点遥控页顶部的设备名，可以查看电视 IP 和连接状态。如果电视控制通道断开，点它旁边的「重连」即可单独重试。即使两条都连上，能用哪些功能仍取决于电视。

## 下载与使用

1. 从 [GitHub Releases](https://github.com/n0ull/YunOS_TVLink/releases) 下载对应版本的 `.apk` 文件，安装到手机上。没有正式版时可以[下载调试版](#开发与构建)。如果提示签名冲突，请先卸载同包名的调试版。卸载会清除已保存的电视和返回键偏好。
2. 将手机和电视连到同一个家庭网络。电视可以插网线，手机连同一路由器的 Wi-Fi。
3. 打开 TVLink，点「搜索设备」并选择电视。搜不到时，在「手动输入 IP」中填入电视的 IP 地址，点「连接」。连不上时可以直接修改地址后重试。
4. 连上后直接用「遥控」。播放手机里的文件请切换到「投屏」。要截取电视画面，点「扩展操作」→「截屏」，确认画面后点「保存」。

习惯用另一只手操作时，点「切换到左手」或「切换到右手」。默认情况下返回键跟着换边，也可以在「设置」中把它固定在一侧。应用会记住这个选择。

要换一台电视，点顶部设备名 →「断开当前设备」，再选择其他电视。在「设置」里点电视名称，可以查看型号、系统版本和连接详情。

下次打开 TVLink 会尝试连接上一次使用的电视。如果不想再自动连接，进入「设置」→「已保存的设备」→「忘记此设备」。当前连接会保留。

## 开发与构建

[![Build & Test](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml/badge.svg)](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml)

准备 **JDK 17**、**Android SDK Platform 37.2** 和 **Android Build Tools 37.0.0**，在仓库根目录的 `local.properties` 中配置 `sdk.dir`。Windows 下将 `./gradlew` 换成 `gradlew.bat`。

```bash
# 构建调试版 APK
./gradlew :androidApp:assembleDebug

# 运行测试和代码检查
./gradlew check
```

调试版也可以登录 GitHub 后从[主分支构建记录](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml?query=branch%3Amain)的 **Artifacts** 下载，解压后安装。本机签名可使用[配置模板](keystore.properties.example)，手动生成 GitHub Release 草稿见[签名与发布](AGENTS.md#正式版签名与发布)。

本地调试 APK 输出到 `clients/android/build/outputs/apk/debug/androidApp-debug.apk`。分模块检查、Python 工具测试和 Git 钩子见[工程约定](AGENTS.md#构建检查与工具)。

想了解一次按键怎样送到电视，读[架构说明](docs/architecture.md)。改界面或功能时，按[页面查找验收场景](docs/spec.md#1-导航与操作)。排查机型差异时，查[协议与真机证据](docs/re/README.md)。

## 项目说明与许可

TVLink 通过逆向分析原版应用与电视之间的通信协议独立实现，不包含原应用的代码、素材或商标。

本项目仅用于协议学习与个人设备局域网互操作，与原 App 厂商无关联。未作开源许可，未经授权不得用于商业分发。
