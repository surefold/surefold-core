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

        val storePath =
            project.layout.buildDirectory
                .dir("surefold-graph-store/${kotlinCompilation.compilationName}")
                .get()
                .asFile
                .toPath()
        val pluginClasspathConfig =
            project.configurations.findByName("kotlinCompilerPluginClasspathMain")
                ?: project.configurations.findByName("kotlinCompilerPluginClasspath")
        val fingerprint = project.provider {
            computeInputFingerprint(
                checkerVersion = checker("version"),
                verbose = verbose.get(),
                allWarningsAsErrors = effectiveWarningsAsErrors(project, kotlinCompilation),
                // Preserve exact classpath order (order determines class resolution).
                compileClasspath = kotlinCompilation.compileDependencyFiles.files.toList(),
            )
        }
        val epoch = project.provider {
            val urls = pluginClasspathConfig?.files.orEmpty().map { file -> file.toURI().toURL() }.toTypedArray()
            invokeCurrentEpoch(urls, storePath.toAbsolutePath().toString(), fingerprint.get())
        }
        wireCompletionGate(project, kotlinCompilation, storePath, fingerprint, epoch, pluginClasspathConfig)

        return project.provider {
            listOf(
                SubpluginOption("verbose", verbose.get().toString()),
                SubpluginOption("test", "false"),
                SubpluginOption("graphStoreDir", storePath.toAbsolutePath().toString()),
                SubpluginOption("graphAttemptId", "@file"),
                SubpluginOption("graphInputFingerprint", fingerprint.get()),
            )
        }
    }

    @Suppress("LongParameterList")
    private fun wireCompletionGate(
        project: Project,
        kotlinCompilation: KotlinCompilation<*>,
        storePath: Path,
        fingerprintProvider: Provider<String>,
        epochProvider: Provider<String>,
        pluginClasspathConfig: org.gradle.api.artifacts.Configuration?,
    ) {
        val sourceFiles = kotlinCompilation.defaultSourceSet.kotlin.files
        project.tasks.named(kotlinCompilation.compileKotlinTaskName).configure { task ->
            // Track epoch as a task input: missing/corrupt committed state triggers ONE automatic fresh compile.
            task.inputs.property("surefoldGraphEpoch", epochProvider)

            val attemptFile = storePath.resolve("attempt.id")
            var currentAttempt = ""
            task.doFirst {
                Files.createDirectories(storePath)
                currentAttempt = UUID.randomUUID().toString()
                Files.writeString(attemptFile, currentAttempt)
            }
            task.doLast {
                val urls = pluginClasspathConfig?.files.orEmpty().map { file -> file.toURI().toURL() }.toTypedArray()
                val sourcePaths =
                    sourceFiles
                        .filter { entry -> entry.isFile && entry.extension == "kt" }
                        .map { entry -> entry.canonicalPath }
                        .sorted()
                        .toTypedArray()
                val attempt = currentAttempt.ifEmpty {
                    if (Files.exists(attemptFile)) Files.readString(attemptFile).trim() else ""
                }
                Files.deleteIfExists(attemptFile)
                val werror = taskWarningsAsErrors(task) ?: effectiveWarningsAsErrors(project, kotlinCompilation)
                val diagnostics =
                    invokeGate(
                        urls = urls,
                        storeDir = storePath.toAbsolutePath().toString(),
                        attemptId = attempt,
                        inputFingerprint = fingerprintProvider.get(),
                        epoch = epochProvider.get(),
                        sourcePaths = sourcePaths,
                        allWarningsAsErrors = werror,
                        restoredFromCache = task.state.skipMessage == "FROM-CACHE",
                    )
                diagnostics.forEach { line -> task.logger.error(line) }
                if (diagnostics.any { line -> line.startsWith("e:") || (werror && line.startsWith("w:")) }) {
                    throw GradleException("surefold-app graph check failed for unchanged root(s)")
                }
            }
        }
    }

    private fun invokeCurrentEpoch(urls: Array<URL>, storeDir: String, inputFingerprint: String): String {
        if (urls.isEmpty()) return "recover-${UUID.randomUUID()}"
        return try {
            URLClassLoader(urls, SurefoldCheckerPlugin::class.java.classLoader).use { loader ->
                val gateClass = loader.loadClass("dev.surefold.app.compiler.GraphGateMain")
                val method = gateClass.getMethod("currentEpoch", String::class.java, String::class.java)
                method.invoke(null, storeDir, inputFingerprint) as String
            }
        } catch (_: ReflectiveOperationException) {
            "recover-${UUID.randomUUID()}"
        }
    }

    @Suppress("LongParameterList")
    private fun invokeGate(
        urls: Array<URL>,
        storeDir: String,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        sourcePaths: Array<String>,
        allWarningsAsErrors: Boolean,
        restoredFromCache: Boolean,
    ): Array<String> {
        if (urls.isEmpty() || attemptId.isEmpty()) return emptyArray()
        URLClassLoader(urls, SurefoldCheckerPlugin::class.java.classLoader).use { loader ->
            val gateClass = loader.loadClass("dev.surefold.app.compiler.GraphGateMain")
            val method =
                gateClass.getMethod(
                    "runGate",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Array<String>::class.java,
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
                sourcePaths,
                allWarningsAsErrors,
                restoredFromCache,
            ) as Array<String>
        }
    }

    private fun taskWarningsAsErrors(task: Task): Boolean? =
        try {
            val options = task.javaClass.getMethod("getCompilerOptions").invoke(task)
            val prop = options.javaClass.getMethod("getAllWarningsAsErrors").invoke(options) as? Provider<*>
            prop?.orNull as? Boolean
        } catch (_: ReflectiveOperationException) {
            null
        }

    private fun effectiveWarningsAsErrors(project: Project, kotlinCompilation: KotlinCompilation<*>): Boolean {
        val task = project.tasks.findByName(kotlinCompilation.compileKotlinTaskName)
        task?.let(::taskWarningsAsErrors)?.let {
            return it
        }
        val kotlinExt = project.extensions.findByName("kotlin") ?: return false
        return try {
            val options = kotlinExt.javaClass.getMethod("getCompilerOptions").invoke(kotlinExt)
            val prop = options.javaClass.getMethod("getAllWarningsAsErrors").invoke(options) as? Provider<*>
            prop?.orNull as? Boolean ?: false
        } catch (_: ReflectiveOperationException) {
            false
        }
    }

    private fun computeInputFingerprint(
        checkerVersion: String,
        verbose: Boolean,
        allWarningsAsErrors: Boolean,
        compileClasspath: List<java.io.File>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("v4|$checkerVersion|$verbose|$allWarningsAsErrors|".toByteArray(Charsets.UTF_8))
        for (entry in compileClasspath) {
            hashClasspathEntry(digest, entry)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun hashClasspathEntry(digest: MessageDigest, entry: java.io.File) {
        digest.update(entry.absolutePath.toByteArray(Charsets.UTF_8))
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
