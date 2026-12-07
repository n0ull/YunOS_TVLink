import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import java.util.zip.ZipFile
import org.gradle.jvm.tasks.Jar
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.reporter.ReporterType

plugins {
    kotlin("multiplatform") version "2.4.21" apply false
    kotlin("plugin.compose") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("com.android.application") version "9.5.2" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.2" apply false
    id("org.jetbrains.compose") version "1.12.2" apply false
    // 静态分析与格式化
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
    id("dev.detekt") version "2.0.0-alpha.6" apply false
}

val checkArchitecture = tasks.register("checkArchitecture") {
    group = "verification"
    description = "Checks project dependencies and shared JVM import boundaries."
    val sources = files(
        fileTree(project(":shared").file("src/jvmCommonMain/kotlin")) { include("**/*.kt") },
        listOf("apps", "apps-api", "protocol", "coordination", "connection", "cast", "discovery", "screenshot-api", "screenshot", "application", "history", "history-api", "remote", "idc-business", "provisioning").map {
            fileTree(project(":$it").file("src/main/kotlin")) { include("**/*.kt") }
        },
    )
    inputs.files(sources)
    val sharedProtoPrefix = project(":shared").file("src/jvmCommonMain/kotlin/app/tvlink/proto").relativeTo(rootDir).invariantSeparatorsPath + "/"
    val protocolSrcPrefix = project(":protocol").file("src").relativeTo(rootDir).invariantSeparatorsPath + "/"
    doLast {
        val violations = mutableListOf<String>()
        val androidImport = Regex("^\\s*import\\s+android\\.")
        val applicationImport = Regex("^\\s*import\\s+app\\.tvlink\\.(ui|device|platform)(\\.|\\s|$)")
        for (source in sources.sortedBy { it.path }) {
            val path = source.relativeTo(rootDir).invariantSeparatorsPath
            val protocolSource = path.startsWith(sharedProtoPrefix) ||
                path.startsWith(protocolSrcPrefix)
            for (line in source.readLines()) {
                if (androidImport.containsMatchIn(line)) {
                    violations.add("$path: shared JVM code imports Android: ${line.trim()}")
                }
                if (protocolSource && applicationImport.containsMatchIn(line)) {
                    violations.add("$path: protocol code imports an application module: ${line.trim()}")
                }
            }
        }
        val allowedDependencies = mapOf(
            "protocol" to emptySet(),
            "coordination" to emptySet(),
            "connection" to setOf("protocol", "coordination"),
            "cast" to setOf("connection"),
            "discovery" to setOf("protocol"),
            "screenshot-api" to setOf("connection"),
            "screenshot" to setOf("screenshot-api"),
            "application" to setOf(
                "screenshot-api",
                "screenshot",
                "history",
                "history-api",
                "apps",
                "apps-api",
                "connection",
                "protocol",
            ),
            "apps-api" to setOf("connection"),
            "apps" to setOf("apps-api"),
            "history-api" to setOf("connection"),
            "history" to setOf("history-api"),
            "remote" to setOf("connection"),
            "idc-business" to setOf("connection"),
            "provisioning" to emptySet(),
            "shared" to setOf("application", "cast", "connection", "coordination", "discovery", "remote", "idc-business", "provisioning"),
        )
        for ((module, allowed) in allowedDependencies) {
            val actual = project(":$module").configurations.flatMap { it.dependencies }
                .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                .map { it.path.substringAfterLast(':') }.filter { it != module }.toSet()
            for (dependency in actual - allowed) {
                violations.add("$module depends on $dependency; allowed: $allowed. Revise docs/architecture/change-feedback.md and consumer checks together.")
            }
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }
}

/**
 * Target-architecture gate for the redesign slices.
 *
 * New sources (the packages listed here) must not import old packages, and the modules
 * they live in must stay inside the target dependency whitelist. Old modules still in
 * the same Gradle projects during the transition are allowlisted until the R6 cleanup
 * deletes them; the allowlist shrinks slice by slice, never grows.
 */
val checkTargetArchitecture = tasks.register("checkTargetArchitecture") {
    group = "verification"
    description =
        "Checks new redesign sources do not reference old code; declared dependencies stay inside the " +
            "whitelist and the host runtime graph inside the R6 transition allowlist. Desktop/settings " +
            "exit and the final runtime graph are R6 items (see docs/redesign/plan.md), not checked here yet."
    val newSourceDirs =
        listOf(
            "core/protocol/src/main/kotlin/app/tvlink/protocol",
            "core/connection/src/main/kotlin/app/tvlink/link",
            "core/application/src/main/kotlin/app/tvlink/app",
            "clients/android/src/main/java/app/tvlink/host",
            "acceptance/src/main/kotlin/app/tvlink/acceptance",
        )
    val sources = files(newSourceDirs.map { fileTree(it) { include("**/*.kt") } })
    inputs.files(sources)
    // Declared dependencies are enforcement inputs too: editing a build script must re-run this check.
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
            val isHostSource = path.startsWith("clients/android/src/main/java/app/tvlink/host/")
            val isAppSource = path.startsWith("core/application/src/main/kotlin/app/tvlink/app/")
            for (line in source.readLines()) {
                if (forbiddenImport.containsMatchIn(line)) {
                    violations.add("$path: new code must not reference old code: ${line.trim()}")
                }
                // Slice 4c: production discovery and Wi-Fi identity are owned by DeviceLink.
                if ((isHostSource || isAppSource) && (line.contains("SocketDiscovery") || line.contains("WifiIdentityTracker") || line.contains("productionDiscoveryInput"))) {
                    violations.add(
                        "$path: Host/AppControl must not construct SocketDiscovery, own WifiIdentityTracker or assemble productionDiscoveryInput; " +
                            "DeviceLink assembles production discovery and owns Wi-Fi identity: ${line.trim()}",
                    )
                }
            }
        }
        // Target whitelist; entries beyond the arrow are the R6 transition allowlist.
        val allowedDependencies =
            mapOf(
                "protocol" to emptySet(),
                "connection" to setOf("protocol", "coordination"),
                "application" to setOf(
                    "connection",
                    "protocol",
                    "apps-api",
                    "apps",
                    "screenshot-api",
                    "history-api",
                    "history",
                    "screenshot",
                ),
                "androidApp" to setOf("application", "shared"),
                "acceptance" to setOf("application"),
            )
        for ((module, allowed) in allowedDependencies) {
            val actual = project(":$module").configurations.flatMap { it.dependencies }
                .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                .map { it.path.substringAfterLast(':') }.filter { it != module }.toSet()
            for (dependency in actual - allowed) {
                violations.add("$module depends on $dependency; target-allowed: $allowed.")
            }
        }
        // The host must stay on AndroidX Compose: Compose Multiplatform artifacts are old-code surface.
        val androidAppExternalGroups = project(":androidApp").configurations.flatMap { it.dependencies }
            .filterIsInstance<org.gradle.api.artifacts.ExternalModuleDependency>()
            .map { it.group }.toSet()
        val usesComposeMultiplatform = androidAppExternalGroups.any { it?.startsWith("org.jetbrains.compose") == true }
        if (usesComposeMultiplatform) {
            violations.add("androidApp depends on org.jetbrains.compose artifacts; use AndroidX Compose.")
        }
        // Full runtime graph: no project outside the explicit transition allowlist may creep in.
        // The allowlist must shrink to the target modules when R6 deletes the old code.
        val runtimeAllowlist =
            setOf(
                "application",
                "shared",
                "connection",
                "protocol",
                "coordination",
                "apps",
                "apps-api",
                "screenshot",
                "screenshot-api",
                "history",
                "history-api",
                "cast",
                "discovery",
                "remote",
                "idc-business",
                "provisioning",
            )
        // Declared-dependency closure from the host: every project reachable from :androidApp.
        // (Resolving debugRuntimeClasspath here is variant-ambiguous outside AGP's own tasks.)
        fun declaredProjectDeps(module: String): Set<String> =
            project(":$module").configurations.flatMap { it.dependencies }
                .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                .map { it.path.substringAfterLast(':') }.filter { it != module }.toSet()
        val runtimeProjects = mutableSetOf<String>()
        val pending = ArrayDeque(declaredProjectDeps("androidApp"))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (runtimeProjects.add(next)) pending.addAll(declaredProjectDeps(next))
        }
        for (dependency in runtimeProjects - runtimeAllowlist) {
            violations.add("androidApp runtime graph contains $dependency; outside the R6 transition allowlist.")
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }
}

