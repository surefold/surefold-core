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
                val ic = run(dir, "compileKotlin", "--debug")
                val clean = run(dir, "clean", "compileKotlin", "--debug")
                val icSources = compiledSourcesFromLog(ic.output, dir)
                val cleanSources = compiledSourcesFromLog(clean.output, dir)
                // Kotlin 2.5 IC recompiles Pump.kt, Provider.kt, and App.kt when Pump's constructor ABI changes.
                withClue("icSources=$icSources cleanSources=$cleanSources\nic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    ic.output shouldContain "e: file://$appPath:6:35"
                    ic.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                    icSources shouldContain "src/main/kotlin/Pump.kt"
                    icSources shouldContain "src/main/kotlin/Provider.kt"
                    cleanSources shouldBe
                        listOf("src/main/kotlin/App.kt", "src/main/kotlin/Provider.kt", "src/main/kotlin/Pump.kt")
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
                        val failed = run(subB, "compileKotlin", "--build-cache", "--debug")
                        val failedSources = compiledSourcesFromLog(failed.output, subB)
                        withClue("failedSources=$failedSources\n${failed.output}") {
                            failed.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                            failed.output shouldContain "e: file://$appPath:6:35"
                            failed.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                            failedSources shouldBe listOf("../shared/Provider.kt")
                        }
                    }
                }
            }
        }

        test("suppressWarnings suppresses gate duplicate warnings matching clean kotlinc") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            suppressWarnings.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    exactSurefoldLines(ic.output, dir) shouldBe emptyList()
                    exactSurefoldLines(clean.output, dir) shouldBe emptyList()
                }
            }
        }

        test("raw freeCompilerArgs -Werror fails gate warning matching clean kotlinc") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            freeCompilerArgs.add("-Werror")
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }
        }

        test("non-source inputs.files on compileKotlin does not require graph facts") {
            withTempDirectory { dir ->
                val metaDir = dir.resolve("metadata").toFile()
                metaDir.mkdirs()
                metaDir.resolve("Example.kt").writeText("// metadata only, never compiled\n")

                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    tasks.named("compileKotlin") {
                        inputs.files(fileTree("metadata")).skipWhenEmpty()
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                // Edit metadata/Example.kt -> not compiled by kotlinc, must NOT fail with missing staged graph facts.
                metaDir.resolve("Example.kt").writeText("// metadata updated\n")
                val res = runner(dir, "compileKotlin").build()
                withClue(res.output) {
                    res.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                }
            }
        }

        test("genuine unread warning is emitted on incremental edit matching clean kotlinc") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(false)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_UNREAD, "App.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue("icDiags=$icDiags cleanDiags=$cleanDiags") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    icDiags.any { "this graph was not read here" in it } shouldBe true
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("constant-valued Suppress hides warning but never hides error on incremental edit") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CONST_SUPPRESS_WARNING, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val warnIc = runner(dir, "compileKotlin").build()
                val warnClean = runner(dir, "clean", "compileKotlin").build()
                withClue(
                    "warnIc=${exactSurefoldLines(warnIc.output, dir)} " +
                        "warnClean=${exactSurefoldLines(warnClean.output, dir)}",
                ) {
                    warnIc.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    warnClean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    exactSurefoldLines(warnIc.output, dir) shouldBe exactSurefoldLines(warnClean.output, dir)
                }

                // Now replace with constant-valued @Suppress of SUREFOLD_APP_MISSING -> match clean kotlinc 2.5.
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_CONST_SUPPRESS_ERROR, "App.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val errIc = runAny(dir, "compileKotlin")
                val errClean = runAny(dir, "clean", "compileKotlin")
                withClue(
                    "errIcOutcome=${errIc.task(":compileKotlin")?.outcome} " +
                        "errCleanOutcome=${errClean.task(":compileKotlin")?.outcome} " +
                        "errIc=${exactSurefoldLines(errIc.output, dir)} " +
                        "errClean=${exactSurefoldLines(errClean.output, dir)}",
                ) {
                    errIc.task(":compileKotlin")?.outcome shouldBe errClean.task(":compileKotlin")?.outcome
                    exactSurefoldLines(errIc.output, dir) shouldBe exactSurefoldLines(errClean.output, dir)
                }
            }
        }

        test("Suppress SUREFOLD_APP_MISSING matches clean Kotlin 2.5 with literal, const, and negative controls") {
            val werror =
                """
                kotlin {
                    compilerOptions {
                        allWarningsAsErrors.set(true)
                    }
                }
                """
                    .trimIndent()

            // Literal @Suppress("SUREFOLD_APP_MISSING") on Main, unsuppressed on Other -> no cross-root leak.
            withTempDirectory { dir ->
                project(dir, werror, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_LITERAL_SUPPRESS_MISSING, "App.kt")
                source(dir, "main", APP_SECOND_ROOT, "SecondApp.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue(
                    "literalNoLeak ic=${exactSurefoldLines(ic.output, dir)} " +
                        "clean=${exactSurefoldLines(clean.output, dir)}",
                ) {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                    exactSurefoldLines(ic.output, dir).size shouldBe 1
                    exactSurefoldLines(ic.output, dir).single() shouldContain "SecondApp.kt"
                }
            }

            // Unrelated @Suppress("SUREFOLD_APP_DUPLICATE") must NOT suppress MISSING.
            withTempDirectory { dir ->
                project(dir, werror, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_UNRELATED_SUPPRESS, "App.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue(
                    "unrelated ic=${exactSurefoldLines(ic.output, dir)} " +
                        "clean=${exactSurefoldLines(clean.output, dir)}",
                ) {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }

            // Spoofed non-kotlin.Suppress annotation must NOT suppress MISSING.
            withTempDirectory { dir ->
                project(dir, werror, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_SPOOFED_SUPPRESS, "App.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                withClue(
                    "spoofed ic=${exactSurefoldLines(ic.output, dir)} " +
                        "clean=${exactSurefoldLines(clean.output, dir)}",
                ) {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }

            // Unsuppressed genuine SUREFOLD_APP_UNREAD must still warn (never silenced).
            withTempDirectory { dir ->
                project(dir, "", PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", APP_UNREAD, "App.kt")
                val ic = runAny(dir, "compileKotlin")
                val clean = runAny(dir, "clean", "compileKotlin")
                withClue(
                    "unread ic=${exactSurefoldLines(ic.output, dir)} " +
                        "clean=${exactSurefoldLines(clean.output, dir)}",
                ) {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    exactSurefoldLines(ic.output, dir).any { "this graph was not read here" in it } shouldBe true
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }
        }

        test("Suppress warnings on duplicate provider matches clean Kotlin 2.5 under Werror and default") {
            for (useWerror in listOf(false, true)) {
                withTempDirectory { dir ->
                    val wiring =
                        if (useWerror) {
                            """
                            kotlin {
                                compilerOptions {
                                    allWarningsAsErrors.set(true)
                                }
                            }
                            """
                                .trimIndent()
                        } else {
                            ""
                        }
                    project(dir, wiring, PROVIDER_PLAIN_VALID)
                    dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                    source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                    source(dir, "main", APP_SUPPRESS_WARNINGS_STR, "App.kt")
                    runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                    source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                    val ic = runAny(dir, "compileKotlin")
                    val clean = runAny(dir, "clean", "compileKotlin")
                    val icDiags = exactSurefoldLines(ic.output, dir)
                    val cleanDiags = exactSurefoldLines(clean.output, dir)
                    withClue(
                        "useWerror=$useWerror icOutcome=${ic.task(":compileKotlin")?.outcome} " +
                            "cleanOutcome=${clean.task(":compileKotlin")?.outcome} " +
                            "icDiags=$icDiags cleanDiags=$cleanDiags",
                    ) {
                        ic.task(":compileKotlin")?.outcome shouldBe clean.task(":compileKotlin")?.outcome
                        icDiags shouldBe cleanDiags
                    }
                }
            }
        }

        test("shared provider duplicate in one root and missing in another matches clean Kotlin 2.5") {
            for (useWerror in listOf(false, true)) {
                withTempDirectory { dir ->
                    val wiring =
                        if (useWerror) {
                            """
                            kotlin {
                                compilerOptions {
                                    allWarningsAsErrors.set(true)
                                }
                            }
                            """
                                .trimIndent()
                        } else {
                            ""
                        }
                    project(dir, wiring, PROVIDER_PLAIN_VALID)
                    dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                    source(dir, "main", PROVIDER_SHARED_SPLIT_VALID, "Provider.kt")
                    source(dir, "main", APP_SHARED_DUP_ROOT, "DupApp.kt")
                    source(dir, "main", APP_SHARED_MISSING_ROOT, "MissingApp.kt")
                    runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                    source(dir, "main", PROVIDER_SHARED_SPLIT_INVALID, "Provider.kt")
                    val ic = run(dir, "compileKotlin")
                    val clean = run(dir, "clean", "compileKotlin")
                    val icDiags = exactSurefoldLines(ic.output, dir)
                    val cleanDiags = exactSurefoldLines(clean.output, dir)
                    withClue(
                        "useWerror=$useWerror icOutcome=${ic.task(":compileKotlin")?.outcome} " +
                            "cleanOutcome=${clean.task(":compileKotlin")?.outcome} " +
                            "icDiags=$icDiags cleanDiags=$cleanDiags",
                    ) {
                        ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                        clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                        icDiags shouldBe cleanDiags
                    }
                }
            }
        }

        test("same-site duplicate warning is suppressed when compiler emits only errors") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE_USED, "Provider.kt")
                source(dir, "main", APP_DUP_CALL_USED, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_AND_MISSING, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue("icDiags=$icDiags cleanDiags=$cleanDiags") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    icDiags.none { it.startsWith("w:") } shouldBe true
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("both suppressWarnings and allWarningsAsErrors follow clean Kotlin -Werror precedence") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            suppressWarnings.set(true)
                            allWarningsAsErrors.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue(
                    "icOutcome=${ic.task(":compileKotlin")?.outcome} " +
                        "cleanOutcome=${clean.task(":compileKotlin")?.outcome} " +
                        "icDiags=$icDiags cleanDiags=$cleanDiags",
                ) {
                    ic.task(":compileKotlin")?.outcome shouldBe clean.task(":compileKotlin")?.outcome
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("task freeCompilerArgs.set(emptyList()) clears extension -Werror and -nowarn") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            freeCompilerArgs.add("-Werror")
                        }
                    }
                    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
                        compilerOptions {
                            freeCompilerArgs.set(emptyList())
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue("werrorCleared icDiags=$icDiags cleanDiags=$cleanDiags") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    icDiags shouldBe cleanDiags
                }
            }

            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            freeCompilerArgs.add("-nowarn")
                        }
                    }
                    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
                        compilerOptions {
                            freeCompilerArgs.set(emptyList())
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_DUP_TWO_UNIQUE, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_DUP_TWO_SAME, "Provider.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue("nowarnCleared icDiags=$icDiags cleanDiags=$cleanDiags") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    icDiags.any { it.startsWith("w:") && "provided twice" in it } shouldBe true
                    icDiags shouldBe cleanDiags
                }
            }
        }

        test("multiple diagnostics match fresh count and order on incremental provider edit") {
            withTempDirectory { dir ->
                val wiring =
                    """
                    kotlin {
                        compilerOptions {
                            allWarningsAsErrors.set(true)
                        }
                    }
                    """
                        .trimIndent()
                project(dir, wiring, PROVIDER_PLAIN_VALID)
                dir.resolve("src/main/kotlin/Under.kt").toFile().delete()
                source(dir, "main", PROVIDER_PLAIN_VALID, "Provider.kt")
                source(dir, "main", APP_CALLING_PROVIDER, "App.kt")
                source(dir, "main", APP_SECOND_ROOT, "SecondApp.kt")

                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", PROVIDER_PLAIN_MISSING, "Provider.kt")
                val ic = run(dir, "compileKotlin")
                val clean = run(dir, "clean", "compileKotlin")
                val icDiags = exactSurefoldLines(ic.output, dir)
                val cleanDiags = exactSurefoldLines(clean.output, dir)
                withClue("icDiags=$icDiags cleanDiags=$cleanDiags") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    clean.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                    icDiags.size shouldBe 2
                    icDiags shouldBe cleanDiags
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

private const val PROVIDER_DUP_TWO_UNIQUE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Other\nclass Pump(val other: Other = Other())\nval provider: Module = single<Other> { Other() } + single { other: Other -> Pump(other) }\n"

private const val PROVIDER_DUP_TWO_SAME =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Other\nclass Pump(val other: Other = Other())\nval provider: Module = single<Other> { Other() } + single { other: Other -> Pump(other) } + single { other: Other -> Pump(other) }\n"

private const val PROVIDER_DUP_TWO_UNIQUE_USED =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nval firstPump: Module = single<Other> { Other() }\nval secondPump: Module = single { _: Other -> Pump() }\n"

private const val APP_DUP_CALL_USED =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = firstPump + secondPump\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_UNREAD =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nimport dev.surefold.app.single\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = listOf(single<Pump> { Pump() }).reduce { a, b -> a + b }\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_CONST_SUPPRESS_WARNING =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nconst val SUPPRESS_DUP = \"SUREFOLD_APP_DUPLICATE\"\n@Suppress(SUPPRESS_DUP)\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_CONST_SUPPRESS_ERROR =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nconst val SUPPRESS_MISSING = \"SUREFOLD_APP_MISSING\"\n@Suppress(SUPPRESS_MISSING)\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val PROVIDER_DUP_AND_MISSING =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nclass Missing\nval firstPump: Module = single<Pump> { Pump() }\nval secondPump: Module = single { _: Missing -> Pump() }\n"

private const val APP_SECOND_ROOT =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Second : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_LITERAL_SUPPRESS_MISSING =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\n@Suppress(\"SUREFOLD_APP_MISSING\")\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_UNRELATED_SUPPRESS =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\n@Suppress(\"SUREFOLD_APP_DUPLICATE\")\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_SPOOFED_SUPPRESS =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nannotation class Suppress(vararg val names: String)\n@probe.Suppress(\"SUREFOLD_APP_MISSING\")\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_SUPPRESS_WARNINGS_STR =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\n@Suppress(\"warnings\")\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val PROVIDER_SHARED_SPLIT_VALID =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nclass Missing\nval sharedMod: Module = single<Other> { Other() }\nval dupBase: Module = single { _: Other -> Pump() }\nval missingBase: Module = single<Pump> { Pump() }\n"

private const val PROVIDER_SHARED_SPLIT_INVALID =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nclass Missing\nval sharedMod: Module = single<Pump> { Pump() } + single<Other> { Other() }\nval dupBase: Module = single { _: Other -> Pump() }\nval missingBase: Module = single { _: Missing -> Pump() }\n"

private const val APP_SHARED_DUP_ROOT =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject DupMain : SurefoldApp<Pump>() {\n    override val module: Module = sharedMod + dupBase\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val APP_SHARED_MISSING_ROOT =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject MissingMain : SurefoldApp<Pump>() {\n    override val module: Module = missingBase\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private fun compiledSourcesFromLog(output: String, projectDir: Path): List<String> {
    val root = projectDir.toFile().canonicalPath
    val iteration = Regex("""\[KOTLIN\] compile iteration: (.+)""").findAll(output).toList()
    if (iteration.isNotEmpty()) {
        return iteration
            .flatMap { it.groupValues[1].split(",") }
            .map { it.trim().removePrefix("$root/").removePrefix(root).trimStart('/') }
            .distinct()
            .sorted()
    }
    val all = Regex("""\[KOTLIN\] All kotlin sources: (.+)""").findAll(output).lastOrNull() ?: return emptyList()
    return all.groupValues[1]
        .split(",")
        .map { it.trim().removePrefix("$root/").removePrefix(root).trimStart('/') }
        .sorted()
}

private fun runAny(dir: Path, vararg args: String): org.gradle.testkit.runner.BuildResult =
    try {
        runner(dir, *args).build()
    } catch (e: org.gradle.testkit.runner.UnexpectedBuildFailure) {
        e.buildResult
    }

private fun exactSurefoldLines(output: String, projectDir: Path): List<String> {
    val root = projectDir.toFile().canonicalPath
    val pattern = Regex("""([ew]: file://\S+ surefold-app: .+)""")
    return output
        .lineSequence()
        .mapNotNull { line -> pattern.find(line)?.groupValues?.get(1) }
        .map { it.replace(root, "<ROOT>") }
        .toList()
}
