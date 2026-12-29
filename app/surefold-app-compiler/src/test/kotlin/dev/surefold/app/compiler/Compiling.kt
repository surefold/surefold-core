package dev.surefold.app.compiler

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/** One diagnostic emitted by `kotlinc` with its exact source coordinate. */
internal data class CompilerDiagnostic(
    val severity: CompilerMessageSeverity,
    val message: String,
    val file: String?,
    val line: Int?,
    val column: Int?,
)

/** What compiling one or more sources with the checker loaded said. */
internal data class Compiled(
    val exit: ExitCode,
    val messages: List<String>,
    val diagnostics: List<CompilerDiagnostic> = emptyList(),
) {
    /** Every error and warning, one a line, as a build's output shows them. */
    val output: String
        get() = messages.joinToString("\n")

    val succeeded: Boolean
        get() = exit == ExitCode.OK
}

/**
 * [source] compiled in this JVM against surefold-app and what it builds on, with the checker loaded from this module's
 * classes and handed [test] and [verbose] as the Gradle plugin hands them (spec 0314). The source is written as [name]
 * to a directory made and deleted here, since the compiler reads files and a finding can name one.
 */
internal fun compile(
    source: String,
    test: Boolean = false,
    verbose: Boolean = false,
    name: String = "Snippet.kt",
): Compiled = compileFiles(mapOf(name to source), test = test, verbose = verbose)

/**
 * Multiple named [files] compiled together in one `K2JVMCompiler` invocation with the checker loaded, capturing
 * structured diagnostics including exact `file:line:column` coordinates.
 */
internal fun compileFiles(
    files: Map<String, String>,
    test: Boolean = false,
    verbose: Boolean = false,
    extraArgs: List<String> = emptyList(),
): Compiled {
    val plugin =
        requireNotNull(System.getProperty("surefold.app.compiler.plugin")) {
            "the build must pass -Dsurefold.app.compiler.plugin; see surefold-app-compiler/build.gradle.kts"
        }
    val dir = createTempDirectory("surefold-app-compiler")
    try {
        val written = files.map { (name, source) ->
            val target = dir.resolve(name)
            target.parent?.let(java.nio.file.Files::createDirectories)
            target.writeText(source)
            target.toString()
        }
        val said = Said()
        val arguments =
            K2JVMCompilerArguments().apply {
                freeArgs = written + extraArgs
                destination = dir.resolve("out").toString()
                classpath = System.getProperty("java.class.path")
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
                pluginClasspaths = plugin.split(File.pathSeparator).toTypedArray()
                pluginOptions = arrayOf("plugin:$PLUGIN_ID:test=$test", "plugin:$PLUGIN_ID:verbose=$verbose")
            }
        val exit = K2JVMCompiler().exec(said, Services.EMPTY, arguments)
        return Compiled(exit, said.messages, said.diagnostics)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

private class Said : MessageCollector {
    val messages = mutableListOf<String>()
    val diagnostics = mutableListOf<CompilerDiagnostic>()

    override fun clear() {
        messages.clear()
        diagnostics.clear()
    }

    override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR") }

    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        if (severity.isError || severity.isWarning) {
            messages += "$severity: $message"
            diagnostics +=
                CompilerDiagnostic(
                    severity = severity,
                    message = message,
                    file = location?.path,
                    line = location?.line?.takeIf { it > 0 },
                    column = location?.column?.takeIf { it > 0 },
                )
        }
    }
}