// Resolve classpaths in tasks of their owning projects so Gradle can hold the project lock.
fun Project.exportContractClasspath(configurationName: String): Provider<File> {
    val destination = layout.buildDirectory.file("contract-classpaths/$configurationName.txt")
    val ownerConfigurations = configurations
    val taskName = "write${configurationName.replaceFirstChar { it.uppercaseChar() }}ForContracts"
    return tasks.register(taskName) {
        val classpath = ownerConfigurations.named(configurationName)
        inputs.files(classpath)
        outputs.file(destination)
        doLast {
            val file = destination.get().asFile
            file.parentFile.mkdirs()
            file.writeText(classpath.get().asPath)
        }
    }.map { destination.get().asFile }
}

val compilerContractClasspath = project(":application").exportContractClasspath("kotlinCompilerClasspath")
val uiContractClasspath = project(":shared").exportContractClasspath("desktopCompileClasspath")
val engineContractClasspath = project(":application").exportContractClasspath("compileClasspath")
val domainContractClasspath = project(":screenshot").exportContractClasspath("compileClasspath")
val screenshotJar = project(":screenshot").layout.buildDirectory.file("libs/screenshot.jar")

val checkDomainContracts = tasks.register("checkDomainContracts") {
    group = "verification"
    description = "Compiles consumer examples to verify domain and UI visibility boundaries."
    dependsOn(":protocol:jar", ":application:jar", ":cast:jar", ":connection:jar", ":discovery:jar", ":screenshot:jar", ":shared:compileKotlinDesktop")
    inputs.files(compilerContractClasspath, uiContractClasspath, engineContractClasspath, domainContractClasspath, screenshotJar)
    doLast {
        val compiler = compilerContractClasspath.get().readText()
        val uiClasspath = uiContractClasspath.get().readText()
        val engineClasspath = engineContractClasspath.get().readText()
        val domainClasspath = domainContractClasspath.get().readText() + File.pathSeparator + screenshotJar.get().asFile
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = File(System.getProperty("java.home"), "bin/$javaName").absolutePath
        val directory = layout.buildDirectory.dir("contract-fixtures").get().asFile.apply { mkdirs() }
        fun compile(name: String, source: String, classpath: String, shouldPass: Boolean, diagnostic: String = "") {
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
            check(passed == shouldPass && (shouldPass || result.contains(diagnostic))) {
                "$name did not produce its required contract verdict:\n$result"
            }
            logger.lifecycle("Contract fixture $name: ${if (shouldPass) "compiled" else "rejected as required"}")
        }
        compile("ui-view", "fun render(view: app.tvlink.screenshot.ScreenshotView) = view.capture", uiClasspath, true)
        compile("application-engine", "fun read(engine: app.tvlink.screenshot.Screenshot) = engine.initialView", engineClasspath, true)
        compile("ui-engine", "fun bypass(engine: app.tvlink.screenshot.Screenshot) = engine.initialView", uiClasspath, false, "Screenshot")
        compile("private-state", "fun bypass(engine: app.tvlink.screenshot.Screenshot) = engine.operation", engineClasspath, false, "operation")
        compile("ui-history-view", "fun render(view: app.tvlink.history.HistoryView) = view.status", uiClasspath, true)
        compile("application-history-engine", "fun read(engine: app.tvlink.history.History) = engine.initialView", engineClasspath, true)
        compile("ui-history-engine", "fun bypass(engine: app.tvlink.history.History) = engine.initialView", uiClasspath, false, "History")
        compile("history-private-state", "fun bypass(engine: app.tvlink.history.History) = engine.latest", engineClasspath, false, "latest")
        compile("ui-apps-view", "fun render(view: app.tvlink.apps.AppsView) = view.apps", uiClasspath, true)
        compile("application-apps-engine", "fun read(engine: app.tvlink.apps.Apps) = engine.initialView", engineClasspath, true)
        compile("ui-apps-engine", "fun bypass(engine: app.tvlink.apps.Apps) = engine.initialView", uiClasspath, false, "Apps")
        compile("apps-private-state", "fun bypass(engine: app.tvlink.apps.Apps) = engine.list", engineClasspath, false, "list")
        compile("domain-app", "fun bypass(view: app.tvlink.application.AppView) = view.revision", domainClasspath, false, "application")
        compile(
            "application-connection-access",
            """
            fun idc(selection: app.tvlink.device.DeviceSelection): app.tvlink.connection.IdcAccess = selection.idcAccess
            fun ib(selection: app.tvlink.device.DeviceSelection): app.tvlink.connection.IbAccess = selection.ibAccess
            """.trimIndent(),
            engineClasspath,
            true,
        )
        compile(
            "external-native-idc",
            "fun bypass(selection: app.tvlink.device.DeviceSelection) = selection.connection",
            uiClasspath,
            false,
            "cannot access 'val connection:",
        )
        compile(
            "ui-discovery",
            "fun read(discovery: app.tvlink.discovery.Discovery) = discovery.state",
            uiClasspath,
            true,
        )
        compile(
            "external-mdns",
            "fun bypass() = app.tvlink.discovery.Mdns.SERVICE",
            uiClasspath,
            false,
            "Mdns",
        )
        compile(
            "discovery-private-scan",
            "fun bypass(device: app.tvlink.discovery.Discovery.FoundDevice) = device.scanId",
            uiClasspath,
            false,
            "scanId",
        )
        compile(
            "ui-cast",
            "fun read(cast: app.tvlink.cast.CastFeature) = cast.state",
            uiClasspath,
            true,
        )
        compile(
            "external-cast-controller",
            "fun bypass() = app.tvlink.cast.CastController(\"127.0.0.1\")",
            uiClasspath,
            false,
            "CastController",
        )
        compile(
            "external-media-http-server",
            "fun bypass() = app.tvlink.cast.MediaHttpServer()",
            uiClasspath,
            false,
            "MediaHttpServer",
        )
    }
}

