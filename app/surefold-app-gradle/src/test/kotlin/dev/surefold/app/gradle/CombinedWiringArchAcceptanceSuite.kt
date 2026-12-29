package dev.surefold.app.gradle

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import dev.surefold.junit.withClue
import dev.surefold.junit.withTempDirectory
import java.io.File
import java.nio.file.Path
import org.gradle.testkit.runner.TaskOutcome

/**
 * Combined `dev.surefold.wiring` + `dev.surefold.arch` (spec 0315) acceptance tests for spec 0325 Entry 3:
 * - Real 0315 forbidden call and stale baseline vs fresh and restored valid controls (incremental, snapshot retained).
 * - `surefoldWiring` valid + compiler gate rejects before a downstream task runs.
 */
object CombinedWiringArchAcceptanceSuite : Suite(concurrent = false) {
    init {
        test("combined wiring and arch catches invalid call and stale baseline incrementally and restores cleanly") {
            withTempDirectory { dir ->
                combinedProject(dir, rule = "$FORBID_B\n    baseline = file(\"arch-baseline.txt\")")
                val baseline = dir.resolve("arch-baseline.txt").toFile()
                baseline.writeText("src/main/kotlin/a/Uses.kt no-b\n")
                source(dir, "main", "package b\n\nfun g() = 1\n", "b/B.kt")
                source(dir, "main", "package a\n\nfun uses() = b.g()\n", "a/Uses.kt")
                source(dir, "main", "package a\n\nfun clean() = 1\n", "a/Clean.kt")
                source(dir, "main", VALID_PROVIDER, "Provider.kt")
                source(dir, "main", VALID_APP, "App.kt")

                val initial = runner(dir, "compileKotlin").build()
                initial.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                val committed = dir.resolve("build/surefold-graph-store/main/committed/committed.bin").toFile()
                committed.exists() shouldBe true

                // Stale baseline entry on an unchanged file fails incrementally and matches fresh.
                baseline.appendText("src/main/kotlin/a/Clean.kt no-b\n")
                val staleIc = run(dir, "compileKotlin")
                val staleFresh = run(dir, "clean", "compileKotlin")
                withClue("staleIc=${staleIc.output}\nstaleFresh=${staleFresh.output}") {
                    staleIc.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    staleFresh.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    staleIc.output shouldContain "[no-b] src/main/kotlin/a/Clean.kt no longer breaks this rule"
                    staleFresh.output shouldContain "[no-b] src/main/kotlin/a/Clean.kt no longer breaks this rule"
                }

                // Restore valid baseline and add a new forbidden call -> fails incrementally.
                baseline.writeText("src/main/kotlin/a/Uses.kt no-b\n")
                source(dir, "main", "package a\n\nfun clean() = b.g()\n", "a/Clean.kt")
                val forbiddenIc = run(dir, "compileKotlin")
                withClue(forbiddenIc.output) {
                    forbiddenIc.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    forbiddenIc.output shouldContain "surefold: [no-b]"
                }

                // Restore clean file -> succeeds and retains committed snapshot.
                source(dir, "main", "package a\n\nfun clean() = 1\n", "a/Clean.kt")
                val restored = runner(dir, "compileKotlin").build()
                withClue(restored.output) {
                    restored.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    committed.exists() shouldBe true
                }
            }
        }

        test("compiler gate rejects broken provider before downstream task runs when wiring is otherwise configured") {
            withTempDirectory { dir ->
                combinedProject(
                    dir,
                    rule = FORBID_B,
                    extraGradle =
                        """
                        tasks.register("downstreamCheck") {
                            dependsOn("compileKotlin")
                            doLast {
                                println("DOWNSTREAM_RAN")
                            }
                        }
                        """
                            .trimIndent(),
                )
                source(dir, "main", "package b\n\nfun g() = 1\n", "b/B.kt")
                source(dir, "main", VALID_PROVIDER, "Provider.kt")
                source(dir, "main", VALID_APP, "App.kt")

                val first = runner(dir, "downstreamCheck").build()
                first.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                first.task(":downstreamCheck")?.outcome shouldBe TaskOutcome.SUCCESS
                first.output shouldContain "DOWNSTREAM_RAN"

                source(dir, "main", INVALID_PROVIDER, "Provider.kt")
                val failed = run(dir, "downstreamCheck")
                withClue(failed.output) {
                    failed.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    failed.task(":downstreamCheck")?.outcome shouldBe null
                    failed.output.contains("DOWNSTREAM_RAN") shouldBe false
                    failed.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                }
            }
        }
    }
}

private fun combinedProject(dir: Path, rule: String, extraGradle: String = "") {
    val underTest =
        requireNotNull(System.getProperty("surefold.app.underTest")) {
            "the build must pass -Dsurefold.app.underTest"
        }
    val checker =
        requireNotNull(System.getProperty("surefold.checker.repo")) {
            "the build must pass -Dsurefold.checker.repo"
        }
    val version = System.getProperty("surefold.checker.version")
    val jars = underTest.split(File.pathSeparator).joinToString(", ") { "\"$it\"" }

    dir.resolve("settings.gradle.kts")
        .toFile()
        .writeText(
            """
        pluginManagement {
            repositories {
                maven { url = uri("$checker") }
                gradlePluginPortal()
            }
        }

        rootProject.name = "combined-under-test"
        """
                .trimIndent(),
        )
    dir.resolve("build.gradle.kts")
        .toFile()
        .writeText(
            """
        plugins {
            kotlin("jvm") version "2.5.0"
            id("dev.surefold.wiring") version "$version"
            id("dev.surefold.arch") version "$version"
        }

        repositories {
            maven { url = uri("$checker") }
            mavenCentral()
        }

        dependencies { implementation(files($jars)) }

        kotlin {
            compilerOptions {
                allWarningsAsErrors.set(true)
            }
        }

        surefoldArch {
            $rule
        }

        $extraGradle
        """
                .trimIndent(),
        )
}

private const val FORBID_B = """rule("no-b", "a reaches b through a port") { code("a.."); mustNotUse("b..") }"""

private const val VALID_PROVIDER =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single<Pump> { Pump() }\n"

private const val INVALID_PROVIDER =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single { _: Missing -> Pump() }\n"

private const val VALID_APP =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"
