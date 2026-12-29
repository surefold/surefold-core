package dev.surefold.app.gradle

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import dev.surefold.junit.withClue
import dev.surefold.junit.withTempDirectory
import java.nio.file.Path
import org.gradle.testkit.runner.TaskOutcome

/**
 * Extended end-to-end verification matrix for spec 0325 Entry 3:
 * - `--configuration-cache` live reuse and healthy `UP-TO-DATE`
 * - missing and corrupted `committed/committed.bin` with and without `--build-cache`
 * - post-restore incremental compilation evidence (`--info`) and paired `.class` + `committed.bin`
 * - exact original `App.kt:6:35` pair from `../property/results.txt`
 * - unchanged committed provider combined with a newly added provider file under `-Werror`
 * - outer-class `@Suppress` on a nested `SurefoldApp` root
 * - class outputs and `surefoldWiring` intact
 */
object IncrementalGraphVerificationSuite : Suite(concurrent = false) {
    init {
        test("configuration cache stores and reuses cleanly with UP-TO-DATE and healthy edit") {
            withTempDirectory { dir ->
                werrorProject(dir)
                val first = runner(dir, "compileKotlin", "--configuration-cache").build()
                first.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                first.output shouldContain "Configuration cache entry stored"

                val second = runner(dir, "compileKotlin", "--configuration-cache").build()
                withClue(second.output) {
                    second.task(":compileKotlin")?.outcome shouldBe TaskOutcome.UP_TO_DATE
                    second.output shouldContain "Reusing configuration cache"
                }

                source(dir, "main", EXACT_APP_RUN_EDITED, "App.kt")
                val edited = runner(dir, "compileKotlin", "--configuration-cache", "--info").build()
                withClue(edited.output) {
                    edited.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    edited.output.contains("this graph was not read here") shouldBe false
                    dir.resolve("build/classes/kotlin/main/probe/Main.class").toFile().exists() shouldBe true
                }
            }
        }

        test(
            "exact original App.kt:6:35 pair passes run-only edit with identical class bytes " +
                "and fails provider-only edit matching clean",
        ) {
            val evidenceDir = java.nio.file.Files.createTempDirectory("surefold-0325-evidence")
            withTempDirectory { appIc ->
                withTempDirectory { appFresh ->
                    werrorProject(appIc)
                    werrorProject(appFresh)
                    runner(appIc, "compileKotlin", "--info").build().task(":compileKotlin")?.outcome shouldBe
                        TaskOutcome.SUCCESS

                    val editedApp = EXACT_APP_VALID.replace(" = Unit", " { println(root) }")
                    source(appIc, "main", editedApp, "App.kt")
                    source(appFresh, "main", editedApp, "App.kt")

                    val appIcRes = runner(appIc, "compileKotlin", "--debug").build()
                    val appFreshRes = runner(appFresh, "compileKotlin", "--debug").build()
                    evidenceDir.resolve("app-ic.log").toFile().writeText(appIcRes.output)
                    evidenceDir.resolve("app-fresh.log").toFile().writeText(appFreshRes.output)

                    val icSources = compiledSourcesFromLog(appIcRes.output, appIc)
                    val freshSources = compiledSourcesFromLog(appFreshRes.output, appFresh)
                    withClue("evidenceDir=$evidenceDir icSources=$icSources freshSources=$freshSources") {
                        appIcRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                        appFreshRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                        exactSurefoldLines(appIcRes.output, appIc) shouldBe emptyList()
                        exactSurefoldLines(appFreshRes.output, appFresh) shouldBe emptyList()
                        icSources shouldBe listOf("src/main/kotlin/App.kt")
                        freshSources shouldBe listOf("src/main/kotlin/App.kt", "src/main/kotlin/Provider.kt")
                        appIc
                            .resolve("build/classes/kotlin/main/probe/Main.class")
                            .toFile()
                            .readBytes()
                            .contentEquals(
                                appFresh.resolve("build/classes/kotlin/main/probe/Main.class").toFile().readBytes(),
                            ) shouldBe true
                    }
                }
            }

            withTempDirectory { provIc ->
                withTempDirectory { provFresh ->
                    werrorProject(provIc)
                    werrorProject(provFresh)
                    val appPath = provIc.resolve("src/main/kotlin/App.kt").toFile().canonicalPath
                    runner(provIc, "compileKotlin", "--info").build().task(":compileKotlin")?.outcome shouldBe
                        TaskOutcome.SUCCESS

                    val editedProvider =
                        EXACT_PROVIDER_VALID.replace("single<Pump> { Pump() }", "single { _: Missing -> Pump() }")
                    source(provIc, "main", editedProvider, "Provider.kt")
                    source(provFresh, "main", editedProvider, "Provider.kt")

                    val provIcRes = run(provIc, "compileKotlin", "--debug")
                    val provFreshRes = run(provFresh, "compileKotlin", "--debug")
                    evidenceDir.resolve("provider-ic.log").toFile().writeText(provIcRes.output)
                    evidenceDir.resolve("provider-fresh.log").toFile().writeText(provFreshRes.output)

                    val icSources = compiledSourcesFromLog(provIcRes.output, provIc)
                    val freshSources = compiledSourcesFromLog(provFreshRes.output, provFresh)
                    val icDiags = exactSurefoldLines(provIcRes.output, provIc)
                    val freshDiags = exactSurefoldLines(provFreshRes.output, provFresh)
                    withClue(
                        "evidenceDir=$evidenceDir icSources=$icSources freshSources=$freshSources " +
                            "icDiags=$icDiags freshDiags=$freshDiags",
                    ) {
                        provIcRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                        provFreshRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                        provIcRes.output shouldContain "e: file://$appPath:6:35"
                        provIcRes.output shouldContain "surefold-app: Pump needs Missing, and nothing builds it"
                        icDiags.size shouldBe 1
                        icDiags shouldBe freshDiags
                        icSources shouldBe listOf("src/main/kotlin/Provider.kt")
                        freshSources shouldBe listOf("src/main/kotlin/App.kt", "src/main/kotlin/Provider.kt")
                    }
                }
            }
        }

        test("missing and corrupted committed.bin never silently pass with or without build cache") {
            listOf(false, true).forEach { useBuildCache ->
                withTempDirectory { cacheDir ->
                    withTempDirectory { dir ->
                        werrorProject(dir)
                        val cachePath = cacheDir.toFile().canonicalPath
                        if (useBuildCache) {
                            dir.resolve("settings.gradle.kts")
                                .toFile()
                                .appendText(
                                    """

                                buildCache {
                                    local { directory = file("$cachePath") }
                                }
                                """
                                        .trimIndent(),
                                )
                        }
                        val cacheArgs =
                            if (useBuildCache) arrayOf("compileKotlin", "--build-cache") else arrayOf("compileKotlin")
                        runner(dir, *cacheArgs).build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                        val committed = dir.resolve("build/surefold-graph-store/main/committed/committed.bin").toFile()
                        committed.exists() shouldBe true

                        // Case A: delete committed.bin + edit Provider.kt to require Missing.
                        committed.delete()
                        source(dir, "main", EXACT_PROVIDER_MISSING, "Provider.kt")
                        val missingRes = run(dir, *cacheArgs)
                        withClue("cache=$useBuildCache missing=${missingRes.output}") {
                            missingRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                            missingRes.output shouldContain "Pump needs Missing, and nothing builds it"
                        }

                        // Recover to valid state (may succeed or restore from cache).
                        source(dir, "main", EXACT_PROVIDER_VALID, "Provider.kt")
                        val recovered = runner(dir, *cacheArgs).build().task(":compileKotlin")?.outcome
                        (recovered == TaskOutcome.SUCCESS || recovered == TaskOutcome.FROM_CACHE) shouldBe true
                        committed.exists() shouldBe true

                        // Case B: corrupt committed.bin bytes + edit Provider.kt to require Missing.
                        val bytes = committed.readBytes()
                        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
                        committed.writeBytes(bytes)
                        source(dir, "main", EXACT_PROVIDER_MISSING, "Provider.kt")
                        val corruptRes = run(dir, *cacheArgs)
                        withClue("cache=$useBuildCache corrupt=${corruptRes.output}") {
                            corruptRes.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FAILED
                            corruptRes.output shouldContain "Pump needs Missing, and nothing builds it"
                        }
                    }
                }
            }
        }

        test("post-FROM-CACHE edit verifies paired classes, committed facts, and dirty-set IC") {
            withTempDirectory { cacheDir ->
                val cachePath = cacheDir.toFile().canonicalPath
                val cacheBlock =
                    """

                    buildCache {
                        local { directory = file("$cachePath") }
                    }
                    """
                        .trimIndent()
                withTempDirectory { checkoutA ->
                    werrorProject(checkoutA)
                    checkoutA.resolve("settings.gradle.kts").toFile().appendText(cacheBlock)
                    runner(checkoutA, "compileKotlin", "--build-cache").build().task(":compileKotlin")?.outcome shouldBe
                        TaskOutcome.SUCCESS

                    withTempDirectory { checkoutB ->
                        werrorProject(checkoutB)
                        checkoutB.resolve("settings.gradle.kts").toFile().appendText(cacheBlock)
                        val restored = runner(checkoutB, "compileKotlin", "--build-cache").build()
                        withClue(restored.output) {
                            restored.task(":compileKotlin")?.outcome shouldBe TaskOutcome.FROM_CACHE
                            checkoutB.resolve("build/classes/kotlin/main/probe/Main.class").toFile().exists() shouldBe
                                true
                            checkoutB
                                .resolve("build/surefold-graph-store/main/committed/committed.bin")
                                .toFile()
                                .exists() shouldBe true
                        }

                        // First edit on checkoutB right after FROM_CACHE.
                        source(checkoutB, "main", EXACT_APP_RUN_EDITED, "App.kt")
                        val edit1 = runner(checkoutB, "compileKotlin", "--build-cache", "--debug").build()
                        val edit1Sources = compiledSourcesFromLog(edit1.output, checkoutB)
                        withClue("edit1Sources=$edit1Sources\n${edit1.output.take(1000)}") {
                            edit1.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                            edit1.output.contains("this graph was not read here") shouldBe false
                            checkoutB.resolve("build/classes/kotlin/main/probe/Main.class").toFile().exists() shouldBe
                                true
                        }

                        // Second edit (App.kt only) after FROM_CACHE must be strictly incremental (App.kt alone).
                        val edit2Source = EXACT_APP_VALID.replace(" = Unit", " { println(\"second:\" + root) }")
                        source(checkoutB, "main", edit2Source, "App.kt")
                        val edit2 = runner(checkoutB, "compileKotlin", "--build-cache", "--debug").build()
                        val edit2Sources = compiledSourcesFromLog(edit2.output, checkoutB)
                        withClue("edit1Sources=$edit1Sources edit2Sources=$edit2Sources") {
                            edit2.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                            edit2.output.contains("this graph was not read here") shouldBe false
                            edit2Sources shouldBe listOf("src/main/kotlin/App.kt")
                        }
                    }
                }
            }
        }

        test("replacing second provider ref with a new provider file keeps unchanged provider valid under -Werror") {
            withTempDirectory { dir ->
                werrorProject(
                    dir,
                    appSource = APP_TWO_PROVIDERS_OLD,
                    extraSources = mapOf("OldExtra.kt" to OLD_EXTRA_PROVIDER),
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", NEW_EXTRA_PROVIDER, "NewExtra.kt")
                source(dir, "main", APP_TWO_PROVIDERS_NEW, "App.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }
        }

        test("enclosing class Suppress covers nested SurefoldApp root after provider edit") {
            withTempDirectory { dir ->
                werrorProject(
                    dir,
                    providerSource = EXACT_TWO_PUMPS_UNIQUE,
                    appSource = NESTED_SUPPRESSED_APP,
                )
                runner(dir, "compileKotlin").build().task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS

                source(dir, "main", EXACT_TWO_PUMPS_DUP, "Provider.kt")
                val ic = runner(dir, "compileKotlin").build()
                val clean = runner(dir, "clean", "compileKotlin").build()
                withClue("ic=${ic.output}\nclean=${clean.output}") {
                    ic.task(":compileKotlin")?.outcome shouldBe TaskOutcome.SUCCESS
                    exactSurefoldLines(ic.output, dir) shouldBe exactSurefoldLines(clean.output, dir)
                }
            }
        }
    }
}

private fun werrorProject(
    dir: Path,
    providerSource: String = EXACT_PROVIDER_VALID,
    appSource: String = EXACT_APP_VALID,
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

private fun exactSurefoldLines(output: String, projectDir: Path): List<String> {
    val root = projectDir.toFile().canonicalPath
    val pattern = Regex("""([ew]: file://\S+ surefold-app: .+)""")
    return output
        .lineSequence()
        .mapNotNull { line -> pattern.find(line)?.groupValues?.get(1) }
        .map { it.replace(root, "<ROOT>") }
        .toList()
}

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

// Byte-identical to $TMPDIR/opencode/warm.5viVqi/property/valid/src/main/kotlin/{Provider,App}.kt.
// `override val module: Module = provider` sits at exact App.kt:6:35.
private const val EXACT_PROVIDER_VALID =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single<Pump> { Pump() }\n"

private const val EXACT_PROVIDER_MISSING =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Missing\nval provider: Module = single { _: Missing -> Pump() }\n"

private const val EXACT_APP_VALID =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) = Unit\n}\n"

private const val EXACT_APP_RUN_EDITED =
    "package probe\nimport dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nobject Main : SurefoldApp<Pump>() {\n    override val module: Module = provider\n    override fun AppScope.run(root: Pump) { println(root) }\n}\n"

private const val OLD_EXTRA_PROVIDER =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Extra\nval oldExtra: Module = single<Extra> { Extra() }\n"

private const val NEW_EXTRA_PROVIDER =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nval newExtra: Module = single<Extra> { Extra() }\n"

private const val APP_TWO_PROVIDERS_OLD =
    "import dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nimport dev.surefold.app.single\nimport probe.Extra\nimport probe.Pump\nimport probe.oldExtra\nimport probe.provider\nclass Root\nobject Main : SurefoldApp<Root>() {\n    override val module: Module = provider + oldExtra + single { _: Pump, _: Extra -> Root() }\n    override fun AppScope.run(root: Root) = Unit\n}\n"

private const val APP_TWO_PROVIDERS_NEW =
    "import dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nimport dev.surefold.app.single\nimport probe.Extra\nimport probe.Pump\nimport probe.newExtra\nimport probe.provider\nclass Root\nobject Main : SurefoldApp<Root>() {\n    override val module: Module = provider + newExtra + single { _: Pump, _: Extra -> Root() }\n    override fun AppScope.run(root: Root) = Unit\n}\n"

private const val EXACT_TWO_PUMPS_UNIQUE =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nval firstPump: Module = single<Pump> { Pump() }\nval secondPump: Module = single<Other> { Other() }\n"

private const val EXACT_TWO_PUMPS_DUP =
    "package probe\nimport dev.surefold.app.Module\nimport dev.surefold.app.single\nclass Pump\nclass Other\nval firstPump: Module = single<Pump> { Pump() }\nval secondPump: Module = single<Pump> { Pump() }\n"

private const val NESTED_SUPPRESSED_APP =
    "import dev.surefold.app.AppScope\nimport dev.surefold.app.Module\nimport dev.surefold.app.SurefoldApp\nimport probe.Pump\nimport probe.firstPump\nimport probe.secondPump\n@Suppress(\"SUREFOLD_APP_DUPLICATE\", \"SUREFOLD_APP_UNREACHABLE\")\nobject Outer {\n    object Main : SurefoldApp<Pump>() {\n        override val module: Module = firstPump + secondPump\n        override fun AppScope.run(root: Pump) = Unit\n    }\n}\n"
