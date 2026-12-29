package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import dev.surefold.junit.withClue
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/**
 * Parity tests for [GraphFragment], [validateGraph], [siteOfIn], [declarationNameSite], and [SurefoldDiagnostics]
 * against real multi-file `kotlinc` output (spec 0325).
 */
object GraphFactsSuite : Suite() {
    init {
        test("missing dependency across files matches kotlinc severity, message, file, line, column, and count") {
            val files =
                mapOf(
                    "app/App.kt" to MISSING_APP,
                    "provider/Provider.kt" to MISSING_PROVIDER,
                )
            val compiled = compileFiles(files)
            val reported = compiled.surefoldDiagnostics()

            withClue(compiled.output) {
                compiled.succeeded shouldBe false
                reported.size shouldBe 1
            }

            val diag = reported.single()
            diag.severity shouldBe CompilerMessageSeverity.ERROR
            diag.message shouldBe "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it"
            diag.file?.endsWith("app/App.kt") shouldBe true
            diag.line shouldBe 15
            diag.column shouldBe 35

            // Merged fragment built with the exact same site/root/reason inputs produces identical finding output.
            val rootSite = FactSite(file = diag.file!!, line = 14, column = 1)
            val needSite = FactSite(file = diag.file, line = diag.line, column = diag.column)
            val merged =
                GraphFragment(provides = mapOf(ROOT to rootSite, PUMP to rootSite)) +
                    GraphFragment(
                        needs =
                            listOf(
                                FactNeed(by = ROOT, key = PUMP, at = rootSite),
                                FactNeed(by = PUMP, key = MISSING, at = needSite),
                            ),
                    )
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = merged)
            findings.map { it.toComparable() } shouldBe listOf(diag.toComparable())
        }

