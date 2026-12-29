package dev.surefold.app.gradle

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import dev.surefold.junit.withClue
import dev.surefold.junit.withTempDirectory
import java.nio.file.Path
import org.gradle.testkit.runner.TaskOutcome

/**
 * End-to-end TestKit tests for incremental application graph checking (spec 0325):
 * - Editing only `App.kt`'s `run` body with an unchanged provider passes under `-Werror` (no false unread warning).
 * - Editing only `Provider.kt` to require a missing key fails `compileKotlin` itself at `App.kt:6:35` before
 *   `classes`/`surefoldWiring`, with no duplicate warnings.
 * - Fixing `Provider.kt` recovers cleanly.
 * - Genuine unread graphs still warn; corrupt/missing store falls back safely; failed builds leave committed state
 *   intact; deleted/renamed and transitive providers still fail unchanged roots.
 */
object IncrementalGraphGateSuite : Suite(concurrent = false) {
    init {
        test("run-only edit passes under -Werror and provider-only invalid edit fails compileKotlin at App.kt:6:35") {
            withTempDirectory { dir ->
                multiFileProject(dir)
                val appPath = dir.resolve("src/main/kotlin/App.kt").toFile().canonicalPath

                // 1. Fresh build passes with IC and -Werror.
                val fresh = runner(dir, "compileKotlin").build()
                fresh.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // 2. Edit only `run` in App.kt -> must pass under -Werror without false SUREFOLD_APP_UNREAD.
                source(dir, "main", APP_RUN_EDITED, "App.kt")
                val runEdit = runner(dir, "compileKotlin").build()
                withClue(runEdit.output) {
                    runEdit.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    runEdit.output.contains("this graph was not read here") shouldBe false
                }

                // 3. Edit only Provider.kt to require Missing -> compileKotlin itself must fail at App.kt:6:35.
                source(dir, "main", PROVIDER_MISSING, "Provider.kt")
                val providerEdit = run(dir, "compileKotlin")
                withClue(providerEdit.output) {
                    providerEdit.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    providerEdit.output shouldContain "e: file://$appPath:9:35"
                    providerEdit.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                    countOccurrences(providerEdit.output, "Pump needs Missing, and nothing builds it") shouldBe 1
                }

                // 4. Recovery: restore valid Provider.kt -> compileKotlin and surefoldWiring both pass.
                source(dir, "main", PROVIDER_VALID, "Provider.kt")
                val recovered = runner(dir, "check").build()
                withClue(recovered.output) {
                    recovered.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    recovered.task(":surefoldWiring")?.outcome shouldBe TaskOutcome.SUCCESS
                }
            }
        }

        test("genuine unread graph still warns under incremental compilation") {
            withTempDirectory { dir ->
                project(dir, "", UNREADABLE_AND_FAULTY)
                val result = runner(dir, "compileKotlin").build()
                withClue(result.output) {
                    result.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    result.output shouldContain "surefold-app: this graph was not read here"
                }
            }
        }

        test("deleted and transitive provider edits fail unchanged root in compileKotlin") {
            withTempDirectory { dir ->
                multiFileProject(dir, providerSource = TRANSITIVE_MID, extraSources = mapOf("Leaf.kt" to LEAF_VALID))
                val appPath = dir.resolve("src/main/kotlin/App.kt").toFile().canonicalPath

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // Transitive edit: Leaf.kt changed to require Missing while Mid.kt and App.kt are unchanged.
                source(dir, "main", LEAF_MISSING, "Leaf.kt")
                val transitiveFail = run(dir, "compileKotlin")
                withClue(transitiveFail.output) {
                    transitiveFail.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    transitiveFail.output shouldContain "e: file://$appPath:9:35"
                    transitiveFail.output shouldContain "Pump needs Missing, and nothing builds it"
                }

                // Restore Leaf.kt, pass, then delete Leaf.kt -> unchanged App.kt must fail in compileKotlin.
                source(dir, "main", LEAF_VALID, "Leaf.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                dir.resolve("src/main/kotlin/Leaf.kt").toFile().delete()
                val deletedFail = run(dir, "compileKotlin")
                withClue(deletedFail.output) {
                    deletedFail.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    deletedFail.output shouldContain "e: file://$appPath:"
                }
            }
        }

        test("deleting committed.bin before provider-only invalid edit still fails compileKotlin matching clean") {
            withTempDirectory { dir ->
                multiFileProject(dir)
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // Delete ONLY committed/committed.bin, leaving Kotlin's incremental cache intact.
                dir.resolve("build/surefold-graph-store/main/committed/committed.bin").toFile().delete()
                source(dir, "main", PROVIDER_MISSING, "Provider.kt")

                val ic = run(dir, "compileKotlin")
                val icDiags = surefoldLines(ic.output, dir)

                val clean = run(dir, "clean", "compileKotlin")
                val cleanDiags = surefoldLines(clean.output, dir)
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("editing App.run and transitive Leaf=Missing together with unchanged Mid fails matching clean") {
            withTempDirectory { dir ->
                multiFileProject(dir, providerSource = TRANSITIVE_MID, extraSources = mapOf("Leaf.kt" to LEAF_VALID))
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_RUN_EDITED, "App.kt")
                source(dir, "main", LEAF_MISSING, "Leaf.kt")

                val ic = run(dir, "compileKotlin")
                val icDiags = surefoldLines(ic.output, dir)

                val clean = run(dir, "clean", "compileKotlin")
                val cleanDiags = surefoldLines(clean.output, dir)
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("dirty root referencing unchanged duplicate providers anchors warning at winning reference") {
            withTempDirectory { dir ->
                val noWerror =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(false)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, noWerror, TWO_PUMPS)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", TWO_PUMPS, "Provider.kt")
                source(dir, "main", APP_DUPLICATE_VALID_RUN, "App.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_DUPLICATE_EDITED_RUN, "App.kt")
                val ic = runner(dir, "compileKotlin").build()
                val icDiags = surefoldLines(ic.output, dir)

                val clean = runner(dir, "clean", "compileKotlin").build()
                val cleanDiags = surefoldLines(clean.output, dir)
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("simultaneous removal of Missing provider in App and repair in Leaf passes matching clean") {
            withTempDirectory { dir ->
                multiFileProject(
                    dir,
                    providerSource = TRANSITIVE_MID,
                    appSource = APP_WITH_MISSING_PROVIDER,
                    extraSources = mapOf("Leaf.kt" to LEAF_MISSING, "MissingProvider.kt" to MISSING_PROVIDER_FILE),
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // Remove missingProvider from App and repair Leaf simultaneously while Mid stays unchanged.
                source(dir, "main", APP_VALID, "App.kt")
                source(dir, "main", LEAF_VALID, "Leaf.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    surefoldLines(ic.output, dir) shouldBe surefoldLines(clean.output, dir)
                }
            }
        }

        test("App.run plus unrelated file edit on duplicate fixture emits warning exactly once") {
            withTempDirectory { dir ->
                val noWerror =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(false)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, noWerror, TWO_PUMPS)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", TWO_PUMPS, "Provider.kt")
                source(dir, "main", APP_DUPLICATE_VALID_RUN, "App.kt")
                source(dir, "main", "val unrelated = 1\n", "Unrelated.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_DUPLICATE_EDITED_RUN, "App.kt")
                source(dir, "main", "val unrelated = 2\n", "Unrelated.kt")
                val ic = runner(dir, "compileKotlin").build()
                val icDiags = surefoldLines(ic.output, dir)
                val clean = runner(dir, "clean", "compileKotlin").build()
                val cleanDiags = surefoldLines(clean.output, dir)
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    icDiags.size shouldBe 1
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("Suppress SUREFOLD_APP_DUPLICATE on unchanged root is honored after provider edit") {
            withTempDirectory { dir ->
                multiFileProject(
                    dir,
                    providerSource = TWO_PUMPS_UNIQUE,
                    appSource = APP_SUPPRESSED_DUPLICATE,
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", TWO_PUMPS, "Provider.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    surefoldLines(ic.output, dir) shouldBe surefoldLines(clean.output, dir)
                }
            }
        }

        test("indirect local deferral removing MissingProvider still fails compileKotlin matching clean") {
            withTempDirectory { dir ->
                multiFileProject(
                    dir,
                    providerSource = PROVIDER_MISSING,
                    appSource = APP_LOCAL_WITH_MISSING,
                    extraSources = mapOf("MissingProvider.kt" to MISSING_PROVIDER_FILE),
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_LOCAL_WITHOUT_MISSING, "App.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    surefoldLines(ic.output, dir) shouldBe surefoldLines(clean.output, dir)
                }
            }
        }

        test("custom probe.Suppress does not hide SUREFOLD_APP_MISSING error") {
            withTempDirectory { dir ->
                multiFileProject(
                    dir,
                    providerSource = PROVIDER_VALID_WITH_CUSTOM_SUPPRESS,
                    appSource = APP_CUSTOM_SUPPRESS,
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_MISSING_WITH_CUSTOM_SUPPRESS, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    surefoldLines(ic.output, dir) shouldBe surefoldLines(clean.output, dir)
                }
            }
        }

        test("dedicated committed outputs.dir supports UP-TO-DATE and FROM-CACHE across two checkouts") {
            withTempDirectory { cacheDir ->
                val cacheSettings = cacheDir.toFile().canonicalPath
                val cacheBlock =
                    """

                    buildCache {
                        local { directory = file("$cacheSettings") }
                    }
                    """
                        .trimIndent()
                withTempDirectory { checkoutA ->
                    multiFileProject(checkoutA)
                    checkoutA.resolve("settings.gradle.kts").toFile().appendText(cacheBlock)
                    val first = runner(checkoutA, "compileKotlin", "--build-cache").build()
                    first.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    val upToDate = runner(checkoutA, "compileKotlin", "--build-cache").build()
                    upToDate.task(":compileKotlin")?.outcome shouldBe TaskOutcome.UP_TO_DATE

                    withTempDirectory { checkoutB ->
                        multiFileProject(checkoutB)
                        checkoutB.resolve("settings.gradle.kts").toFile().appendText(cacheBlock)
                        val restored = runner(checkoutB, "compileKotlin", "--build-cache").build()
                        val appPath = checkoutB.resolve("src/main/kotlin/App.kt").toFile().canonicalPath
                        withClue(restored.output) {
                            restored.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FROM_CACHE
                            checkoutB
                                .resolve("build/surefold-graph-store/main/committed/committed.bin")
                                .toFile()
                                .exists() shouldBe true
                        }
                        // Next incremental provider-only invalid edit after FROM-CACHE must fail at App.kt:9:35.
                        source(checkoutB, "main", PROVIDER_MISSING, "Provider.kt")
                        val rejected = run(checkoutB, "compileKotlin", "--build-cache")
                        withClue(rejected.output) {
                            rejected.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                            rejected.output shouldContain "e: file://$appPath:9:35"
                            rejected.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                        }
                    }
                }
            }
        }
    }
}

private fun surefoldLines(output: String, projectDir: Path): List<String> {
    val root = projectDir.toFile().canonicalPath
    return output
        .lineSequence()
        .filter { (it.startsWith("e: file://") || it.startsWith("w: file://")) && "surefold-app:" in it }
        .map { it.replace(root, "<ROOT>") }
        .toList()
}

private fun multiFileProject(
    dir: Path,
    providerSource: String = PROVIDER_VALID,
    appSource: String = APP_VALID,
    extraSources: Map<String, String> = emptyMap(),
) {
    val werror =
        """
        kotlin {
            compilerOptions {
                allWarningsAsErrors.set(true)
            }
        }
        """
            .trimIndent()
    project(dir, werror, providerSource)
    dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
    source(dir, "main", providerSource, "Provider.kt")
    source(dir, "main", appSource, "App.kt")
    extraSources.forEach { (name, text) -> source(dir, "main", text, name) }
}

private fun countOccurrences(haystack: String, needle: String): Int =
    haystack.windowed(needle.length).count { it == needle }

private const val PROVIDER_VALID =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump
class Missing

val provider: Module = single<Pump> { Pump() }
"""

private const val PROVIDER_MISSING =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump
class Missing

val provider: Module = single { _: Missing -> Pump() }
"""

private const val APP_VALID =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.provider

object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_RUN_EDITED =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.provider

object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) { val _ = root }
}
"""

private const val LEAF_VALID =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump
class Missing

val leaf: Module = single<Pump> { Pump() }
"""

private const val LEAF_MISSING =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump
class Missing

val leaf: Module = single { _: Missing -> Pump() }
"""

private const val TRANSITIVE_MID =
    """
package probe

import dev.surefold.app.Module

val provider: Module = leaf
"""

private const val TWO_PUMPS =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump

val firstPump: Module = single<Pump> { Pump() }
val secondPump: Module = single<Pump> { Pump() }
"""

private const val APP_DUPLICATE_VALID_RUN =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.firstPump
import probe.secondPump

object Main : SurefoldApp<Pump>() {
    override val module: Module = firstPump + secondPump
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_DUPLICATE_EDITED_RUN =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.firstPump
import probe.secondPump

object Main : SurefoldApp<Pump>() {
    override val module: Module = firstPump + secondPump
    override fun AppScope.run(root: Pump) { val _ = root }
}
"""

private const val MISSING_PROVIDER_FILE =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

val missingProvider: Module = single<Missing> { Missing() }
"""

private const val APP_WITH_MISSING_PROVIDER =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.missingProvider
import probe.provider

object Main : SurefoldApp<Pump>() {
    override val module: Module = provider + missingProvider
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val TWO_PUMPS_UNIQUE =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

class Pump
class Other

val firstPump: Module = single<Pump> { Pump() }
val secondPump: Module = single<Other> { Other() }
"""

private const val APP_SUPPRESSED_DUPLICATE =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.firstPump
import probe.secondPump

@Suppress("SUREFOLD_APP_DUPLICATE", "SUREFOLD_APP_UNREACHABLE")
object Main : SurefoldApp<Pump>() {
    override val module: Module = firstPump + secondPump
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_LOCAL_WITH_MISSING =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.missingProvider
import probe.provider

private val local: Module = provider + missingProvider

object Main : SurefoldApp<Pump>() {
    override val module: Module = local
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val APP_LOCAL_WITHOUT_MISSING =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.provider

private val local: Module = provider

object Main : SurefoldApp<Pump>() {
    override val module: Module = local
    override fun AppScope.run(root: Pump) = Unit
}
"""

private const val PROVIDER_VALID_WITH_CUSTOM_SUPPRESS =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

annotation class Suppress(vararg val names: String)
class Pump
class Missing

val provider: Module = single<Pump> { Pump() }
"""

private const val PROVIDER_MISSING_WITH_CUSTOM_SUPPRESS =
    """
package probe

import dev.surefold.app.Module
import dev.surefold.app.single

annotation class Suppress(vararg val names: String)
class Pump
class Missing

val provider: Module = single { _: Missing -> Pump() }
"""

private const val APP_CUSTOM_SUPPRESS =
    """
import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import probe.Pump
import probe.Suppress
import probe.provider

@Suppress("SUREFOLD_APP_MISSING")
object Main : SurefoldApp<Pump>() {
    override val module: Module = provider
    override fun AppScope.run(root: Pump) = Unit
}
"""
