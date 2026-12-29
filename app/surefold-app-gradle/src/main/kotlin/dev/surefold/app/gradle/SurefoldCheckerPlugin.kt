package dev.surefold.app.gradle

import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import java.util.UUID
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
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

        val storeDir = project.layout.buildDirectory.dir("surefold-graph-store/${kotlinCompilation.compilationName}")
        val fingerprint = project.provider {
            computeInputFingerprint(
                checkerVersion = checker("version"),
                verbose = verbose.get(),
                allWarningsAsErrors = allWarningsAsErrors(project),
            )
        }
        wireCompletionGate(project, kotlinCompilation, storeDir.get().asFile.toPath(), fingerprint)

        return project.provider {
            listOf(
                SubpluginOption("verbose", verbose.get().toString()),
                SubpluginOption("test", "false"),
                SubpluginOption("graphStoreDir", storeDir.get().asFile.absolutePath),
                SubpluginOption("graphAttemptId", "@file"),
                SubpluginOption("graphInputFingerprint", fingerprint.get()),
            )
        }
    }

    private fun wireCompletionGate(
        project: Project,
        kotlinCompilation: KotlinCompilation<*>,
        storePath: java.nio.file.Path,
        fingerprintProvider: Provider<String>,
    ) {
        val sourceDirs =
            project.extensions
                .getByType(SourceSetContainer::class.java)
                .getByName(kotlinCompilation.compilationName)
                .allSource
                .srcDirs
        val pluginClasspathConfig =
            project.configurations.findByName("kotlinCompilerPluginClasspathMain")
                ?: project.configurations.findByName("kotlinCompilerPluginClasspath")
        val werror = allWarningsAsErrors(project)

        project.tasks.named(kotlinCompilation.compileKotlinTaskName).configure { task ->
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
                    sourceDirs
                        .flatMap { dir ->
                            if (dir.exists()) {
                                dir.walkTopDown()
                                    .filter { it.isFile && it.extension == "kt" }
                                    .map { it.canonicalPath }
                                    .toList()
                            } else {
                                emptyList()
                            }
                        }
                        .sorted()
                        .toTypedArray()
                val attempt = currentAttempt.ifEmpty {
                    if (Files.exists(attemptFile)) Files.readString(attemptFile).trim() else ""
                }
                Files.deleteIfExists(attemptFile)
                val diagnostics =
                    invokeGate(
                        urls = urls,
                        storeDir = storePath.toAbsolutePath().toString(),
                        attemptId = attempt,
                        inputFingerprint = fingerprintProvider.get(),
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

    private fun invokeGate(
        urls: Array<java.net.URL>,
        storeDir: String,
        attemptId: String,
        inputFingerprint: String,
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
                sourcePaths,
                allWarningsAsErrors,
                restoredFromCache,
            ) as Array<String>
        }
    }

    private fun allWarningsAsErrors(project: Project): Boolean {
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
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val raw = "v1|$checkerVersion|$verbose|$allWarningsAsErrors"
        return HexFormat.of().formatHex(digest.digest(raw.toByteArray(Charsets.UTF_8)))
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
