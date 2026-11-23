/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2016-2017 Artur Bosch & Contributors
 * Adapted from the analysis environment in Detekt v2.0.0-alpha.6.
 */

package dev.detekt.core.settings

import com.intellij.openapi.util.Disposer
import com.intellij.pom.PomModel
import com.intellij.pom.tree.TreeAspect
import dev.detekt.core.parser.createCompilerConfiguration
import dev.detekt.parser.DetektPomModel
import dev.detekt.tooling.api.spec.CompilerSpec
import dev.detekt.tooling.api.spec.LoggingSpec
import dev.detekt.tooling.api.spec.ProjectSpec
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.cli.common.config.kotlinSourceRoots
import org.jetbrains.kotlin.cli.jvm.config.jvmClasspathRoots
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.config.friendPaths
import org.jetbrains.kotlin.config.jdkHome
import org.jetbrains.kotlin.config.jvmTarget
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtFile

/** Retains the JVM source-set hierarchy when Detekt analyzes the shared module. */
internal class EnvironmentFacade(
    projectSpec: ProjectSpec,
    compilerSpec: CompilerSpec,
    loggingSpec: LoggingSpec,
) : EnvironmentAware, AutoCloseable {
    private val disposable = Disposer.newDisposable()
    private val sourceModules = mutableListOf<KaSourceModule>()
    private val configuration =
        createCompilerConfiguration(
            projectSpec.inputPaths.toList(),
            compilerSpec.classpath,
            compilerSpec.apiVersion,
            compilerSpec.languageVersion,
            compilerSpec.jvmTarget,
            compilerSpec.jdkHome,
            compilerSpec.freeCompilerArgs,
            compilerDiagnostics(loggingSpec),
        )

    override val languageVersionSettings: LanguageVersionSettings
        get() = configuration.languageVersionSettings

    @OptIn(KaExperimentalApi::class)
    override val ktFiles: List<KtFile>
        get() = sourceModules.flatMap { it.psiRoots.filterIsInstance<KtFile>() }

    init {
        buildStandaloneAnalysisAPISession(disposable) {
            registerProjectService(TreeAspect::class.java)
            registerProjectService(PomModel::class.java, DetektPomModel(project))
            configuration.putIfAbsent(CommonConfigurationKeys.MODULE_NAME, "shared")

            buildKtModuleProvider {
                val jvmPlatform = JvmPlatforms.jvmPlatformByTargetVersion(configuration.jvmTarget ?: JvmTarget.DEFAULT)
                platform = jvmPlatform
                val jdk =
                    configuration.jdkHome?.let { home ->
                        buildKtSdkModule {
                            libraryName = "jdk"
                            platform = jvmPlatform
                            addBinaryRootsFromJdkHome(home.toPath(), isJre = false)
                        }
                    }
                val libraries =
                    buildKtLibraryModule {
                        libraryName = "regularDependencies"
                        platform = jvmPlatform
                        addBinaryRoots(configuration.jvmClasspathRoots.map { it.toPath() })
                    }
                val friends =
                    configuration.friendPaths.takeIf { it.isNotEmpty() }?.let { paths ->
                        buildKtLibraryModule {
                            libraryName = "friendDependencies"
                            platform = jvmPlatform
                            addBinaryRoots(paths.map { Path.of(it) })
                        }
                    }

                fun addSources(
                    name: String,
                    roots: List<Path>,
                    parent: KaSourceModule?,
                ): KaSourceModule? {
                    if (roots.isEmpty()) return parent
                    val module =
                        buildKtSourceModule {
                            moduleName = name
                            // Intermediate JVM sources can use Java APIs just like the platform sources.
                            platform = jvmPlatform
                            languageVersionSettings = configuration.languageVersionSettings
                            addSourceRoots(roots)
                            jdk?.let { addRegularDependency(it) }
                            addRegularDependency(libraries)
                            friends?.let {
                                addRegularDependency(it)
                                addFriendDependency(it)
                            }
                            parent?.let { addDependsOnDependency(it) }
                        }
                    addModule(module)
                    sourceModules.add(module)
                    return module
                }

                val rootsBySourceSet = configuration.kotlinSourceRoots.map { Path.of(it.path) }.groupBy(::sourceSetName)
                val common = addSources("commonMain", rootsBySourceSet["commonMain"].orEmpty(), null)
                val jvmCommon = addSources("jvmCommonMain", rootsBySourceSet["jvmCommonMain"].orEmpty(), common)
                val platformRoots =
                    rootsBySourceSet
                        .filterKeys { it != "commonMain" && it != "jvmCommonMain" }
                        .values
                        .flatten()
                addSources("platformMain", platformRoots, jvmCommon)
            }
        }
    }

    override fun close() {
        Disposer.dispose(disposable)
    }
}

private fun sourceSetName(file: Path): String? =
    generateSequence(file.parent) { it.parent }
        .firstOrNull { it.fileName?.toString() == "kotlin" && it.parent?.parent?.fileName?.toString() == "src" }
        ?.parent
        ?.fileName
        ?.toString()

private fun compilerDiagnostics(settings: LoggingSpec): PrintStream {
    if (!settings.debug) return PrintStream(OutputStream.nullOutputStream())
    val channel = settings.errorChannel
    if (channel is PrintStream) return channel
    val output =
        object : OutputStream() {
            override fun write(value: Int) {
                channel.append(value.toChar())
            }
        }
    return PrintStream(output)
}
