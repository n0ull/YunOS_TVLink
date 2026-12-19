# TVLink 界面设计

用户的注意力主要在电视上。拿起手机时，应当能很快找到常用键，按下后把视线移回电视。只有第一次连接、主动管理设备或出现问题时，才需要仔细阅读手机屏幕。

本页约定各页面共用的交互与视觉规则。功能是否可用、何时跳转和如何重试，以[产品规格](docs/spec.md)为准。新增页面沿用这些规则。遇到同一类操作需要不同表达时，先检查它们的后果是否真的不同。

## 如何取舍

- **安静**。正常操作在原处反馈，连接恢复后撤下异常提示。避免让用户反复关闭弹窗。
- **克制**。先给当前任务需要的信息。设备名足以辨认目标时，把地址、版本和故障细节留给下一层。
- **可靠**。状态有证据，失败有出路。宁可说明结果未确认，也不要让用户误以为电视已经执行。
- **顺手**。方向、音量、返回等高频操作保持位置和触感稳定。长屏多出的高度留给低频入口与分组间距，避免把按键推离拇指。

冲突时依次优先保证可靠性、操作效率、信息简洁和视觉表现。留白应当帮助分组、聚焦或单手触达。移除装饰后仍应看得出下一步。

## 先判断用户要做什么

| 意图 | 表达 | 例子 |
|---|---|---|
| 立即执行 | 凸起的键面，按下时下沉，松开复位 | 音量、返回、搜索 |
| 查看或选择 | 轻量入口，展开用下箭头，进入下一层用右箭头 | 当前电视、设备信息 |
| 在互斥选项中选择 | 当前项保持内凹，辅以勾或选中标识 | 遥控模式 |
| 阅读或输入 | 平面或内凹区域。输入框有标签与焦点，静态信息不做成按键 | 连接详情、电视 IP |
| 暂时离开当前操作 | 底部面板，关闭后回到原任务 | 切换模式、查看连接、[截屏预览](docs/spec.md#s11-截屏) |
| 完成需要持续注意的任务 | 独立页面，保留进度与返回路径 | 选择电视、手动输入 IP |

轻拟物用于说明能否按下。一个操作组只突出一个重点。关闭电源等后果较大的操作明确写出对象与后果，确认规则见[遥控按键](docs/spec.md#s7-遥控按键与长按)。

## 状态和反馈

**按下、写出、执行是三件事。** 键面变化和短震动确认手机收到了输入。写入成功只说明本地发送完成。电视的回应能证明什么，取决于具体操作。连接正常也不能证明某个按键已经生效。

| 状态 | 界面响应 |
|---|---|
| 缺少条件 | 常用入口保持稳定，设备特有的扩展操作在确认可用后出现。已开始输入时保留内容，禁用提交并就近说明原因 |
| 正在处理 | 在原操作位置显示进度，阻止重复提交。可取消时提供取消入口 |
| 已确认 | 更新受影响的内容，能从界面看出结果时省去成功提示 |
| 明确失败 | 保留已有输入和选择。在错误发生处说明已知事实，给出修改、重试或返回入口 |
| 结果未确认 | 不宣称成功或失败，不自动补发可能已经执行的操作 |
| 连接异常 | 只标出受影响的连接，保留其他可用操作。恢复后收起重连入口 |

临时提示避开正在连续操作的区域。面板沿用所在页面的明暗和按键层级。空间不足时优先保留操作名称，允许换行，先收起重复的辅助说明。

### 以连接电视为例

1. **平时**只展示设备名与简短状态。有历史设备时按[冷启动规则](docs/spec.md#s3-历史与冷启动)恢复，不要求重复选台。
2. **异常时**就近说明受影响的功能。某条通道未响应，不能推断整台电视断网，也不能保证另一条通道上的指令必定执行。
3. **展开设备名**查看 IP、各通道状态和可用的恢复操作。只有正在等待自动重试时才显示倒计时。
4. **主动排查**到[设置中的设备信息](docs/spec.md#s14-设置与关于)查看型号、版本与服务详情。

[手动连接](docs/spec.md#s2-手动-ip-连接)时，先区分缺少输入、格式错误和电视没有回应。没有地址时禁用提交，格式错误时指出怎么改，连接失败时保留地址并提供重试。临时提示和就地反馈的取舍见[错误与确认](docs/spec.md#35-错误与确认)。

## 视觉基准

遥控页恒深，其他页面跟随系统明暗。使用系统字体，不做动态取色。浅色沿用相同的明暗关系和操作含义，强调文字用更深的颜色保证可读性。

| 用途 | 深色参考 | 使用范围 |
|---|---|---|
| 背景与凹槽 | `#191A1E` | 键间缝隙、信息底面 |
| 表面 | `#24252A` | 面板与分组 |
| 键面 | `#35363C` | 普通按键的中间色 |
| 主要文字 / 辅助文字 | `#F3F1EC` / `#B2B3BA` | 操作与标题 / 说明与次要状态 |
| 橙色 | `#FFB775` | 主要操作、当前选择或焦点 |
| 绿色 / 红色 | `#96D9B6` / `#FF9690` | 已确认可用 / 错误或需留意的操作 |

键面左上亮、右下暗。按下时减弱阴影，避免周围控件移动。状态同时用文字或图标表达，不仅靠颜色。

以下数值用于起稿，实际布局需在小屏和放大字体下验证。触控范围可以大于图标。

| 项目 | 建议值 |
|---|---|
| 页面标题 / 区域标题 | 22–24 / 18 sp |
| 主要操作 / 正文 / 辅助信息 | 15–16 / 14–16 / 12–13 sp |
| 页面边距 / 分组间距 / 键间距 / 图文间距 | 18–20 / 24 / 12 / 8 dp |
| 普通键 / 信息区 / 底部面板圆角 | 18 / 20 / 28 dp |
| 图标 / 最小触控范围 | 20–24 dp / 48 × 48 dp |

## 改界面从哪里开始

先按[页面找到行为和测试](docs/spec.md#1-导航与操作)。涉及多个页面的改动，先看[界面和共享逻辑的分工](docs/architecture.md#界面和共享逻辑怎样分工)。

| 要改什么 | 先看哪里 |
|---|---|
| 主标签、明暗切换、提示位置 | [TvLinkHost](clients/android/src/main/java/app/n0ull140/tvlink/host/TvLinkHost.kt) 决定当前主题和导航栏是否显示。[RemoteScreen](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteScreen.kt) 定义配色、主标签和共用底部面板 `RemoteSheet` |
| 设备名、通道状态和重连 | [DeviceConnection](clients/android/src/main/java/app/n0ull140/tvlink/host/DeviceConnection.kt) 负责共用的连接摘要和分通道操作。设备列表和手动输入见 [DevicePickerScreen](clients/android/src/main/java/app/n0ull140/tvlink/host/DevicePickerScreen.kt) |
| 换手和返回键位置 | [RemoteKeypad](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteKeypad.kt) 排列按键。`TvLinkHost.kt` 的 `ConnectedScreen` 让[设置](clients/android/src/main/java/app/n0ull140/tvlink/host/SettingsScreen.kt)里的预览与遥控使用同一份偏好 |
| 切换到触控板或横屏手柄 | [触控板](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteTouchpad.kt)复用按键区布局，[手柄](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteGamepad.kt)单独布局。两种模式都要核对[输入释放规则](docs/spec.md#s8-触控板与手柄) |
| 模式和扩展操作 | [RemoteScreen](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteScreen.kt) 选择当前面板。[输入面板](clients/android/src/main/java/app/n0ull140/tvlink/host/InputSheets.kt)处理文本指令和属性查询，[截屏面板](clients/android/src/main/java/app/n0ull140/tvlink/host/ScreenshotHostPanel.kt)处理预览与保存 |
| 投屏控件 | [CastHostPanel](clients/android/src/main/java/app/n0ull140/tvlink/host/CastHostPanel.kt) 决定各状态显示哪些控件。确认进度和音量的规则见 [S10](docs/spec.md#s10-投屏) |

### 图标与预览图

- **界面按键**使用 [RemoteIcons](clients/android/src/main/java/app/n0ull140/tvlink/host/RemoteIcons.kt) 中的本地 Material Symbols Rounded 向量。图标变更时同时核对读屏名称与触控范围。
- **桌面图标**由 [自适应图标](clients/android/src/main/res/mipmap-anydpi-v26/ic_launcher.xml) 组合[背景](clients/android/src/main/res/drawable/launcher_background.xml)、[前景](clients/android/src/main/res/drawable/launcher_foreground.xml)和[单色图层](clients/android/src/main/res/drawable/launcher_monochrome.xml)。还要核对[旧版系统图标](clients/android/src/main/res/mipmap-anydpi/ic_launcher.xml)和 README 单独使用的 [SVG](docs/image/icon.svg)。
- **界面截图**见 [README 预览](README.md#界面预览)。入口、布局或操作含义变化时，核对对应图片和图注。

## 交付前体验一遍

- 单手操作，左右换手后确认高频键位置、按住与松开的反馈。
- 核对小屏、长屏、字体放大、深浅色以及读屏时的名称和状态。输入法弹出后仍能修改和提交。
- 走通首次使用、日常恢复、局部失败、取消、重试和返回。断线与重连时检查旧操作是否意外执行。
- 分开记录原型模拟、回环验证与真机观察。需要电视画面才能确定的结果，留到真机确认。
