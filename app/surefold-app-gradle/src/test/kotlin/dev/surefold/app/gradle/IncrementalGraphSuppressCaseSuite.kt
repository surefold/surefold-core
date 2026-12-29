package dev.surefold.app.gradle

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.withClue
import dev.surefold.junit.withTempDirectory
import java.nio.file.Path
import org.gradle.testkit.runner.TaskOutcome

/**
 * Empirical Kotlin 2.5 `correctDiagnosticCase` parity tests for `@Suppress`:
 * - `"warnings"` category is exact lowercase (`"WARNINGS"` does NOT suppress warnings).
 * - Diagnostic factory names (`SUREFOLD_APP_DUPLICATE`, `SUREFOLD_APP_MISSING`) match case-insensitively.
 */
object IncrementalGraphSuppressCaseSuite : Suite(concurrent = false) {
    init {
        test("Suppress case sensitivity matches clean Kotlin 2.5 for WARNINGS and lowercase names") {
            val werror =
                """
                kotlin {
                    compilerOptions {
                        allWarningsAsErrors.set(true)
                    }
                }
                """
                    .trimIndent()
            data class CaseCheck(
                val label: String,
                val providerValid: String,
                val providerInvalid: String,
                val app: String,
            )
            val cases =
                listOf(
                    CaseCheck(
                        "WARNINGS-dup",
                        PROVIDER_DUP_TWO_UNIQUE_CASE,
                        PROVIDER_DUP_TWO_SAME_CASE,
                        APP_SUPPRESS_WARNINGS_UPPER,
                    ),
                    CaseCheck(
                        "lowercase-dup",
                        PROVIDER_DUP_TWO_UNIQUE_CASE,
                        PROVIDER_DUP_TWO_SAME_CASE,
                        APP_SUPPRESS_DUP_LOWER,
                    ),
                    CaseCheck(
                        "uppercase-dup",
                        PROVIDER_DUP_TWO_UNIQUE_CASE,
                        PROVIDER_DUP_TWO_SAME_CASE,
                        APP_SUPPRESS_DUP_UPPER,
                    ),
                    CaseCheck(
                        "lowercase-missing",
                        PROVIDER_PLAIN_VALID_CASE,
                        PROVIDER_PLAIN_MISSING_CASE,
                        APP_SUPPRESS_MISSING_LOWER,
                    ),
                )
            for (c in cases) {
                withTempDirectory { dir ->
                    project(dir, werror, PROVIDER_PLAIN_VALID_CASE)
                    dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                    source(dir, "main", c.providerValid, "Provider.kt")
                    source(dir, "main", c.app, "App.kt")
                    runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                    source(dir, "main", c.providerInvalid, "Provider.kt")
                    val ic = runCaseAny(dir, "compileKotlin")
                    val clean = runCaseAny(dir, "clean", "compileKotlin")
                    val icDiags = exactSurefoldCaseLines(ic.output, dir)
                    val cleanDiags = exactSurefoldCaseLines(clean.output, dir)
                    withClue(
                        "case=${c.label} icOutcome=${ic.task(":compileKotlin")?.outcome} " +
                            "cleanOutcome=${clean.task(":compileKotlin")?.outcome} " +
                            "icDiags=$icDiags cleanDiags=$cleanDiags",
                    ) {
                        ic.task(":compileKotlin")?.outcome shouldBe clean.task(":compileKotlin")?.outcome
                        icDiags shouldBe cleanDiags
                    }
                }
            }
        }
    }
}

private fun runCaseAny(dir: Path, vararg args: String) =
    try {
        runner(dir, *args).build()
    } catch (e: org.gradle.testkit.runner.UnexpectedBuildFailure) {
        e.buildResult
    }

private fun exactSurefoldCaseLines(output: String, projectDir: Path): List<String> {
    val root = projectDir.toFile().canonicalPath
    val pattern = Regex("""([ew]: file://\S+ surefold-app: .+)""")
    return output
        .lineSequence()
        .mapNotNull { line -> pattern.find(line)?.groupValues?.get(1) }
        .map { it.replace(root, "<ROOT>") }
        .toList()
}

private const val PROVIDER_PLAIN_VALID_CASE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\n" +
        "class Pump\nclass Missing\nval provider: Module = single<Pump> { Pump() }\n"

private const val PROVIDER_PLAIN_MISSING_CASE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\n" +
        "class Pump\nclass Missing\nval provider: Module = single { _: Missing -> Pump() }\n"

private const val PROVIDER_DUP_TWO_UNIQUE_CASE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\n" +
        "class Other\nclass Pump(val other: Other)\n" +
        "val provider: Module = single<Other> { Other() } + single { other: Other -> Pump(other) }\n"

private const val PROVIDER_DUP_TWO_SAME_CASE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\n" +
        "class Other\nclass Pump(val other: Other)\n" +
        "val provider: Module = single<Other> { Other() } + " +
        "single { other: Other -> Pump(other) } + single { other: Other -> Pump(other) }\n"

private const val APP_SUPPRESS_WARNINGS_UPPER =
    """package probe
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
@Suppress("WARNINGS")
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_SUPPRESS_DUP_LOWER =
    """package probe
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
@Suppress("surefold_app_duplicate")
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_SUPPRESS_DUP_UPPER =
    """package probe
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
@Suppress("SUREFOLD_APP_DUPLICATE")
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_SUPPRESS_MISSING_LOWER =
    """package probe
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
@Suppress("surefold_app_missing")
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""
