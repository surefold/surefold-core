package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.withClue
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity

/** Edge-case parity regressions for per-file [FileGraphFacts] extraction and [declarationNameSite] (spec 0325). */
object GraphFactsEdgeCasesSuite : Suite() {
    init {
        test("choice with two unreadable non-factory Module functions preserves first unread precedence") {
            val files =
                mapOf(
                    "app/App.kt" to CHOICE_UNREAD_APP,
                    "provider/Unread.kt" to CHOICE_UNREAD_PROVIDER,
                )
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/first, which is not a surefold factory",
                        fileSuffix = "app/App.kt",
                        line = 14,
                        column = 10,
                    ),
                )

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Unread.kt" to CHOICE_UNREAD_PROVIDER),
                    appSource = CHOICE_UNREAD_APP,
                )
            withClue("fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
                merged.findings.map { it.normalize() } shouldBe expected
            }
        }

        test("choice keeps first unread reason across multi-statement branch in both orders and nested if") {
            val cases =
                listOf(
                    Triple(
                        "unread-then-block",
                        CHOICE_UNREAD_THEN_BLOCK_APP,
                        "${SUREFOLD_APP_UNREAD_PREFIX}provider/first, which is not a surefold factory",
                    ),
                    Triple(
                        "block-then-unread",
                        CHOICE_BLOCK_THEN_UNREAD_APP,
                        "${SUREFOLD_APP_UNREAD_PREFIX}a branch of several statements",
                    ),
                    Triple(
                        "nested-if-unread-then-block",
                        CHOICE_NESTED_UNREAD_THEN_BLOCK_APP,
                        "${SUREFOLD_APP_UNREAD_PREFIX}provider/first, which is not a surefold factory",
                    ),
                )

            cases.forEach { (label, appSource, expectedMessage) ->
                val fresh =
                    compileFiles(
                        mapOf(
                            "app/App.kt" to appSource,
                            "provider/Unread.kt" to CHOICE_UNREAD_PROVIDER,
                        ),
                    )
                val reported = fresh.surefoldDiagnostics()
                val expected =
                    listOf(
                        ExpectedDiagnostic(
                            severity = CompilerMessageSeverity.WARNING,
                            message = expectedMessage,
                            fileSuffix = "app/App.kt",
                            line = 14,
                            column = 10,
                        ),
                    )
                val merged =
                    extractAndValidateSplit(
                        providerFiles = mapOf("provider/Unread.kt" to CHOICE_UNREAD_PROVIDER),
                        appSource = appSource,
                    )
                withClue("$label fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                    fresh.succeeded shouldBe true
                    reported.map { it.normalize() } shouldBe expected
                    merged.findings.map { it.normalize() } shouldBe expected
                }
            }
        }

        test("genuine unread graph ignores ::class in annotation with space before paren") {
            val compiled =
                compileWithPrecompiledProvider(
                    providerSource = PRECOMPILED_PROVIDER,
                    appSource = SPACED_CLASS_REF_ANNOTATED_UNREAD_APP,
                )
            val reported = compiled.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/pump, which has no source here",
                        fileSuffix = "app/App.kt",
                        line = 16,
                        column = 10,
                    ),
                )

            val appFacts =
                extractFactsWithPrecompiledProvider(
                        providerFiles = mapOf("provider/Provider.kt" to PRECOMPILED_PROVIDER),
                        appSource = SPACED_CLASS_REF_ANNOTATED_UNREAD_APP,
                    )
                    .appFacts
            val root = appFacts.roots.single()
            val resolved = resolveExpr(root.expr, appFacts.declarations, appFacts.file)
            val findings =
                validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
            withClue("fresh=${compiled.output}\nmerged=${findings.map { it.normalize() }}") {
                compiled.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
                findings.map { it.normalize() } shouldBe expected
            }
        }

        test("private Module declarations in two files of the same package do not collide when merged") {
            val files =
                mapOf(
                    "app/App.kt" to PRIVATE_ALIAS_APP,
                    "provider/One.kt" to PRIVATE_ONE_PROVIDER,
                    "provider/Two.kt" to PRIVATE_TWO_PROVIDER,
                )
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 16,
                        column = 35,
                    ),
                )

            val merged =
                extractAndValidateSplit(
                    providerFiles =
                        mapOf(
                            "provider/One.kt" to PRIVATE_ONE_PROVIDER,
                            "provider/Two.kt" to PRIVATE_TWO_PROVIDER,
                        ),
                    appSource = PRIVATE_ALIAS_APP,
                )
            withClue("fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe false
                reported.map { it.normalize() } shouldBe expected
                merged.findings.map { it.normalize() } shouldBe expected
            }
        }
    }
}

private const val CHOICE_UNREAD_PROVIDER =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

fun first(): Module = single<Pump> { Pump() }
fun second(): Module = single<Pump> { Pump() }
"""

private const val CHOICE_UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.first
import provider.second

class Root
class Pump

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) first() else second()) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CHOICE_UNREAD_THEN_BLOCK_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.first
import provider.second

class Root
class Pump

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) first() else { println("x"); second() }) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CHOICE_BLOCK_THEN_UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.first
import provider.second

class Root
class Pump

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) { println("x"); first() } else second()) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CHOICE_NESTED_UNREAD_THEN_BLOCK_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.first
import provider.second

class Root
class Pump

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    private val other = true
    override val module: Module =
        (if (flag) (if (other) first() else single<Pump> { Pump() }) else { println("x"); second() }) +
            single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val SPACED_CLASS_REF_ANNOTATED_UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import kotlin.reflect.KClass
import provider.Root
import provider.pump

annotation class Tag(val target: KClass<*>)
class Foo

@Tag (Foo::class)
internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pump + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val PRIVATE_ONE_PROVIDER =
    """
package provider

import app.Missing
import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

private val pump: Module = single { _: Missing -> Pump() }
val onePump: Module = pump
"""

private const val PRIVATE_TWO_PROVIDER =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

private val pump: Module = single<Pump> { Pump() }
val twoPump: Module = pump
"""

private const val PRIVATE_ALIAS_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.onePump
import provider.twoPump

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = onePump + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""
