# 开发约定

先按任务找到所属契约、源码入口和反馈。 [架构索引](architecture.md#职责与阅读入口)

## 文档归属

| 要找或更新的内容 | 入口 |
|---|---|
| 现行接口、边界与迁移 | [所属契约](architecture.md#职责与阅读入口) |
| 报文、固件观察与逆向来源 | [RE 索引](re/README.md) |
| 有日期的实机设备观察 | [2026 年 7 月设备实测](history/device-validation-2026-07.md) |
| 阻塞 Socket 与 FIFO 设计取舍 | [I/O 线程模型 ADR](adr/0001-io-threading-model.md) |

## 修改与记录

以源码确认正常调用路径。普通修改从拥有者和明确依赖进入。契约调整说明旧承诺、新承诺、消费者、迁移和反馈。长期且难逆转的取舍用短 ADR 记录。独立审查的输入与隔离方式见[反馈契约](architecture/change-feedback.md#独立审查)。

## 构建与提交

环境与启动命令见[构建与运行](../README.md#构建与运行)。局部改动按[运行反馈表](architecture/change-feedback.md#运行反馈与成本)选择任务。完整验证用 `./gradlew check :androidApp:assembleDebug`。

首次克隆运行 `git config --local core.hooksPath .githooks`。Unix 还需运行 `chmod +x .githooks/pre-commit`。提交钩子检查暂存空白，并按涉及的 Kotlin 模块运行格式检查和适用的架构检查。暂存的 Kotlin 文件要和工作副本一致。纯文档提交的钩子检查暂存差异。 [钩子实现](../.githooks/pre-commit) · [CI 工作流](../.github/workflows/build.yml)

## 本机反馈与脚本编辑

Python开发命令只用标准库（Python 3.9+；CI显式使用3.15），Java部分沿用项目JDK17。脚本位于受版控的`scripts/`；`build/`只保存运行输出。

```powershell
python -m scripts.verify application --offline --consumer acceptance:testAndroidHostTest
python -m unittest discover -s scripts/tests -v
```

verify依次执行所属模块的ktlintFormat、check、明确指定的消费者任务，首次失败立即停止。每次覆盖`build/verification/<module>/`中的format/module/consumers.log，尚未执行的阶段明确标为Not run。控制台只输出阶段结果及失败末尾，完整诊断留在日志。模块check使用现有编译、测试和类型感知detekt；它不代替最终完整check及双端构建。

单处源码修改用apply_patch。批量Python脚本用`from scripts.source_edit import replace_exact`后调用`replace_exact(path, before, after, expected_count=1)`；路径限定仓库内现有UTF-8文件，匹配数不符时拒绝写入，发布前再次核对文件未被其他编辑改变。它保持BOM、换行及文件模式，以临时文件替换原文件。多文件调用不是事务；调用者仍须检查实际差异和所属验证。

## 回环验收

桌面端与 Compose Multiplatform 已随 R6 删除。回环验收统一走 `:acceptance:testAndroidHostTest`：平台替身经 `PlatformServices` 注入、回环电视直接选回环地址并经 `ConnectionPorts` 覆盖端口，真机冒烟见[切片 10 门禁 #4](redesign/plan.md#r6-发布门禁)。

## 当前UI约定

2026-07-24设计记录中的用户选择：连接后遥控/投屏/更多三个tab，截图/应用/设置收进更多；青色seed `#0E7490`，跟随系统深浅色，遥控tab恒深；系统字体，不做动态取色，不增加Navigation/material3-adaptive依赖。
这些是该次UI设计的决定。具体当前导航行为以 TvLinkHost 与 TvLinkHostViewModel 为准。

页面使用MaterialTheme颜色和形状；语义色不另建平行色板。青→紫品牌渐变由Brand集中维护，仅用于logo、搜索脉冲、遥控旋钮/摇杆等点缀。
当前图标使用AppIcons中的本地Material Symbols Rounded，来源为Google Material Design Icons项目的Symbols XML；成员按现有方式lazy缓存，需要RTL镜像时设置autoMirror。
旧设计曾选择material-icons-extended，当前实现已采用本地向量以控制依赖和构建成本；不恢复旧依赖，也不把后来实现选择写成当时用户确认。
生成pathData沿用现有ImageVector构建方式与必要格式抑制，不重新维护图标数量/文件逐项说明。新增共享组件应由真实重复支撑。

VoiceButton经 TvLinkApp.textCommand 提交文字；平台返回键、图片显示/保存与选媒体由 Android 宿主实现（app.tvlink.host），BLE 配网已随旧实现删除。
契约声明位于 :application 的 commonMain，平台实现位于 androidMain 与 :androidApp 宿主，变更时同步构建受影响模块。导航/呈现需实际运行检查，Feature测试不能代替它；原生权限与媒体选择需要相应平台运行证据。

## 本地诊断工具

`tools/`是忽略的本地研究目录，不是构建依赖。历史真机探针使用纯标准库Python tvhelper_tool；依实际存在的工具说明运行。
旧Go工具的IB魔数及Python注释曾有十六进制转写错误；调用前以RE报告核对，不能直接将旧工具输出当作当前协议结论。