        test("duplicate provider across files matches kotlinc severity, message, file, line, column, and count") {
            val files =
                mapOf(
                    "app/App.kt" to DUPLICATE_APP,
                    "provider/First.kt" to FIRST_PUMP,
                    "provider/Second.kt" to SECOND_PUMP,
                )
            val compiled = compileFiles(files)
            val reported = compiled.surefoldDiagnostics()

            withClue(compiled.output) {
                compiled.succeeded shouldBe true
                reported.size shouldBe 1
            }

            val diag = reported.single()
            diag.severity shouldBe CompilerMessageSeverity.WARNING
            diag.message shouldContain "Pump is provided twice; this one wins over"
            diag.file?.endsWith("app/App.kt") shouldBe true
            diag.line shouldBe 15
            diag.column shouldBe 47

            val rootSite = FactSite(file = diag.file!!, line = 10, column = 1)
            val firstSite = FactSite(file = diag.file, line = 10, column = 20)
            val winSite = FactSite(file = diag.file, line = diag.line, column = diag.column)
            val merged =
                GraphFragment(
                    provides = mapOf(ROOT to rootSite, PUMP to firstSite),
                    needs = listOf(FactNeed(by = ROOT, key = PUMP, at = rootSite)),
                ) + GraphFragment(provides = mapOf(PUMP to winSite))
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = merged)
            findings.size shouldBe 1
            findings.single().severity.toCompilerSeverity() shouldBe diag.severity
            findings.single().at.file shouldBe diag.file
            findings.single().at.line shouldBe diag.line
            findings.single().at.column shouldBe diag.column
            findings.single().message shouldContain "Pump is provided twice; this one wins over"
        }

        test("cycle across files matches kotlinc severity, message, file, line, column, and count") {
            val files =
                mapOf(
                    "app/App.kt" to CYCLE_APP,
                    "provider/Cycle.kt" to CYCLE_PROVIDERS,
                )
            val compiled = compileFiles(files)
            val reported = compiled.surefoldDiagnostics()

            withClue(compiled.output) {
                compiled.succeeded shouldBe false
                reported.size shouldBe 1
            }

            val diag = reported.single()
            diag.severity shouldBe CompilerMessageSeverity.ERROR
            diag.message shouldContain "${SUREFOLD_APP_PREFIX}cycle "
            diag.file?.endsWith("app/App.kt") shouldBe true
            diag.line shouldBe 15
            diag.column shouldBe 35

            val rootSite = FactSite(file = diag.file!!, line = 14, column = 1)
            val aSite = FactSite(file = diag.file, line = diag.line, column = diag.column)
            val merged =
                GraphFragment(
                    provides = mapOf(ROOT to rootSite, ALPHA to aSite, BETA to aSite),
                    needs = listOf(FactNeed(ALPHA, BETA, aSite), FactNeed(BETA, ALPHA, aSite)),
                )
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = merged)
            findings.size shouldBe 1
            findings.single().severity.toCompilerSeverity() shouldBe diag.severity
            findings.single().at.file shouldBe diag.file
            findings.single().at.line shouldBe diag.line
            findings.single().at.column shouldBe diag.column
            findings.single().message shouldBe "${SUREFOLD_APP_PREFIX}cycle Alpha -> Beta -> Alpha"
        }

        test("unreachable binding across files matches kotlinc severity, message, file, line, column, and count") {
            val files =
                mapOf(
                    "app/App.kt" to UNREACHABLE_APP,
                    "provider/Parts.kt" to UNREACHABLE_PARTS,
                )
            val compiled = compileFiles(files)
            val reported = compiled.surefoldDiagnostics()

            withClue(compiled.output) {
                compiled.succeeded shouldBe true
                reported.size shouldBe 1
            }

            val diag = reported.single()
            diag.severity shouldBe CompilerMessageSeverity.WARNING
            diag.message shouldBe "${SUREFOLD_APP_PREFIX}nothing reaches Spare, and it is built on every start"
            diag.file?.endsWith("app/App.kt") shouldBe true
            diag.line shouldBe 14
            diag.column shouldBe 35

            val rootSite = FactSite(file = diag.file!!, line = 10, column = 1)
            val spareSite = FactSite(file = diag.file, line = diag.line, column = diag.column)
            val merged =
                GraphFragment(
                    provides = mapOf(ROOT to rootSite, SPARE to spareSite),
                )
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = merged)
            findings.map { it.toComparable() } shouldBe listOf(diag.toComparable())
        }

        test("genuine unread graph from precompiled provider reports on DECLARATION_NAME past KDoc") {
            val compiled = compileWithPrecompiledProvider(providerSource = PRECOMPILED_PROVIDER, appSource = UNREAD_APP)
            val reported = compiled.surefoldDiagnostics()

            withClue(compiled.output) {
                compiled.succeeded shouldBe true
                reported.size shouldBe 1
            }

            val diag = reported.single()
            diag.severity shouldBe CompilerMessageSeverity.WARNING
            diag.message shouldContain SUREFOLD_APP_UNREAD_PREFIX
            diag.message shouldContain "provider/pump"
            diag.file?.endsWith("app/App.kt") shouldBe true
            // Line 12 is `internal class Demo`: light-tree FIR DECLARATION_NAME points to `class` (col 10).
            diag.line shouldBe 12
            diag.column shouldBe 10

            val rootSite = FactSite(file = diag.file!!, line = 12, column = 1)
            val nameSite = FactSite(file = diag.file, line = 12, column = 10)
            val reason = diag.message.removePrefix(SUREFOLD_APP_UNREAD_PREFIX)
            val findings =
                validateGraph(
                    root = ROOT,
                    rootSite = rootSite,
                    fragment = null,
                    unreadReason = reason,
                    unreadSite = nameSite,
                )
            findings.map { it.toComparable() } shouldBe listOf(diag.toComparable())
        }

        test("repeated identical missing need sites deduplicate to one finding while distinct sites stay separate") {
            val rootSite = FactSite("app/App.kt", line = 1, column = 1)
            val siteA = FactSite("app/App.kt", line = 5, column = 10)
            val siteB = FactSite("app/App.kt", line = 6, column = 12)
            val fragment =
                GraphFragment(
                    provides = mapOf(ROOT to rootSite, PUMP to rootSite),
                    needs =
                        listOf(
                            FactNeed(by = ROOT, key = PUMP, at = rootSite),
                            FactNeed(by = PUMP, key = MISSING, at = siteA),
                            FactNeed(by = PUMP, key = MISSING, at = siteA),
                            FactNeed(by = PUMP, key = MISSING, at = siteB),
                        ),
                )
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = fragment)
            findings.size shouldBe 2
            findings.map { it.at } shouldBe listOf(siteA, siteB)
        }

        test("FindingKind severity table matches SurefoldDiagnostics severities") {
            FindingKind.MISSING.severity() shouldBe FindingSeverity.ERROR
            FindingKind.CYCLE.severity() shouldBe FindingSeverity.ERROR
            FindingKind.UNREAD.severity() shouldBe FindingSeverity.WARNING
            FindingKind.DUPLICATE.severity() shouldBe FindingSeverity.WARNING
            FindingKind.UNREACHABLE.severity() shouldBe FindingSeverity.WARNING
        }

        test("GraphFragment merge is associative across file boundaries and preserves unread reasons") {
            val siteA = FactSite("a/A.kt", line = 1, column = 1)
            val siteB = FactSite("b/B.kt", line = 2, column = 3)
            val a = GraphFragment(provides = mapOf(ROOT to siteA))
            val b = GraphFragment(provides = mapOf(PUMP to siteB), needs = listOf(FactNeed(ROOT, PUMP, siteA)))
            val c = GraphFragment(unread = "provider/pump, which has no source here")

            (a + b + c).unread shouldBe "provider/pump, which has no source here"
            (c + a + b).unread shouldBe "provider/pump, which has no source here"
            (a + b).provides shouldBe (b + a).provides
        }
    }
}

private const val ROOT = "app.Root"
private const val PUMP = "app.Pump"
private const val MISSING = "app.Missing"
private const val SPARE = "app.Spare"
private const val ALPHA = "app.Alpha"
private const val BETA = "app.Beta"

