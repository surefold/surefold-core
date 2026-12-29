package dev.surefold.app.gradle

import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import java.util.UUID
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.FilesOptionKind
import org.jetbrains.kotlin.gradle.plugin.FilesSubpluginOption
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

/**
 * The half of the wiring plugin that runs inside the Kotlin compiler.
 *
 * It is a separate `Plugin` only because Gradle finds a compiler plugin by this interface; a project applies
 * `SurefoldWiringPlugin`, which applies this. The checker artifact is resolved rather than embedded, because it runs in
 * the compiler's classloader and the task in this jar runs in Gradle's — one jar for both would put `gradleApi()` in
 * front of the compiler.
 */
class SurefoldCheckerPlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) = Unit

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean = true

    override fun getCompilerPluginId(): String = PLUGIN_ID

    override fun getPluginArtifact(): SubpluginArtifact =
        SubpluginArtifact(groupId = checker("group"), artifactId = checker("artifact"), version = checker("version"))

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.target.project
        val verbose = project.extensions.getByType(SurefoldWiringExtension::class.java).verbose
        // Every compilation but main is tests: test, testFixtures and any source set a build adds for them.
        val test = kotlinCompilation.compilationName != KotlinCompilation.MAIN_COMPILATION_NAME
        if (test) {
            return project.provider {
                listOf(SubpluginOption("verbose", verbose.get().toString()), SubpluginOption("test", "true"))
            }
        }

        val storeFile =
            project.layout.buildDirectory.dir("surefold-graph-store/${kotlinCompilation.compilationName}").get().asFile
        val storePath = storeFile.toPath()
        val pluginClasspathConfig =
            project.configurations.findByName("kotlinCompilerPluginClasspathMain")
                ?: project.configurations.findByName("kotlinCompilerPluginClasspath")
        val fingerprint = project.provider {
            computeInputFingerprint(
                projectDir = project.projectDir,
                checkerVersion = checker("version"),
                verbose = verbose.get(),
                allWarningsAsErrors = effectiveWarningsAsErrors(project, kotlinCompilation),
                // Preserve exact classpath order (order determines class resolution).
                compileClasspath = kotlinCompilation.compileDependencyFiles.files.toList(),
            )
        }
        wireCompletionGate(project, kotlinCompilation, storePath, fingerprint, pluginClasspathConfig)

        return project.provider {
            listOf(
                SubpluginOption("verbose", verbose.get().toString()),
                SubpluginOption("test", "false"),
                FilesSubpluginOption("graphStoreDir", listOf(storeFile), FilesOptionKind.INTERNAL),
                SubpluginOption("graphAttemptId", "@file"),
                SubpluginOption("graphInputFingerprint", fingerprint.get()),
            )
        }
    }

    private fun wireCompletionGate(
        project: Project,
        kotlinCompilation: KotlinCompilation<*>,
        storePath: Path,
        fingerprintProvider: Provider<String>,
        pluginClasspathConfig: org.gradle.api.artifacts.Configuration?,
    ) {
        val pluginClasspathFiles =
            if (pluginClasspathConfig != null) project.files(pluginClasspathConfig) else project.files()
        val storeDirString = storePath.toAbsolutePath().toString()
        val committedDirFile = storePath.resolve("committed").toFile()
        val attemptFile = storePath.resolve("attempt.id").toFile()
        val projectDirPath = project.projectDir.canonicalPath
        val werrorProvider = project.provider { effectiveWarningsAsErrors(project, kotlinCompilation) }
        val suppressProvider = project.provider { effectiveSuppressWarnings(project, kotlinCompilation) }

        project.tasks.named(kotlinCompilation.compileKotlinTaskName).configure { task ->
            // Dedicated committed/ outputs.dir pairs deterministic committed.bin with .class outputs for FROM-CACHE.
            task.outputs.dir(committedDirFile)
            // Capture the task's actual Kotlin sources (includes generated/task-added, excludes non-source inputs).
            val taskSourceFiles = kotlinTaskSources(task) ?: task.inputs.sourceFiles

            var currentAttempt = ""
            task.doFirst {
                Files.createDirectories(storePath)
                Files.createDirectories(committedDirFile.toPath())
                currentAttempt = UUID.randomUUID().toString()
                Files.writeString(attemptFile.toPath(), currentAttempt)
            }
            task.doLast {
                val urls = pluginClasspathFiles.files.map { file -> file.toURI().toURL() }.toTypedArray()
                val sourcePaths =
                    taskSourceFiles.files
                        .filter { entry -> entry.isFile && entry.extension == "kt" }
                        .map { entry -> entry.canonicalPath }
                        .sorted()
                        .toTypedArray()
                val attemptPath = attemptFile.toPath()
                val attempt = currentAttempt.ifEmpty {
                    if (Files.exists(attemptPath)) Files.readString(attemptPath).trim() else ""
                }
                Files.deleteIfExists(attemptPath)
                val werror = if (taskWarningsAsErrors(task) == true) true else werrorProvider.get()
                val suppress = if (taskSuppressWarnings(task) == true) true else suppressProvider.get()
                val diagnostics =
                    invokeGate(
                        urls = urls,
                        storeDir = storeDirString,
                        attemptId = attempt,
                        inputFingerprint = fingerprintProvider.get(),
                        epoch = "deterministic",
                        projectDir = projectDirPath,
                        sourcePaths = sourcePaths,
                        allWarningsAsErrors = werror,
                        suppressWarnings = suppress,
                        restoredFromCache = task.state.skipMessage == "FROM-CACHE",
                    )
                diagnostics.forEach { line -> task.logger.error(line) }
                if (diagnostics.any { line -> line.startsWith("e:") || (werror && line.startsWith("w:")) }) {
                    throw GradleException("surefold-app graph check failed for unchanged root(s)")
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun invokeGate(
        urls: Array<URL>,
        storeDir: String,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        projectDir: String,
        sourcePaths: Array<String>,
        allWarningsAsErrors: Boolean,
        suppressWarnings: Boolean,
        restoredFromCache: Boolean,
    ): Array<String> {
        if (urls.isEmpty()) {
            throw GradleException("surefold-app graph check could not run: compiler plugin classpath is empty")
        }
        if (attemptId.isEmpty()) {
            throw GradleException("surefold-app graph check could not run: missing compilation attempt id")
        }
        URLClassLoader(urls, SurefoldCheckerPlugin::class.java.classLoader).use { loader ->
            val gateClass = loader.loadClass("dev.surefold.app.compiler.GraphGateMain")
            val method =
                gateClass.getMethod(
                    "runGate",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Array<String>::class.java,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
            @Suppress("UNCHECKED_CAST")
            return method.invoke(
                null,
                storeDir,
                attemptId,
                inputFingerprint,
                epoch,
                projectDir,
                sourcePaths,
                allWarningsAsErrors,
                suppressWarnings,
                restoredFromCache,
            ) as Array<String>
        }
    }

    private fun kotlinTaskSources(task: Task): org.gradle.api.file.FileCollection? =
        try {
            task.javaClass.getMethod("getSources").invoke(task) as? org.gradle.api.file.FileCollection
        } catch (_: ReflectiveOperationException) {
            null
        }

    private fun taskSuppressWarnings(task: Task): Boolean? = compilerFlag(task, "getSuppressWarnings", "-nowarn")

    private fun effectiveSuppressWarnings(project: Project, kotlinCompilation: KotlinCompilation<*>): Boolean =
        effectiveFlag(project, kotlinCompilation, "getSuppressWarnings", "-nowarn")

    private fun taskWarningsAsErrors(task: Task): Boolean? = compilerFlag(task, "getAllWarningsAsErrors", "-Werror")

    private fun effectiveWarningsAsErrors(project: Project, kotlinCompilation: KotlinCompilation<*>): Boolean =
        effectiveFlag(project, kotlinCompilation, "getAllWarningsAsErrors", "-Werror")

    private fun effectiveFlag(
        project: Project,
        kotlinCompilation: KotlinCompilation<*>,
        getterName: String,
        rawArg: String,
    ): Boolean {
        val task = project.tasks.findByName(kotlinCompilation.compileKotlinTaskName)
        val kotlinExt = project.extensions.findByName("kotlin")
        val taskHasRaw = task != null && hasRawArg(task, rawArg)
        val extHasRaw = kotlinExt != null && hasRawArg(kotlinExt, rawArg)
        if (taskHasRaw || extHasRaw) return true
        val taskTyped = task?.let { typedFlag(it, getterName) }
        return taskTyped ?: kotlinExt?.let { typedFlag(it, getterName) } ?: false
    }

    private fun compilerFlag(target: Any, getterName: String, rawArg: String): Boolean? =
        if (hasRawArg(target, rawArg)) true else typedFlag(target, getterName)

    private fun typedFlag(target: Any, getterName: String): Boolean? =
        try {
            val options = target.javaClass.getMethod("getCompilerOptions").invoke(target)
            val prop = options.javaClass.getMethod(getterName).invoke(options) as? Provider<*>
            prop?.orNull as? Boolean
        } catch (_: ReflectiveOperationException) {
            null
        }

    private fun hasRawArg(target: Any, rawArg: String): Boolean =
        try {
            val options = target.javaClass.getMethod("getCompilerOptions").invoke(target)
            val freeArgs =
                (options.javaClass.getMethod("getFreeCompilerArgs").invoke(options) as? Provider<*>)?.orNull as? List<*>
            freeArgs?.any { arg -> arg == rawArg } == true
        } catch (_: ReflectiveOperationException) {
            false
        }

    private fun computeInputFingerprint(
        projectDir: java.io.File,
        checkerVersion: String,
        verbose: Boolean,
        allWarningsAsErrors: Boolean,
        compileClasspath: List<java.io.File>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("v5|$checkerVersion|$verbose|$allWarningsAsErrors|".toByteArray(Charsets.UTF_8))
        for (entry in compileClasspath) {
            hashClasspathEntry(digest, projectDir, entry)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun hashClasspathEntry(digest: MessageDigest, projectDir: java.io.File, entry: java.io.File) {
        val label =
            if (entry.toPath().startsWith(projectDir.toPath())) {
                entry.relativeTo(projectDir).invariantSeparatorsPath
            } else {
                entry.name
            }
        digest.update(label.toByteArray(Charsets.UTF_8))
        digest.update(':'.code.toByte())
        when {
            entry.isFile -> {
                digest.update(entry.length().toString().toByteArray(Charsets.UTF_8))
                digest.update(':'.code.toByte())
                digest.update(entry.readBytes())
            }

            entry.isDirectory -> {
                entry
                    .walkTopDown()
                    .filter { child -> child.isFile }
                    .sortedBy { child -> child.relativeTo(entry).path }
                    .forEach { child ->
                        digest.update(child.relativeTo(entry).path.toByteArray(Charsets.UTF_8))
                        digest.update('='.code.toByte())
                        digest.update(child.readBytes())
                        digest.update(';'.code.toByte())
                    }
            }

            else -> digest.update("absent".toByteArray(Charsets.UTF_8))
        }
        digest.update('\n'.code.toByte())
    }

    private companion object {
        const val PLUGIN_ID = "dev.surefold.app"

        /** Written into this jar by its own build, so the coordinates cannot drift from the release. */
        private val coordinates: Properties by lazy {
            Properties().apply {
                SurefoldCheckerPlugin::class.java.getResourceAsStream("/checker.properties")?.use { load(it) }
                    ?: error("surefold-app-gradle was built without checker.properties; see its build script")
            }
        }

        fun checker(key: String): String = coordinates.getProperty(key) ?: error("checker.properties has no $key")
    }
}
