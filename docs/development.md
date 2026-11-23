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

环境与启动命令见[构建与运行](../README.md#构建与运行)。局部改动按[运行反馈表](architecture/change-feedback.md#运行反馈与成本)选择任务。完整验证用 `./gradlew check :androidApp:assembleDebug :desktopApp:shadowJarDesktop`。

首次克隆运行 `git config --local core.hooksPath .githooks`。Unix 还需运行 `chmod +x .githooks/pre-commit`。提交钩子检查暂存空白，并按涉及的 Kotlin 模块运行格式检查和适用的架构检查。暂存的 Kotlin 文件要和工作副本一致。纯文档提交的钩子检查暂存差异。 [钩子实现](../.githooks/pre-commit) · [CI 工作流](../.github/workflows/build.yml)

## 本机反馈与脚本编辑

Python开发命令只用标准库（Python 3.9+；CI显式使用3.15），Java部分沿用项目JDK17。脚本位于受版控的`scripts/`；`build/`只保存运行输出。

```powershell
python -m scripts.verify apps --offline --consumer application:test --consumer shared:desktopTest
python -m unittest discover -s scripts/tests -v
```

verify依次执行所属模块的ktlintFormat、check、明确指定的消费者任务，首次失败立即停止。每次覆盖`build/verification/<module>/`中的format/module/consumers.log，尚未执行的阶段明确标为Not run。控制台只输出阶段结果及失败末尾，完整诊断留在日志。模块check使用现有编译、测试和类型感知detekt；它不代替最终完整check及双端构建。

单处源码修改用apply_patch。批量Python脚本用`from scripts.source_edit import replace_exact`后调用`replace_exact(path, before, after, expected_count=1)`；路径限定仓库内现有UTF-8文件，匹配数不符时拒绝写入，发布前再次核对文件未被其他编辑改变。它保持BOM、换行及文件模式，以临时文件替换原文件。多文件调用不是事务；调用者仍须检查实际差异和所属验证。

## 桌面回环与停止

```powershell
.\gradlew.bat --offline :desktopApp:shadowJarDesktop
python -m scripts.desktop_smoke self-test --offline
python -m scripts.desktop_smoke run --offline --max-seconds 600
python -m scripts.desktop_smoke stop --session build/desktop-smoke/<会话目录>
```

self-test使用动态本机端口，先编译`jvmSmoke`中的`SmokeProbe`，再用桌面jar副本中的真实AppStore/IDC/IB客户端核对握手、模块SYN、系统信息、两页列表、请求回显和已迁移拥有者关闭。失败不启动GUI。协议编号从已有Kotlin常量读取，缺失/重复即失败；不在临时Python脚本另抄线协议表。该自检不代表完整应用或真机验证。

run 先执行上述自检，再在生产常量指定的 127.0.0.1 端口启动模拟电视和隔离 JVM。端口占用时报告失败，模拟安装和卸载只改夹具内存。GUI 验证需要实际操作与观察。

每次运行在`build/desktop-smoke/<session>/`记录run.json、产物SHA256及日志；GUI使用jar副本、内存Preferences和该会话的user.home，正式构建产物可继续重建。正常结束删除jar副本并保留日志；删除失败写入cleanup_warning。已有临时`build/ui-smoke/*.py`不再作为运行入口，历史运行证据仍按其原始产物解释。

stop只在所选会话写停止标记；准备、自检和启动阶段交接前核对标记，阻止后续GUI启动，已经开始的编译/探测可先结算。会话复制、home或首份清单创建失败时，由分配者回滚自己的临时目录/副本；回滚失败输出明确诊断。
Python拥有者关闭自己的服务/JVM。JVM自身也监控标记及最长寿命，即使Python拥有者退出仍会在期限内停止。默认10分钟，最多30分钟；中断、超时及退出码均写入记录。这里的进程停止不证明AppStore或所有旧拥有者优雅关闭。

CI先运行开发工具测试，再执行现有check；报告上传覆盖所有模块的测试、ktlint、detekt、Android lint及编译契约日志。Windows打包后执行无GUI自检并上传其日志，不上传jar副本或隔离home。

## 当前UI约定

2026-07-24设计记录中的用户选择：连接后遥控/投屏/更多三个tab，截图/应用/设置收进更多；青色seed `#0E7490`，跟随系统深浅色，遥控tab恒深；系统字体，不做动态取色，不增加Navigation/material3-adaptive依赖。
这些是该次UI设计的决定，不确认本轮AppStore或模块拆分。具体当前导航行为以App与AppViewModel为准。

页面使用MaterialTheme颜色和形状；语义色不另建平行色板。青→紫品牌渐变由Brand集中维护，仅用于logo、搜索脉冲、遥控旋钮/摇杆等点缀。
当前图标使用AppIcons中的本地Material Symbols Rounded，来源为Google Material Design Icons项目的Symbols XML；成员按现有方式lazy缓存，需要RTL镜像时设置autoMirror。
旧设计曾选择material-icons-extended，当前实现已采用本地向量以控制依赖和构建成本；不恢复旧依赖，也不把后来实现选择写成当时用户确认。
生成pathData沿用现有ImageVector构建方式与必要格式抑制，不重新维护图标数量/文件逐项说明。新增共享组件应由真实重复支撑。

VoiceButton当前是双端共享文字输入；平台返回键、图片显示/保存、选媒体、传感器和BLE通过现有expect/actual接线。持久化与Android context归app.tvlink.platform。
共享声明变更同时更新双端actual并构建。导航/呈现需实际运行检查，Feature测试不能代替它；原生权限、媒体、GATT及传感器需要相应平台运行证据。

## 本地诊断工具

`tools/`是忽略的本地研究目录，不是构建依赖。历史真机探针使用纯标准库Python tvhelper_tool；依实际存在的工具说明运行。
旧Go工具的IB魔数及Python注释曾有十六进制转写错误；调用前以RE报告核对，不能直接将旧工具输出当作当前协议结论。
