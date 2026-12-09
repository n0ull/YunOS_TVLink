# 平台媒体能力契约

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


投屏功能由 [CastFeature](../../core/application/src/androidMain/kotlin/app/tvlink/app/CastFeature.kt) 通过共享选媒协调器 `CastPicker` 与双端适配器 `CastMediaPicker` 接收本地媒体，平台侧只通过 `PreparedCastMedia` 向 `:cast` 交付本地可读缓存或文件，`:cast` 模块不依赖 `Uri`、文件路径选择器或 `MediaStore`。 [Cast 契约](cast.md)

## 交接与作用域边界

- **共享声明**：[PlatformPicker.kt](../../core/application/src/commonMain/kotlin/app/tvlink/app/Contract.kt) 仅声明 `@Composable internal expect fun CastMediaPicker(picker: CastPicker)`。
- **状态驱动与槽位**：`CastMediaPicker` 收集 `picker.state`（`StateFlow<CastPicker.State>`）；`LaunchedEffect(request)` 在 UI 挂起前调用 `picker.claim(request)` 抢占唯一启动槽，平台选择器仅当 `phase == LAUNCHED` 时经 `picker.beginResult()` 进入准备阶段。
- **独立于 Composition 的准备作用域**：Android `ActivityResultContracts.GetContent` 回调取得 `Uri` 后，经 `picker.launchPreparation(request) { ... }` 将阻塞流拷贝与封面提取调度至 `CastFeature` 注入的 ViewModel 级协程作用域（不在 `rememberCoroutineScope()` 中运行）。页面重组或宿主配置重建取消 Composition 时，已在执行的媒体准备继续完成，再由 `picker.complete(...)` 按当前 `permitsTarget` / `permitsVisit` 接纳或释放；若准备作用域已在进入前取消，`launchPreparation` 的完成回调仍幂等回收槽位。

## 文件拷贝与选定 Uri 封面提取

- **Android 主媒体与伴随封面**：[PlatformPicker.android.kt](../../clients/android/src/main/java/app/tvlink/host/AndroidMediaPicker.kt) 在 `Dispatchers.IO` 经 `ContentResolver.openInputStream(uri)` 按 `MAX_MEDIA_BYTES = 1 GiB` 预算通过 `PreparedCastMedia.copyToCache` 写入应用私有 `cache/cast` 临时文件：
  - 当选择类型为 `CastPicker.Kind.AUDIO` 时，直接基于**当前选定 `Uri`** 使用 `MediaMetadataRetriever`（`setDataSource(context, uri)` + `embeddedPicture`，`finally` 内安全 `release()` 以兼容较早的 Android 版本）提取内嵌专辑封面，在 `MAX_COVER_BYTES = 16 MiB` 预算内写入 `"cover.png"` / `"cover.jpg"` 并随主媒体的 `cover: PreparedCastMedia?` 一同交付；提取失败或无封面时退化为无封面，不再按展示名称重查 `MediaStore`。
  - 准备阶段实时轮询 `ensureActive()` 与 `picker.canPrepare(request)` 响应取消或离开；任一提前退出、异常或取消路径均通过 `pendingCover` 与 `pending` 确保主媒体与封面临时缓存只释放一次且不泄漏。
  - 删除失败通过 `picker::recordCacheReleaseFailure` 上报并在 `hasCacheReleaseFailure` 置位后阻止后续排队。
