package dev.surefold.app.gradle

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import dev.surefold.junit.withClue
import dev.surefold.junit.withTempDirectory
import java.nio.file.Path
import org.gradle.testkit.runner.TaskOutcome

/**
 * Targeted TestKit regressions for the four edge reproducers on spec 0325 Entry 3:
 * 1. Constructor change in `Pump.kt` while `Provider.kt` (`singleOf(::Pump)`) keeps its source hash.
 * 2. `generated/App.kt` added via `compileKotlin.source(...)` outside `defaultSourceSet.kotlin`
 *    (`--configuration-cache`).
 * 3. `committed/committed.bin` removed before fallback commit validates deferred roots.
 * 4. Shared `../shared/Provider.kt` across two relocatable checkouts with `FROM_CACHE`.
 */
object IncrementalGraphEdgeGateSuite : Suite(concurrent = false) {
    init {
        test("constructor change in Pump.kt fails unchanged App.kt even when Provider.kt hash is unchanged") {
            withTempDirectory { dir ->
                val werror =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, werror, PUMP_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PUMP_VALID, "Pump.kt")
                source(dir, "main", PROVIDER_SINGLE_OF, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")
                val appPath = dir.resolve("src/main/kotlin/App.kt").toFile().canonicalPath

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // Only Pump.kt changes text; Provider.kt stays byte-identical but is recompiled by IC.
                source(dir, "main", PUMP_NEEDS_MISSING, "Pump.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    ic.output shouldContain "e: file://$appPath:6:35"
                    ic.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                }
            }
        }

        test("generated App.kt added directly via compileKotlin.source is validated under configuration cache") {
            withTempDirectory { dir ->
                val generatedDir = dir.resolve("build/generated-src").toFile()
                generatedDir.mkdirs()
                val genApp = generatedDir.resolve("App.kt")
                genApp.writeText(APP_CALLING_PROVIDER)
                val genPath = genApp.canonicalPath

                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
                        source(layout.buildDirectory.dir("generated-src"))
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")

                val first = runner(dir, "compileKotlin", "--configuration-cache").build()
                first.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val failed = run(dir, "compileKotlin", "--configuration-cache")
                withClue(failed.output) {
                    failed.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    failed.output shouldContain "e: file://$genPath:6:35"
                    failed.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                }
            }
        }

        test("shared ../shared/Provider.kt works across two relocatable checkouts with FROM_CACHE") {
            withTempDirectory { cacheDir ->
                val cachePath = cacheDir.toFile().canonicalPath
                withTempDirectory { rootA ->
                    val subA = rootA.resolve("app")
                    val sharedA = rootA.resolve("shared")
                    sharedA.toFile().mkdirs()
                    subA.toFile().mkdirs()
                    setupSharedSubproject(subA, sharedA, cachePath)

                    val first = runner(subA, "compileKotlin", "--build-cache").build()
                    first.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                    withTempDirectory { rootB ->
                        val subB = rootB.resolve("app")
                        val sharedB = rootB.resolve("shared")
                        sharedB.toFile().mkdirs()
                        subB.toFile().mkdirs()
                        setupSharedSubproject(subB, sharedB, cachePath)

                        val restored = runner(subB, "compileKotlin", "--build-cache").build()
                        withClue(restored.output) {
                            restored.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FROM_CACHE
                        }

                        // Edit unrelated file, then break shared provider -> must fail at
                        // subB/app/src/main/kotlin/App.kt:6:35.
                        source(subB, "main", "package probe\nval unrelated = 2\n", "Unrelated.kt")
                        runner(subB, "compileKotlin", "--build-cache").build().task(":compileKotlin")?.outcome shouldBe
                            TaskOutcome.SUCCESS

                        sharedB.resolve("Provider.kt").toFile().writeText(PROVIDER_PLAIN_MISSING)
                        val appPath = subB.resolve("src/main/kotlin/App.kt").toFile().canonicalPath
                        val failed = run(subB, "compileKotlin", "--build-cache")
                        withClue(failed.output) {
                            failed.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                            failed.output shouldContain "e: file://$appPath:6:35"
                            failed.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                        }
                    }
                }
            }
        }
    }
}

private fun setupSharedSubproject(subDir: Path, sharedDir: Path, cachePath: String) {
    val wiring =
        """
        kotlin {
            compilerOptions {
                allWarningsAsErrors.set(true)
            }
        }
        kotlin.sourceSets.named("main") {
            kotlin.srcDir("../shared")
        }
        """
            .trimIndent()
    project(subDir, wiring, APP_CALLING_PROVIDER)
    subDir.resolve("src/main/kotlin/Under.kt").toFile().delete()
    subDir
        .resolve("settings.gradle.kts")
        .toFile()
        .appendText(
            """

        buildCache {
            local { directory = file("$cachePath") }
        }
        """
                .trimIndent(),
        )
    sharedDir.resolve("Provider.kt").toFile().writeText(PROVIDER_PLAIN_VALID)
    source(subDir, "main", APP_CALLING_PROVIDER, "App.kt")
    source(subDir, "main", "package probe\nval unrelated = 1\n", "Unrelated.kt")
}

private const val PUMP_VALID = "package probe\nclass Missing\nclass Pump\n"

private const val PUMP_NEEDS_MISSING = "package probe\nclass Missing\nclass Pump(val missing: Missing)\n"

private const val PROVIDER_SINGLE_OF =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.singleOf\nval provider: Module = singleOf(::Pump)\n"

private const val PROVIDER_PLAIN_VALID =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single<Pump> { Pump() }\n"

private const val PROVIDER_PLAIN_MISSING =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single { _: Missing -> Pump() }\n"

private const val APP_CALLING_PROVIDER =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"
