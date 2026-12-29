package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Verifies that deferred roots are bound inside the integrity-protected staging snapshot (no sidecar file) and are
 * authoritatively validated on both fallback (missing `committed.bin`) and ordinary (intact `committed.bin`) paths
 * (spec 0325).
 */
object GraphGateDeferredSuite : Suite() {
    init {
        test("fallback validates deferred invalid root and refuses to commit when committed.bin is missing") {
            val dir = createTempDirectory("surefold-gate-deferred-fb")
            try {
                val appFile = dir.resolve("src/main/kotlin/App.kt")
                val provFile = dir.resolve("src/main/kotlin/Provider.kt")
                Files.createDirectories(appFile.parent)
                Files.writeString(appFile, "// app")
                Files.writeString(provFile, "// bad provider")

                val storeDir = dir.resolve("build/surefold-graph")
                val store = GraphFactStore(storeDir)
                val (appFacts, provFacts) = badGraphFacts()
                val snapshot =
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = emptyMap(),
                        files = mapOf(appFacts.file to appFacts, provFacts.file to provFacts),
                        deferredRoots = setOf("probe.Main"),
                    )
                store.stage(snapshot, attemptId = "attempt-1")

                val diags =
                    GraphGateMain.runGate(
                        storeDir = storeDir.toString(),
                        attemptId = "attempt-1",
                        inputFingerprint = "fp-1",
                        epoch = "deterministic",
                        projectDir = dir.toString(),
                        currentSourcePaths = arrayOf(appFile.toString(), provFile.toString()),
                        allWarningsAsErrors = false,
                        suppressWarnings = false,
                        restoredFromCache = false,
                    )

                diags.size shouldBe 1
                diags[0] shouldContain "e: file://"
                diags[0] shouldContain "Pump needs Missing, and nothing builds it"
                Files.exists(storeDir.resolve("committed/committed.bin")) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("ordinary path validates deferred invalid root from staging even with committed.bin intact") {
            val dir = createTempDirectory("surefold-gate-deferred-ord")
            try {
                val appFile = dir.resolve("src/main/kotlin/App.kt")
                val provFile = dir.resolve("src/main/kotlin/Provider.kt")
                Files.createDirectories(appFile.parent)
                Files.writeString(appFile, "// app")
                Files.writeString(provFile, "// valid provider")

                val storeDir = dir.resolve("build/surefold-graph")
                val store = GraphFactStore(storeDir)
                val (appFacts, validProvFacts) = validGraphFacts()
                val validHashes =
                    mapOf(
                        "src/main/kotlin/App.kt" to sha256Hex(Files.readAllBytes(appFile)),
                        "src/main/kotlin/Provider.kt" to sha256Hex(Files.readAllBytes(provFile)),
                    )
                val seed =
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = validHashes,
                        files = mapOf(appFacts.file to appFacts, validProvFacts.file to validProvFacts),
                    )
                store.stage(seed, attemptId = "seed-attempt")
                store.commit(attemptId = "seed-attempt", expectedFingerprint = "fp-1") shouldBe true

                // Now stage both files with probe.Main deferred and Provider.kt invalid (no .deferred sidecar).
                Files.writeString(provFile, "// bad provider")
                val (badAppFacts, badProvFacts) = badGraphFacts()
                store.stage(
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = emptyMap(),
                        files = mapOf(badAppFacts.file to badAppFacts, badProvFacts.file to badProvFacts),
                        deferredRoots = setOf("probe.Main"),
                    ),
                    attemptId = "attempt-2",
                )
                val committedBefore = storeDir.resolve("committed/committed.bin").readBytes()

                val diags =
                    GraphGateMain.runGate(
                        storeDir = storeDir.toString(),
                        attemptId = "attempt-2",
                        inputFingerprint = "fp-1",
                        epoch = "deterministic",
                        projectDir = dir.toString(),
                        currentSourcePaths = arrayOf(appFile.toString(), provFile.toString()),
                        allWarningsAsErrors = false,
                        suppressWarnings = false,
                        restoredFromCache = false,
                    )

                diags.size shouldBe 1
                diags[0] shouldContain "e: file://"
                diags[0] shouldContain "Pump needs Missing, and nothing builds it"
                storeDir.resolve("committed/committed.bin").readBytes().contentEquals(committedBefore) shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("truncated staging snapshot is rejected rather than silently accepted") {
            val dir = createTempDirectory("surefold-gate-deferred-trunc")
            try {
                val appFile = dir.resolve("src/main/kotlin/App.kt")
                Files.createDirectories(appFile.parent)
                Files.writeString(appFile, "// app")

                val storeDir = dir.resolve("build/surefold-graph")
                val store = GraphFactStore(storeDir)
                val (appFacts, _) = badGraphFacts()
                store.stage(
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = emptyMap(),
                        files = mapOf(appFacts.file to appFacts),
                        deferredRoots = setOf("probe.Main"),
                    ),
                    attemptId = "attempt-trunc",
                )
                val stagingFile = store.stagingFileFor("attempt-trunc")
                val bytes = stagingFile.readBytes()
                stagingFile.writeBytes(bytes.copyOf(bytes.size / 2))

                val diags =
                    GraphGateMain.runGate(
                        storeDir = storeDir.toString(),
                        attemptId = "attempt-trunc",
                        inputFingerprint = "fp-1",
                        epoch = "deterministic",
                        projectDir = dir.toString(),
                        currentSourcePaths = arrayOf(appFile.toString()),
                        allWarningsAsErrors = false,
                        suppressWarnings = false,
                        restoredFromCache = false,
                    )

                diags.size shouldBe 1
                diags[0] shouldContain "corrupt or mismatched"
                Files.exists(storeDir.resolve("committed/committed.bin")) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("fallback preserves non-failing warning diagnostics for deferred roots") {
            val dir = createTempDirectory("surefold-gate-deferred-warn")
            try {
                val appFile = dir.resolve("src/main/kotlin/App.kt")
                val provFile = dir.resolve("src/main/kotlin/Provider.kt")
                Files.createDirectories(appFile.parent)
                Files.writeString(appFile, "// app")
                Files.writeString(provFile, "// unreachable warning provider")

                val storeDir = dir.resolve("build/surefold-graph")
                val store = GraphFactStore(storeDir)
                val (appFacts, warnProvFacts) = warningGraphFacts()
                store.stage(
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = emptyMap(),
                        files = mapOf(appFacts.file to appFacts, warnProvFacts.file to warnProvFacts),
                        deferredRoots = setOf("probe.Main"),
                    ),
                    attemptId = "attempt-warn",
                )

                val diags =
                    GraphGateMain.runGate(
                        storeDir = storeDir.toString(),
                        attemptId = "attempt-warn",
                        inputFingerprint = "fp-1",
                        epoch = "deterministic",
                        projectDir = dir.toString(),
                        currentSourcePaths = arrayOf(appFile.toString(), provFile.toString()),
                        allWarningsAsErrors = false,
                        suppressWarnings = false,
                        restoredFromCache = false,
                    )

                diags.size shouldBe 1
                diags[0] shouldContain "w: file://"
                diags[0] shouldContain "nothing reaches Other"
                Files.exists(storeDir.resolve("committed/committed.bin")) shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }
}

private fun badGraphFacts(): Pair<FileGraphFacts, FileGraphFacts> {
    val appSite = FactSite("src/main/kotlin/App.kt", line = 6, column = 35)
    val provSite = FactSite("src/main/kotlin/Provider.kt", line = 5, column = 25)
    val provKey = DeclKey(DeclKind.PROPERTY, "probe/provider")
    val appFacts =
        FileGraphFacts(
            file = "src/main/kotlin/App.kt",
            roots =
                listOf(
                    AppRoot(
                        name = "probe.Main",
                        rootKey = "probe.Pump",
                        rootSite = appSite,
                        unreadSite = appSite,
                        expr = ModuleExpr.Ref("probe/provider", appSite, DeclKind.PROPERTY),
                        suppressed = emptySet(),
                    ),
                ),
            declarations = emptyMap(),
        )
    val provFacts =
        FileGraphFacts(
            file = "src/main/kotlin/Provider.kt",
            roots = emptyList(),
            declarations =
                mapOf(
                    provKey to
                        ModuleDecl(
                            key = provKey,
                            at = provSite,
                            expr =
                                ModuleExpr.Nodes(
                                    GraphFragment(
                                        provides = mapOf("probe.Pump" to provSite),
                                        needs = listOf(FactNeed("probe.Missing", "probe.Pump", provSite)),
                                        shadows = emptyList(),
                                        alternatives = emptySet(),
                                    ),
                                ),
                        ),
                ),
        )
    return appFacts to provFacts
}

private fun validGraphFacts(): Pair<FileGraphFacts, FileGraphFacts> {
    val appSite = FactSite("src/main/kotlin/App.kt", line = 6, column = 35)
    val provSite = FactSite("src/main/kotlin/Provider.kt", line = 5, column = 25)
    val provKey = DeclKey(DeclKind.PROPERTY, "probe/provider")
    val appFacts =
        FileGraphFacts(
            file = "src/main/kotlin/App.kt",
            roots =
                listOf(
                    AppRoot(
                        name = "probe.Main",
                        rootKey = "probe.Pump",
                        rootSite = appSite,
                        unreadSite = appSite,
                        expr = ModuleExpr.Ref("probe/provider", appSite, DeclKind.PROPERTY),
                        suppressed = emptySet(),
                    ),
                ),
            declarations = emptyMap(),
        )
    val provFacts =
        FileGraphFacts(
            file = "src/main/kotlin/Provider.kt",
            roots = emptyList(),
            declarations =
                mapOf(
                    provKey to
                        ModuleDecl(
                            key = provKey,
                            at = provSite,
                            expr =
                                ModuleExpr.Nodes(
                                    GraphFragment(
                                        provides = mapOf("probe.Pump" to provSite),
                                        needs = emptyList(),
                                        shadows = emptyList(),
                                        alternatives = emptySet(),
                                    ),
                                ),
                        ),
                ),
        )
    return appFacts to provFacts
}

private fun warningGraphFacts(): Pair<FileGraphFacts, FileGraphFacts> {
    val appSite = FactSite("src/main/kotlin/App.kt", line = 6, column = 35)
    val provSite = FactSite("src/main/kotlin/Provider.kt", line = 5, column = 25)
    val provKey = DeclKey(DeclKind.PROPERTY, "probe/provider")
    val appFacts =
        FileGraphFacts(
            file = "src/main/kotlin/App.kt",
            roots =
                listOf(
                    AppRoot(
                        name = "probe.Main",
                        rootKey = "probe.Pump",
                        rootSite = appSite,
                        unreadSite = appSite,
                        expr = ModuleExpr.Ref("probe/provider", appSite, DeclKind.PROPERTY),
                        suppressed = emptySet(),
                    ),
                ),
            declarations = emptyMap(),
        )
    val provFacts =
        FileGraphFacts(
            file = "src/main/kotlin/Provider.kt",
            roots = emptyList(),
            declarations =
                mapOf(
                    provKey to
                        ModuleDecl(
                            key = provKey,
                            at = provSite,
                            expr =
                                ModuleExpr.Nodes(
                                    GraphFragment(
                                        provides = mapOf("probe.Pump" to provSite, "probe.Other" to provSite),
                                        needs = emptyList(),
                                        shadows = emptyList(),
                                        alternatives = emptySet(),
                                    ),
                                ),
                        ),
                ),
        )
    return appFacts to provFacts
}
