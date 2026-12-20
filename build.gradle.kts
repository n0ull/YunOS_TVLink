import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.reporter.ReporterType

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    // Static analysis and formatting
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
}

/** Declared project dependencies of [module] (simple names, self excluded). */
fun declaredProjectDeps(module: String): Set<String> =
    project(":$module").configurations.flatMap { it.dependencies }
        .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
        .map { it.path.substringAfterLast(':') }.filter { it != module }.toSet()

/** The final five-module dependency graph; nothing outside it may be declared. */
val targetAllowedDependencies =
    mapOf(
        "protocol" to emptySet(),
        "connection" to setOf("protocol"),
        "application" to setOf("connection", "protocol"),
        "androidApp" to setOf("application"),
        "acceptance" to setOf("application"),
    )

val checkArchitecture = tasks.register("checkArchitecture") {
    group = "verification"
    description = "Checks the five-module graph and that commonMain stays platform-free."
    val sources = fileTree("core") { include("*/src/commonMain/**/*.kt", "*/src/commonTest/**/*.kt") }
    inputs.files(sources)
    inputs.files(
        listOf(
            "clients/android/build.gradle.kts",
            "core/application/build.gradle.kts",
            "core/connection/build.gradle.kts",
            "core/protocol/build.gradle.kts",
            "acceptance/build.gradle.kts",
            "settings.gradle.kts",
        ).map { file(it) },
    )
    doLast {
        val violations = mutableListOf<String>()
        // A single Android target can resolve JVM APIs even in common sources.
        val platformPackage = Regex("""\b(android|java|javax|kotlin\.jvm|androidx\.compose|org\.jetbrains\.compose)\.""")
        val jvmDefault = Regex("""\b(System|Math|Thread|Charsets)\.|\bsynchronized\s*\(""")
        for (source in sources.sortedBy { it.path }) {
            val path = source.relativeTo(rootDir).invariantSeparatorsPath
            for (line in source.readLines()) {
                val code = line.trim().substringBefore("//")
                if (code.startsWith("*") || code.startsWith("/*")) continue
                if (platformPackage.containsMatchIn(code) || jvmDefault.containsMatchIn(code)) {
                    violations.add("$path: shared code must not depend on platform APIs: ${line.trim()}")
                }
            }
        }
        val registered = rootProject.subprojects.map { it.name }.toSet()
        val expected = targetAllowedDependencies.keys
        if (registered != expected) {
            violations.add("settings registers $registered; expected exactly the five target modules $expected.")
        }
        for ((module, allowed) in targetAllowedDependencies) {
            val actual = declaredProjectDeps(module)
            for (dependency in actual - allowed) {
                violations.add("$module depends on $dependency; allowed: $allowed.")
            }
            if (module == "protocol" && actual.isNotEmpty()) {
                violations.add("protocol must have zero project dependencies; found $actual.")
            }
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }
}

/**
 * Target-architecture gate (R6 final form).
 *
 * All five modules must stay inside the target dependency whitelist, new sources must not
 * reference old packages or Compose Multiplatform, and the real resolved
 * `:androidApp` debug runtime graph must contain only the target modules.
 */
val checkTargetArchitecture = tasks.register("checkTargetArchitecture") {
    group = "verification"
    description = "Checks new sources do not reference old code and the host runtime graph is the target graph."
    val newSourceDirs =
        listOf(
            "core/protocol/src/commonMain/kotlin",
            "core/protocol/src/commonTest/kotlin",
            "core/protocol/src/androidMain/kotlin",
            "core/connection/src/commonMain/kotlin",
            "core/connection/src/commonTest/kotlin",
            "core/connection/src/androidMain/kotlin",
            "core/application/src/commonMain/kotlin",
            "core/application/src/commonTest/kotlin",
            "core/application/src/androidMain/kotlin",
            "clients/android/src/main/java",
            "acceptance/src/androidHostTest/kotlin",
        )
    val sources = files(newSourceDirs.map { fileTree(it) { include("**/*.kt") } })
    inputs.files(sources, androidAppRuntimeGraph)
    inputs.files(
        listOf(
            "clients/android/build.gradle.kts",
            "core/application/build.gradle.kts",
            "core/connection/build.gradle.kts",
            "core/protocol/build.gradle.kts",
            "acceptance/build.gradle.kts",
            "settings.gradle.kts",
        ).map { file(it) },
    )
    doLast {
        val violations = mutableListOf<String>()
        val oldPackagePrefixes =
            listOf(
                "app.tvlink.proto",
                "app.tvlink.device",
                "app.tvlink.connection",
                "app.tvlink.coordination",
                "app.tvlink.application",
                "app.tvlink.discovery",
                "app.tvlink.ui",
                "app.tvlink.platform",
                "app.tvlink.screenshot",
                "app.tvlink.history",
                "app.tvlink.apps",
                "app.tvlink.cast",
                "app.tvlink.remote",
                "app.tvlink.dongle",
                "app.tvlink.provisioning",
                "org.jetbrains.compose",
            )
        val forbiddenImport = Regex("^\\s*import\\s+(${oldPackagePrefixes.joinToString("|")})(\\.|\\s|$)")
        for (source in sources.sortedBy { it.path }) {
            val path = source.relativeTo(rootDir).invariantSeparatorsPath
            val isHostSource = path.startsWith("clients/android/src/main/")
            val isAppSource = path.startsWith("core/application/src/")
            for (line in source.readLines()) {
                if (forbiddenImport.containsMatchIn(line)) {
                    violations.add("$path: new code must not reference old code: ${line.trim()}")
                }
                // Slice 4c: production discovery and Wi-Fi identity are owned by DeviceLink.
                val codeLine = line.substringBefore("//").trim()
                val isCommentLine = codeLine.isEmpty() || codeLine.startsWith("*") || codeLine.startsWith("/*")
                if (!isCommentLine && (isHostSource || isAppSource) && (codeLine.contains("SocketDiscovery") || codeLine.contains("WifiIdentityTracker") || codeLine.contains("productionDiscoveryInput"))) {
                    violations.add(
                        "$path: Host/AppControl must not construct SocketDiscovery, own WifiIdentityTracker or assemble productionDiscoveryInput; " +
                            "DeviceLink assembles production discovery and owns Wi-Fi identity: ${line.trim()}",
                    )
                }
            }
        }
        for ((module, allowed) in targetAllowedDependencies) {
            val actual = declaredProjectDeps(module)
            for (dependency in actual - allowed) {
                violations.add("$module depends on $dependency; target-allowed: $allowed.")
            }
        }
        // The host must stay on AndroidX Compose: Compose Multiplatform artifacts are old-code surface.
        val androidAppExternalGroups = project(":androidApp").configurations.flatMap { it.dependencies }
            .filterIsInstance<org.gradle.api.artifacts.ExternalModuleDependency>()
            .map { it.group }.toSet()
        if (androidAppExternalGroups.any { it?.startsWith("org.jetbrains.compose") == true }) {
            violations.add("androidApp depends on org.jetbrains.compose artifacts; use AndroidX Compose.")
        }
        // Real resolved runtime graph of the host (exported by a task in :androidApp).
        val graphLines = androidAppRuntimeGraph.get().readLines().filter { it.isNotBlank() }
        val runtimeProjects = graphLines.filter { it.startsWith("project ") }.map { it.removePrefix("project ") }.toSet()
        val expectedProjects = setOf(":androidApp", ":application", ":connection", ":protocol")
        for (dependency in runtimeProjects - expectedProjects) {
            violations.add("androidApp debug runtime graph contains $dependency; only target modules may appear.")
        }
        for (expected in expectedProjects - ":androidApp") {
            if (expected !in runtimeProjects) {
                violations.add("androidApp debug runtime graph is missing $expected.")
            }
        }
        for (line in graphLines.filter { it.startsWith("external ") }) {
            val coordinate = line.removePrefix("external ")
            if (coordinate.startsWith("org.jetbrains.compose")) {
                violations.add("androidApp debug runtime graph contains Compose Multiplatform artifact $coordinate.")
            }
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }
}

// Resolve classpaths in tasks of their owning projects so Gradle can hold the project lock.
// AGP compile configurations only disambiguate their Android library variants when the
// consumer asks for artifactType=android-classes-jar (the compile tasks do this
// internally), so exports resolve through an artifact view carrying that attribute.
fun Project.exportContractClasspath(configurationName: String, artifactType: String? = "android-classes-jar"): Provider<File> {
    val destination = layout.buildDirectory.file("contract-classpaths/$configurationName.txt")
    val ownerConfigurations = configurations
    val taskName = "write${configurationName.replaceFirstChar { it.uppercaseChar() }}ForContracts"
    return tasks.register(taskName) {
        val classpath = ownerConfigurations.named(configurationName)
        val files: org.gradle.api.file.FileCollection =
            if (artifactType == null) {
                classpath.get()
            } else {
                classpath.get().incoming.artifactView {
                    attributes.attribute(
                        org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE,
                        artifactType,
                    )
                }.files
            }
        inputs.files(files)
        outputs.file(destination)
        doLast {
            val file = destination.get().asFile
            file.parentFile.mkdirs()
            file.writeText(files.asPath)
        }
    }.map { destination.get().asFile }
}

/** Writes the real resolved component list of one configuration (project paths + external coordinates). */
fun Project.exportRuntimeGraph(configurationName: String): Provider<File> {
    val destination = layout.buildDirectory.file("contract-classpaths/$configurationName.txt")
    val ownerConfigurations = configurations
    val taskName = "write${configurationName.replaceFirstChar { it.uppercaseChar() }}ForContracts"
    return tasks.register(taskName) {
        val classpath = ownerConfigurations.named(configurationName)
        // 通过 artifact view 指定 variant，而不是改 configuration 自身的 attributes：
        // 这个 task 可能在 configuration 已被别的 task 解析并锁定之后才创建，那时再改会直接失败。
        // 独立解析仍需要 'jar' artifact type，KMP Android 库把 runtime classes 发布成这个 variant。
        val files =
            classpath
                .get()
                .incoming
                .artifactView {
                    attributes.attribute(
                        org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE,
                        "jar",
                    )
                }.files
        inputs.files(files)
        outputs.file(destination)
        doLast {
            val lines =
                classpath.get().incoming.resolutionResult.allComponents.map { component ->
                    when (val id = component.id) {
                        is org.gradle.api.artifacts.component.ProjectComponentIdentifier -> "project ${id.projectPath}"
                        is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> "external ${id.group}:${id.module}:${id.version}"
                        else -> "other ${component.id}"
                    }
                }.sorted()
            val file = destination.get().asFile
            file.parentFile.mkdirs()
            file.writeText(lines.joinToString("\n") + "\n")
        }
    }.map { destination.get().asFile }
}

val compilerContractClasspath = project(":application").exportContractClasspath("kotlinCompilerClasspath", artifactType = null)
val hostContractClasspath = project(":androidApp").exportContractClasspath("debugCompileClasspath")
// The host-test compile configuration cannot be resolved standalone (its variant
// attributes are only completed by the compile task), so acceptance fixtures run
// against its androidMain compile classpath: same product dependency (:application),
// differing only in test-only libraries the fixtures never reference.
val acceptanceContractClasspath = project(":acceptance").exportContractClasspath("androidCompileClasspath")
val applicationContractClasspath = project(":application").exportContractClasspath("androidCompileClasspath")
val connectionContractClasspath = project(":connection").exportContractClasspath("androidCompileClasspath")
val protocolContractClasspath = project(":protocol").exportContractClasspath("androidCompileClasspath")
val androidAppRuntimeGraph = project(":androidApp").exportRuntimeGraph("debugRuntimeClasspath")

val checkDomainContracts = tasks.register("checkDomainContracts") {
    group = "verification"
    description = "Compiles consumer examples to verify product-contract visibility boundaries."
    dependsOn(
        ":protocol:compileAndroidHostTest",
        ":connection:compileAndroidHostTest",
        ":application:compileAndroidHostTest",
        ":acceptance:compileAndroidHostTest",
        ":androidApp:compileDebugKotlin",
    )
    inputs.files(
        compilerContractClasspath,
        hostContractClasspath,
        acceptanceContractClasspath,
        applicationContractClasspath,
        connectionContractClasspath,
        protocolContractClasspath,
    )
    doLast {
        val compiler = compilerContractClasspath.get().readText()
        val hostClasspath = hostContractClasspath.get().readText()
        val acceptanceClasspath = acceptanceContractClasspath.get().readText()
        val applicationClasspath = applicationContractClasspath.get().readText()
        val connectionClasspath = connectionContractClasspath.get().readText()
        val protocolClasspath = protocolContractClasspath.get().readText()
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = File(System.getProperty("java.home"), "bin/$javaName").absolutePath
        val directory = layout.buildDirectory.dir("contract-fixtures").get().asFile.apply { mkdirs() }
        fun compile(
            name: String,
            source: String,
            classpath: String,
            shouldPass: Boolean,
            vararg diagnostics: String,
        ) {
            val input = File(directory, "$name.kt").apply { writeText(source) }
            val output = File(directory, name).apply { mkdirs() }
            val process = ProcessBuilder(
                java, "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-jvm-target", "11", "-classpath", classpath,
                "-d", output.absolutePath, input.absolutePath,
            ).redirectErrorStream(true).start()
            val result = process.inputStream.bufferedReader().readText()
            val passed = process.waitFor() == 0
            File(directory, "$name.log").writeText(result)
            val diagnosticMatched = diagnostics.isEmpty() || diagnostics.any { result.contains(it) }
            check(passed == shouldPass && (shouldPass || diagnosticMatched)) {
                "$name did not produce its required contract verdict:\n$result"
            }
            logger.lifecycle("Contract fixture $name: ${if (shouldPass) "compiled" else "rejected as required"}")
        }
        val assemble =
            """
            import app.tvlink.app.PlatformServices
            import app.tvlink.app.TvLinkApp
            import app.tvlink.app.createApp

            fun assemble(services: PlatformServices): TvLinkApp = createApp(services)
            """.trimIndent()
        val readAndAct =
            """
            import app.tvlink.app.AppSnapshot
            import app.tvlink.app.Channel
            import app.tvlink.app.Tab
            import app.tvlink.app.TvLinkApp
            import app.tvlink.app.historyFailureMessage

            fun readViews(snapshot: AppSnapshot): List<Any?> =
                listOf(
                    snapshot.devices, snapshot.idc, snapshot.ib, snapshot.remote, snapshot.cast,
                    snapshot.screenshot, snapshot.apps, snapshot.property, snapshot.notices,
                    snapshot.history, snapshot.settings,
                )

            fun act(app: TvLinkApp) {
                app.searchDevices()
                app.retry(Channel.IDC, 1L)
                app.openTab(Tab.REMOTE)
                app.acknowledgeNotice(1L)
            }

            suspend fun lifecycle(app: TvLinkApp) {
                app.start()
                val report = app.close()
                val message: String? = report.historyFailureMessage
            }
            """.trimIndent()
        // Positives: Host and Acceptance assemble the app and read every domain view;
        // :application itself may use DeviceLink and Protocol types.
        compile("host-assembles-app", assemble, hostClasspath, true)
        compile("acceptance-assembles-app", assemble, acceptanceClasspath, true)
        compile("host-reads-snapshot", readAndAct, hostClasspath, true)
        compile("acceptance-reads-snapshot", readAndAct, acceptanceClasspath, true)
        compile(
            "application-uses-link",
            """
            import app.tvlink.link.Channel
            import app.tvlink.link.EffectiveRoute

            fun routeId(route: EffectiveRoute): Long = route.selectionId
            fun lane(): Channel = Channel.IDC
            """.trimIndent(),
            applicationClasspath,
            true,
        )
        compile(
            "application-uses-protocol",
            """
            import app.tvlink.protocol.IdcConst

            fun port(): Int = IdcConst.TCP_PORT
            """.trimIndent(),
            applicationClasspath,
            true,
        )
        compile(
            "connection-uses-protocol",
            """
            import app.tvlink.protocol.IdcConst

            fun port(): Int = IdcConst.TCP_PORT
            """.trimIndent(),
            connectionClasspath,
            true,
        )
        compile(
            "protocol-uses-coroutines",
            """
            import kotlinx.coroutines.CoroutineDispatcher

            fun take(dispatcher: CoroutineDispatcher): CoroutineDispatcher = dispatcher
            """.trimIndent(),
            protocolClasspath,
            true,
        )
        // Negatives: DeviceLink and Protocol stay behind the product contract.
        compile("host-link-device-selection", "import app.tvlink.link.DeviceSelection\nfun bypass(s: DeviceSelection) = s", hostClasspath, false, "unresolved reference 'DeviceSelection'")
        compile("host-link-socket-discovery", "import app.tvlink.link.SocketDiscovery\nfun bypass(s: SocketDiscovery) = s", hostClasspath, false, "unresolved reference 'SocketDiscovery'")
        compile("host-link-effective-route", "import app.tvlink.link.EffectiveRoute\nfun bypass(r: EffectiveRoute) = r", hostClasspath, false, "unresolved reference 'EffectiveRoute'")
        compile("acceptance-link-device-selection", "import app.tvlink.link.DeviceSelection\nfun bypass(s: DeviceSelection) = s", acceptanceClasspath, false, "unresolved reference 'DeviceSelection'")
        compile("host-protocol-idc-transport", "import app.tvlink.protocol.IdcTransport\nfun bypass(t: IdcTransport) = t", hostClasspath, false, "unresolved reference 'IdcTransport'")
        compile("acceptance-protocol-idc-codec", "import app.tvlink.protocol.IdcCodec\nfun bypass(c: IdcCodec) = c", acceptanceClasspath, false, "unresolved reference 'IdcCodec'")
        compile("host-protocol-ib-transport", "import app.tvlink.protocol.IbTransport\nfun bypass(t: IbTransport) = t", hostClasspath, false, "unresolved reference 'IbTransport'")
        // Shared channel capabilities must remain invisible to both product consumers.
        for ((consumer, classpath) in mapOf("host" to hostClasspath, "acceptance" to acceptanceClasspath)) {
            compile(
                "$consumer-idc-channel",
                "import app.tvlink.protocol.IdcChannel\nfun bypass(c: IdcChannel) = c",
                classpath,
                false,
                "unresolved reference 'IdcChannel'",
            )
            compile(
                "$consumer-ib-writer",
                "import app.tvlink.link.IbWriterHandle\nfun bypass(h: IbWriterHandle) = h",
                classpath,
                false,
                "unresolved reference 'IbWriterHandle'",
            )
        }
        // Negatives: module internals are not product surface (hidden or removed both uphold the contract).
        compile("host-notice-queue", "import app.tvlink.app.NoticeQueue\nfun bypass() = NoticeQueue()", hostClasspath, false, "cannot access 'class NoticeQueue", "unresolved reference 'NoticeQueue'")
        compile("host-control-loop", "import app.tvlink.app.ControlLoop\nfun bypass(l: ControlLoop) = l", hostClasspath, false, "cannot access 'class ControlLoop", "unresolved reference 'ControlLoop'")
        compile("acceptance-cast-controller", "import app.tvlink.app.CastController\nfun bypass(c: CastController) = c", acceptanceClasspath, false, "cannot access 'interface CastController", "unresolved reference 'CastController'")
        compile("host-cast-feature", "import app.tvlink.app.CastFeature\nfun bypass(c: CastFeature) = c", hostClasspath, false, "cannot access 'class CastFeature", "unresolved reference 'CastFeature'")
        compile("acceptance-media-http-server", "import app.tvlink.app.MediaHttpServer\nfun bypass(s: MediaHttpServer) = s", acceptanceClasspath, false, "cannot access 'class MediaHttpServer", "unresolved reference 'MediaHttpServer'")
        compile("acceptance-screenshot-service", "import app.tvlink.app.ScreenshotService\nfun bypass(s: ScreenshotService) = s", acceptanceClasspath, false, "cannot access 'class ScreenshotService", "unresolved reference 'ScreenshotService'")
        compile("host-apps-service", "import app.tvlink.app.AppsService\nfun bypass(s: AppsService) = s", hostClasspath, false, "cannot access 'class AppsService", "unresolved reference 'AppsService'")
        compile("acceptance-rc-controller", "import app.tvlink.app.RcController\nfun bypass(c: RcController) = c", acceptanceClasspath, false, "cannot access 'class RcController", "unresolved reference 'RcController'")
        // Negatives: lower layers never reference the product snapshot.
        compile("connection-app-snapshot", "import app.tvlink.app.AppSnapshot\nfun bypass(s: AppSnapshot) = s", connectionClasspath, false, "unresolved reference 'AppSnapshot'")
        compile("protocol-app-snapshot", "import app.tvlink.app.AppSnapshot\nfun bypass(s: AppSnapshot) = s", protocolClasspath, false, "unresolved reference 'AppSnapshot'")
    }
}

project(":androidApp") {
    afterEvaluate { tasks.named("check") { dependsOn(checkDomainContracts) } }
}

// ---------------------------------------------------------------------------
// ktlint + detekt：统一在根工程对所有子模块生效
// 职责划分：ktlint 管「格式」，detekt 管「静态分析」，二者规则不重叠（detekt 关闭 formatting 规则集）。
// 执行：
//   ./gradlew check          # 运行全部子模块的测试 + ktlintCheck + detekt（CI 入口）
//   ./gradlew ktlintFormat    # 按 .editorconfig 自动格式化
//   ./gradlew detekt          # 仅运行 detekt
// ---------------------------------------------------------------------------
subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    apply(plugin = "dev.detekt")

    configure<KtlintExtension> {
        // 采用 ktlint 1.x；与 .editorconfig 中 ktlint_code_style = ktlint_official 配合
        version = "1.8.0"
        outputToConsole = true
        coloredOutput = true
        ignoreFailures = false
        reporters {
            reporter(ReporterType.PLAIN)
            reporter(ReporterType.HTML)
            reporter(ReporterType.SARIF)
        }
    }

    configure<DetektExtension> {
        // 在 detekt 默认规则集之上叠加 detekt.yml 中的覆盖项
        config.setFrom(files(rootProject.file("detekt.yml")))
        buildUponDefaultConfig.set(true)
        allRules.set(false)
        parallel.set(true)
        ignoreFailures.set(false)
    }

    tasks.withType<Detekt>().matching { !it.name.contains("Baseline", ignoreCase = true) }.configureEach {
        // 仅对检查任务配置 HTML/SARIF 报告（排除基线生成任务）。
        // KMP 每个源集都会生成一个 Detekt 任务，用「完整任务名」区分输出路径，避免相互覆盖。
        val taskName = name
        reports {
            html.required.set(true)
            html.outputLocation.set(layout.buildDirectory.file("reports/detekt/$taskName.html"))
            sarif.required.set(true)
            sarif.outputLocation.set(layout.buildDirectory.file("reports/detekt/$taskName.sarif"))
            markdown.required.set(false)
        }
    }

    plugins.withId("com.android.kotlin.multiplatform.library") {
        afterEvaluate {
            // Host tests are the module's local unit tests; make `check` run them
            // even where AGP does not wire the KMP host-test task into check itself.
            tasks.named("check") { dependsOn(tasks.named("testAndroidHostTest")) }
        }
    }

    // 将 ktlint / detekt 检查挂到 check 任务，使 `./gradlew check` 成为统一入口。
    // 放在 afterEvaluate 中，确保 androidApp 等模块的 check 任务（由各模块的 android/kotlin 插件稍后注册）已存在。
    afterEvaluate {
        tasks.named("check") {
            dependsOn(
                checkArchitecture,
                checkTargetArchitecture,
                tasks.matching { it.name.startsWith("ktlint") && it.name.endsWith("Check") },
                // 仅挂 detekt 分析任务，必须排除 detektGenerateConfig（配置生成任务）：
                // 该任务将根目录 detekt.yml 声明为自己的输出，而各模块 Detekt 任务经
                // config.setFrom(rootProject.file("detekt.yml")) 把同一文件作为输入。
                // 一旦生成任务随 check 进入任务图，Gradle 校验会判定 Detekt 任务
                // 「使用了未声明依赖的任务输出」并直接使构建失败（CI 即死于此）。
                // detekt.yml 已纳入版本管理，生成任务只会 skip，在 check 中本就不需要。
                tasks.matching {
                    it.name.startsWith("detekt") &&
                        !it.name.contains("Baseline", ignoreCase = true) &&
                        it.name != "detektGenerateConfig" &&
                        // KMP per-source-set test tasks run without type resolution, so
                        // @Test naming exemptions cannot apply there; the compilation
                        // tasks (detektHostTestAndroid) cover the same files instead.
                        !it.name.endsWith("TestSourceSet")
                },
            )
        }
    }
}

// detekt 同样排除 build/ 下的生成代码。
// 必须用 projectsEvaluated：detekt 的 KMP 集成在子项目应用 kotlin 插件后才注册自己的
// afterEvaluate 向任务追加源集目录（含 build/generated），普通 afterEvaluate 里的
// setSource 会被其覆盖；projectsEvaluated 晚于一切 afterEvaluate。
gradle.projectsEvaluated {
    subprojects {
        tasks.withType<Detekt>().matching { !it.name.contains("Baseline", ignoreCase = true) }.configureEach {
            setSource(
                source.filter { file ->
                    val p = file.absolutePath.replace('\\', '/')
                    !p.contains("/build/") && !p.contains("/generated/")
                },
            )
        }
    }
}
