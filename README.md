<div align="center">
  <img src="docs/image/icon.svg" width="96" height="96" alt="TVLink 应用图标">
  <h1>TVLink</h1>
  <p>用 Android 手机或平板遥控 <b>YunOS 电视或盒子</b>，也可把手机里的照片、视频和音乐投到电视上播放。<br>手机和电视通过家里的局域网直接连接，无需注册账号。</p>
  <p>
    <a href="https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml">
      <img src="https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml/badge.svg" alt="Build &amp; Test">
    </a>
  </p>
  <p>
    支持 <b>Android 6.0 及以上版本</b> ·
    <a href="LICENSE">MIT License</a> ·
    <a href="#界面预览">界面预览</a> ·
    <a href="#能做什么">能做什么</a> ·
    <a href="#下载与使用">下载与使用</a> ·
    <a href="#开发与构建">开发与构建</a>
  </p>
</div>

## 界面预览

<div align="center">
<table>
  <tr>
    <td align="center">
      <img src="docs/image/按键遥控.png" width="200" alt="按键遥控"><br>
      <sub><b>按键遥控</b><br>长按连发 · 左右手切换</sub>
    </td>
    <td align="center">
      <img src="docs/image/触控板遥控.png" width="200" alt="触控板遥控"><br>
      <sub><b>触控板遥控</b><br>拖动移指针 · 轻点左键</sub>
    </td>
    <td align="center">
      <img src="docs/image/投屏调节.png" width="200" alt="投屏播放控制"><br>
      <sub><b>投屏播放控制</b><br>进度 · 倍速 · 音量调节</sub>
    </td>
    <td align="center">
      <img src="docs/image/截屏.png" width="200" alt="电视截屏"><br>
      <sub><b>电视截屏</b><br>单帧截取 · 5 张连拍保存</sub>
    </td>
  </tr>
</table>
</div>

<div align="center">
<table>
  <tr>
    <td align="center">
      <img src="docs/image/连接电视.png" width="200" alt="连接电视"><br>
      <sub><b>连接电视</b><br>自动搜索 · 手动输入 IP</sub>
    </td>
    <td align="center">
      <img src="docs/image/投屏页面.png" width="200" alt="本地媒体投屏"><br>
      <sub><b>本地媒体投屏</b><br>图片 · 视频 · 音频直投</sub>
    </td>
    <td align="center">
      <img src="docs/image/设置页面.png" width="200" alt="设备与设置"><br>
      <sub><b>设备与设置</b><br>设备详情 · 返回键偏好</sub>
    </td>
  </tr>
</table>
</div>

<p align="center">
  <img src="docs/image/手柄模式.png" width="680" alt="横屏游戏手柄"><br>
  <sub><b>横屏游戏手柄</b>：十字键、双摇杆与肩键布局</sub>
</p>

## 能做什么

- **多种遥控模式**：方向选择、主页、菜单、返回和音量调节，按住方向键或音量加减键可连续操作；支持左右手布局一键切换。部分电视还支持一键静音、触控板和横屏游戏手柄。
- **播放手机里的文件**：选一张本地照片、一段视频或一首歌投到电视播放，可在手机上拖动进度、切换倍速、调节音量或换文件。请选已保存到本地的文件，暂不支持手机屏幕镜像。
- **保存电视画面**：在「扩展操作」中截一张图或连拍 5 张，预览确认后点「保存」将当前画面存到手机相册。
- **发送文字指令**：部分电视的语音助手能接收「打开优酷」这样的文字指令。手机不录音，也不能直接在电视的输入框里打字。
- **设备信息与偏好设置**：在「设置」中查看电视型号、系统版本、双通道连接详情及系统属性，也可将返回键设为跟随换手或固定在左/右侧。

> [!NOTE]
> **为什么能遥控，却不能投屏或截屏？**
> 电视可能只开放了部分功能。点遥控页顶部的设备名，可以查看电视 IP 和连接状态；如果电视控制通道断开，点它旁边的「重连」即可单独重试。即使两条通道都连上，能用哪些功能仍取决于电视本身。

## 下载与使用

### 快速开始

1. 从 [GitHub Releases](https://github.com/n0ull/YunOS_TVLink/releases) 下载对应版本的 `.apk` 文件安装到手机。没有正式版时可[下载调试版](#开发与构建)。若提示签名冲突，请先卸载同包名的调试版（卸载会清除已保存的电视和返回键偏好）。
2. 将手机和电视连到同一个家庭网络。电视可以插网线，手机连同一路由器的 Wi-Fi。
3. 打开 TVLink，点「搜索设备」并选择电视。搜不到时，在「手动输入 IP」中填入电视的 IP 地址后点「连接」；连不上时可直接修改地址重试。
4. 连上后直接进入「遥控」。播放手机文件请切换到「投屏」；截取电视画面请点「扩展操作」→「截屏」，确认画面后点「保存」。

### 常用操作

- **切换左右手**：在遥控页点「切换到左手」或「切换到右手」。默认情况下返回键会跟着换边，也可以在「设置」→「返回键位置」中将其固定在左侧或右侧，应用会记住这个选择。
- **切换电视与查看详情**：点顶部设备名 →「断开当前设备」再选择其他电视。在「设置」中点电视名称，可查看型号、系统版本、连接与服务详情及系统属性。
- **关闭自动重连**：下次打开 TVLink 会自动尝试连接上一次使用的电视。若不想再自动连接，进入「设置」→「已保存的设备」→「忘记此设备」（不影响当前连接）。

## 开发与构建

准备 **JDK 17**、**Android SDK Platform 37.2** 和 **Android Build Tools 37.0.0**，在仓库根目录的 `local.properties` 中配置 `sdk.dir`。Windows 下将 `./gradlew` 换成 `gradlew.bat`。

```bash
# 构建调试版 APK
./gradlew :androidApp:assembleDebug

# 运行测试和代码检查
./gradlew check
```

- **调试版产物**：本地输出到 `clients/android/build/outputs/apk/debug/androidApp-debug.apk`；也可以登录 GitHub 后从[主分支构建记录](https://github.com/n0ull/YunOS_TVLink/actions/workflows/build.yml?query=branch%3Amain)的 **Artifacts** 下载并解压安装。
- **签名与发布**：本机签名可使用[配置模板](keystore.properties.example)，手动生成 GitHub Release 草稿见[正式版签名与发布](AGENTS.md#正式版签名与发布)。

### 深入文档

| 文档 | 内容 |
|---|---|
| [架构说明](docs/architecture.md) | 模块边界、状态流转以及一次按键如何送到电视 |
| [产品规格](docs/spec.md#1-导航与操作) | 按页面索引的交互约定、边界处理与验收场景 |
| [协议与真机证据](docs/re/README.md) | 协议报文参考与机型差异排查 |
| [工程约定](AGENTS.md#构建检查与工具) | 分模块验证命令、Python 工具测试与 Git 钩子 |

## 许可

源代码基于 [MIT License](LICENSE) 开源；界面图标使用 [Material Symbols](https://fonts.google.com/icons)（Apache-2.0）。
