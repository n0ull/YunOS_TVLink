# ADR 0007　共享业务实现与平台装配

状态为已接受，日期为 2026-12-13。仅取代 [ADR 0006](0006-acceptance-test-isolation.md) 对 `:application/commonMain` 只放产品契约的限制。产品验收继续独立运行。

## 背景

旧布局把写出结果嵌在 JVM 传输类内，领域服务直接持有使用 JVM 锁的回合对象。即使某条规则只根据时间、会话和报文作决定，其他平台也要先拆出这些依赖才能复用它。

## 决策

在原有三个库中，业务实现及其需要的平台能力契约进入 `commonMain`。能力由使用它的模块定义，具体实现由平台在装配时传入。UI 经过 `TvLinkApp` 提交动作，从 `AppSnapshot` 展示结果。沿用 [ADR 0005](0005-kmp-and-ui-stack.md) 的单 Android 目标与 AndroidX Compose。

应用内部的回合、投屏控制、媒体服务和 URL 解析能力由 `:application/androidMain` 接线。连接模块自行装配发现与握手，协议模块在平台侧完成实际流读写。跨线程的短临界区需要同步、可重入且支持内联返回，`LinkLock` 作为小型平台原语单独实现。其余能力通过接口或函数传入。

## 后果

共享层可含内部实现，不扩大宿主可见范围。`:application` 以 `implementation` 引用连接和协议。纯逻辑测试随实现放入各库的 `commonTest`，由 Android host test 执行。真实锁、文件和回环 Socket 的集成测试留在 `androidHostTest`。外部验收仍只通过产品入口访问应用。

新增平台时须实现相应平台能力、真实回合与传输，补充平台装配、UI 和目标环境验证。单一 Android 目标通过检查只证明当前平台上的行为。