project(":shared") {
    afterEvaluate { tasks.named("check") { dependsOn(checkDomainContracts) } }
}

// ---------------------------------------------------------------------------
// ktlint + detekt：统一在根工程对所有子模块（shared / androidApp / desktopApp）生效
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
        // 排除构建产物与生成代码（要求 #4）由 .editorconfig 的 [**/build/**] 段统一实现。
        // 此前的 filter 闭包对 KMP 源集检查任务不生效（build/generated 被注册为源集根，
        // 实测 ActualResourceCollectors.kt 等生成文件仍被检查），故移除，避免「看似已排除」的假象。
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
                        it.name != "detektGenerateConfig"
                },
            )
        }
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        tasks.named<Jar>("jar") {
            dependsOn(tasks.named("compileKotlin"))
            doLast {
                val hasKotlinSources =
                    fileTree("src/main/kotlin") { include("**/*.kt") }.files.isNotEmpty()
                if (!hasKotlinSources) return@doLast
                val jarFile = archiveFile.get().asFile
                val hasClasses =
                    ZipFile(jarFile).use { zip ->
                        zip.entries().asSequence().any { !it.isDirectory && it.name.endsWith(".class") }
                    }
                check(hasClasses) {
                    "$path produced ${jarFile.name} (${jarFile.length()} bytes) with no compiled .class entries"
                }
            }
        }
    }
}

// 要求 #4 同样适用于 detekt：排除 build/ 下的生成代码（Compose 资源生成器产出的
// Res.kt / ActualResourceCollectors.kt 等，其风格由生成器决定，不应由人工源码规则裁决）。
// 必须用 projectsEvaluated：detekt 的 KMP 集成在子项目应用 kotlin 插件后才注册自己的
// afterEvaluate 向任务追加源集目录（含 build/generated），普通 afterEvaluate 里的
// setSource 会被其覆盖（实测 Res.kt 仍被分析）；projectsEvaluated 晚于一切 afterEvaluate。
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