private data class ComparableDiagnostic(
    val severity: CompilerMessageSeverity,
    val message: String,
    val file: String?,
    val line: Int?,
    val column: Int?,
)

private fun FindingSeverity.toCompilerSeverity(): CompilerMessageSeverity =
    when (this) {
        FindingSeverity.ERROR -> CompilerMessageSeverity.ERROR
        FindingSeverity.WARNING -> CompilerMessageSeverity.WARNING
    }

private fun CompilerDiagnostic.toComparable() = ComparableDiagnostic(severity, message, file, line, column)

private fun GraphFinding.toComparable() =
    ComparableDiagnostic(severity.toCompilerSeverity(), message, at.file, at.line, at.column)

private fun Compiled.surefoldDiagnostics(): List<CompilerDiagnostic> = diagnostics.filter {
    (it.severity == CompilerMessageSeverity.ERROR || it.severity == CompilerMessageSeverity.WARNING) &&
        it.message.startsWith(SUREFOLD_APP_PREFIX)
}

private fun compileWithPrecompiledProvider(providerSource: String, appSource: String): Compiled {
    val plugin =
        requireNotNull(System.getProperty("surefold.app.compiler.plugin")) {
            "the build must pass -Dsurefold.app.compiler.plugin; see surefold-app-compiler/build.gradle.kts"
        }
    val dir = createTempDirectory("surefold-app-precompiled")
    try {
        val providerFile =
            dir.resolve("provider/Provider.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(providerSource)
            }
        val providerOut = dir.resolve("provider-out").apply { Files.createDirectories(this) }
        val baseClasspath = System.getProperty("java.class.path")

        val providerCollector = CollectingMessages()
        val providerArgs =
            K2JVMCompilerArguments().apply {
                freeArgs = listOf(providerFile.toString())
                destination = providerOut.toString()
                classpath = baseClasspath
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
            }
        val providerExit = K2JVMCompiler().exec(providerCollector, Services.EMPTY, providerArgs)
        check(providerExit == ExitCode.OK) {
            "provider failed to compile:\n${providerCollector.messages.joinToString("\n")}"
        }

        val appFile =
            dir.resolve("app/App.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(appSource)
            }
        val appCollector = CollectingMessages()
        val appArgs =
            K2JVMCompilerArguments().apply {
                freeArgs = listOf(appFile.toString())
                destination = dir.resolve("app-out").toString()
                classpath = "$providerOut${File.pathSeparator}$baseClasspath"
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
                pluginClasspaths = plugin.split(File.pathSeparator).toTypedArray()
                pluginOptions = arrayOf("plugin:$PLUGIN_ID:test=false", "plugin:$PLUGIN_ID:verbose=false")
            }
        val appExit = K2JVMCompiler().exec(appCollector, Services.EMPTY, appArgs)
        return Compiled(appExit, appCollector.messages, appCollector.diagnostics)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

private class CollectingMessages : MessageCollector {
    val messages = mutableListOf<String>()
    val diagnostics = mutableListOf<CompilerDiagnostic>()

    override fun clear() {
        messages.clear()
        diagnostics.clear()
    }

    override fun hasErrors(): Boolean = diagnostics.any { it.severity == CompilerMessageSeverity.ERROR }

    override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
    ) {
        if (severity == CompilerMessageSeverity.ERROR || severity == CompilerMessageSeverity.WARNING) {
            messages += "$severity: $message"
            diagnostics += CompilerDiagnostic(severity, message, location?.path, location?.line, location?.column)
        }
    }
}

private const val MISSING_PROVIDER =
    """
package provider

import app.Missing
import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val pumpModule: Module = single { _: Missing -> Pump() }
"""

private const val MISSING_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pumpModule + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val FIRST_PUMP =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val firstPump: Module = single<Pump> { Pump("first") }
"""

private const val SECOND_PUMP =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val secondPump: Module = single<Pump> { Pump("second") }
"""

private const val DUPLICATE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.firstPump
import provider.secondPump

class Root
class Pump(val label: String)

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = firstPump + secondPump + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CYCLE_PROVIDERS =
    """
package provider

import app.Alpha
import app.Beta
import dev.surefold.app.Module
import dev.surefold.app.single

val cycleModule: Module = single { _: Beta -> Alpha() } + single { _: Alpha -> Beta() }
"""

private const val CYCLE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.cycleModule

class Root
class Alpha
class Beta

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = cycleModule + single { _: Alpha -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val UNREACHABLE_PARTS =
    """
package provider

import app.Spare
import dev.surefold.app.Module
import dev.surefold.app.single

val parts: Module = single<Spare> { Spare() }
"""

private const val UNREACHABLE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.parts

class Root
class Spare

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = parts + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val PRECOMPILED_PROVIDER =
    """
package provider

import dev.surefold.app.Module
import dev.surefold.app.single

class Root
class Pump

val pump: Module = single<Pump> { Pump() }
"""

private const val UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.Root
import provider.pump

/** Mentioning Demo in KDoc must not fool DECLARATION_NAME site matching. */
internal class Demo : SurefoldApp<Root>() {
    override val module: Module = pump + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""
