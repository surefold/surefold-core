package dev.surefold.app.compiler

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Pure-JVM completion gate invoked by `SurefoldCheckerPlugin` after `compileKotlin` succeeds (spec 0325).
 *
 * Holds zero `org.jetbrains.kotlin.*` compiler dependencies so it loads cleanly in Gradle's classloader while reusing
 * the exact same [GraphFactStore], [resolveExpr], and [validateGraph] implementation as the compiler plugin.
 */
object GraphGateMain {
    /**
     * Returns the stable recovery epoch stored beside `committed.bin` when healthy and matching [inputFingerprint], or
     * a fresh `recover-<uuid>` epoch when missing, corrupt, or mismatched. Changing this task input causes Gradle and
     * Kotlin 2.5.0 to automatically perform one clean full compilation and then immediately resume pure IC.
     */
    @JvmStatic
    fun currentEpoch(storeDir: String, inputFingerprint: String): String {
        val storePath = Path.of(storeDir)
        val store = GraphFactStore(storePath)
        val epochFile = storePath.resolve("committed.epoch")
        val loaded = store.loadCommitted(inputFingerprint)
        if (loaded is LoadResult.Ready && Files.exists(epochFile)) {
            val stored = Files.readString(epochFile).trim()
            if (stored.isNotEmpty()) return stored
        }
        return "recover-${UUID.randomUUID()}"
    }

    /**
     * Validate every affected application root (unchanged roots and dirty roots whose transitive dependencies also
     * changed in the same run) against merged committed + staged facts.
     */
    @JvmStatic
    fun runGate(
        storeDir: String,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        currentSourcePaths: Array<String>,
        allWarningsAsErrors: Boolean,
        restoredFromCache: Boolean,
    ): Array<String> {
        val storePath = Path.of(storeDir)
        val store = GraphFactStore(storePath)
        val currentHashes = computeHashes(currentSourcePaths)
        val stagingFile = store.stagingFileFor(attemptId)
        val taintFile = stagingFile.resolveSibling("${stagingFile.fileName}.corrupt")
        if (Files.exists(taintFile)) {
            Files.deleteIfExists(taintFile)
            store.abortStaging(attemptId)
            invalidateCommitted(storePath)
            return arrayOf(
                "e: surefold-app: graph staging state was corrupted during compilation; " +
                    "cleared store so the next build performs fresh analysis",
            )
        }
        val stagedSnapshot =
            if (Files.exists(stagingFile)) {
                readValidStaging(store, attemptId, inputFingerprint)
                    ?: run {
                        store.abortStaging(attemptId)
                        invalidateCommitted(storePath)
                        return arrayOf(
                            "e: surefold-app: graph staging state was corrupt or mismatched; " +
                                "cleared store so the next build performs fresh analysis",
                        )
                    }
            } else {
                null
            }
        val stagedFiles = stagedSnapshot?.files.orEmpty()
        val committed =
            when (val loaded = store.loadCommitted(inputFingerprint, restoredFromCache = restoredFromCache)) {
                is LoadResult.Ready -> loaded.snapshot
                is LoadResult.Fallback -> null
            }

        if (committed == null) {
            return handleFallbackCommit(
                store = store,
                storePath = storePath,
                attemptId = attemptId,
                inputFingerprint = inputFingerprint,
                epoch = epoch,
                currentHashes = currentHashes,
                stagedFiles = stagedFiles,
            )
        }

        return validateAndCommit(
            store = store,
            storePath = storePath,
            attemptId = attemptId,
            inputFingerprint = inputFingerprint,
            epoch = epoch,
            committed = committed,
            currentHashes = currentHashes,
            stagedFiles = stagedFiles,
            allWarningsAsErrors = allWarningsAsErrors,
        )
    }

    private fun handleFallbackCommit(
        store: GraphFactStore,
        storePath: Path,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        currentHashes: Map<String, String>,
        stagedFiles: Map<String, FileGraphFacts>,
    ): Array<String> {
        if (!stagedFiles.keys.containsAll(currentHashes.keys)) {
            store.abortStaging(attemptId)
            invalidateCommitted(storePath)
            return arrayOf(
                "e: surefold-app: committed graph state is missing or invalid and not all sources were recompiled; " +
                    "run compileKotlin again for fresh analysis",
            )
        }
        val seed = GraphSnapshot(inputFingerprint, currentHashes, stagedFiles)
        store.stage(seed, attemptId = attemptId)
        if (!store.commit(attemptId = attemptId, expectedFingerprint = inputFingerprint)) {
            invalidateCommitted(storePath)
            return arrayOf("e: surefold-app: failed to commit initial graph fact store")
        }
        Files.writeString(storePath.resolve("committed.epoch"), epoch)
        return emptyArray()
    }

    @Suppress("LongParameterList")
    private fun validateAndCommit(
        store: GraphFactStore,
        storePath: Path,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        committed: GraphSnapshot,
        currentHashes: Map<String, String>,
        stagedFiles: Map<String, FileGraphFacts>,
        allWarningsAsErrors: Boolean,
    ): Array<String> {
        val diff = committed.diffSources(currentHashes)
        val missingStaged = (diff.edited + diff.added) - stagedFiles.keys
        if (missingStaged.isNotEmpty()) {
            store.abortStaging(attemptId)
            invalidateCommitted(storePath)
            return arrayOf(
                "e: surefold-app: missing staged graph facts for changed source(s): " +
                    "${missingStaged.sorted().joinToString(", ")}; cleared store for fresh analysis",
            )
        }
        val mergedFiles = committed.merge(stagedFiles = stagedFiles, deletedFiles = diff.deleted)
        val mergedSnapshot = GraphSnapshot(inputFingerprint, currentHashes, mergedFiles)
        val affected = mergedSnapshot.affectedRoots(changedFiles = diff.allChanged, previous = committed)
        val declarations = buildMap { mergedFiles.values.forEach { putAll(it.declarations) } }

        val stagingFile = store.stagingFileFor(attemptId)
        val deferredFile = stagingFile.resolveSibling("${stagingFile.fileName}.deferred")
        val deferredRoots =
            if (Files.exists(deferredFile)) {
                Files.readAllLines(deferredFile).filter { it.isNotBlank() }.toSet()
            } else {
                emptySet()
            }
        val (diagnostics, shouldFail) =
            collectDiagnostics(affected, stagedFiles.keys, deferredRoots, declarations, allWarningsAsErrors)

        if (shouldFail) {
            Files.deleteIfExists(deferredFile)
            store.abortStaging(attemptId)
            return diagnostics.toTypedArray()
        }

        store.stage(mergedSnapshot, attemptId = attemptId)
        Files.deleteIfExists(deferredFile)
        if (!store.commit(attemptId = attemptId, expectedFingerprint = inputFingerprint)) {
            invalidateCommitted(storePath)
            return arrayOf("e: surefold-app: failed to commit updated graph fact store")
        }
        Files.writeString(storePath.resolve("committed.epoch"), epoch)
        return diagnostics.toTypedArray()
    }

    private fun collectDiagnostics(
        affected: List<AppRoot>,
        recompiledFiles: Set<String>,
        deferredRoots: Set<String>,
        declarations: Map<DeclKey, ModuleDecl>,
        allWarningsAsErrors: Boolean,
    ): Pair<List<String>, Boolean> {
        val diagnostics = mutableListOf<String>()
        var shouldFail = false
        for (root in affected.filter { needsGateValidation(it, recompiledFiles, deferredRoots, declarations) }) {
            val findings = findingsForRoot(root, declarations)
            for (finding in findings) {
                val prefix = if (finding.severity == FindingSeverity.ERROR) "e:" else "w:"
                val line = finding.at.line ?: 1
                val col = finding.at.column ?: 1
                diagnostics += "$prefix file://${finding.at.file}:$line:$col ${finding.message}"
                if (finding.severity == FindingSeverity.ERROR || allWarningsAsErrors) shouldFail = true
            }
        }
        return diagnostics to shouldFail
    }

    private fun needsGateValidation(
        root: AppRoot,
        recompiledFiles: Set<String>,
        deferredRoots: Set<String>,
        declarations: Map<DeclKey, ModuleDecl>,
    ): Boolean =
        root.rootSite.file !in recompiledFiles ||
            root.name in deferredRoots ||
            refsOfExpr(root.expr).any { key -> declarations[key]?.let { it.at.file !in recompiledFiles } == true }

    private fun findingsForRoot(root: AppRoot, declarations: Map<DeclKey, ModuleDecl>): List<GraphFinding> {
        val resolved = resolveExpr(root.expr, declarations, root.rootSite.file)
        val findings =
            validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
                // Only warnings may be suppressed by @Suppress; compiler errors are never suppressible.
                .filterNot { it.severity == FindingSeverity.WARNING && it.kind.diagnosticName() in root.suppressed }
        return filterSuppressedWarnings(findings)
    }

    private fun refsOfExpr(expr: ModuleExpr): Set<DeclKey> =
        when (expr) {
            is ModuleExpr.Ref -> setOf(expr.key)
            is ModuleExpr.Plus -> refsOfExpr(expr.left) + refsOfExpr(expr.right)
            is ModuleExpr.Overriding -> refsOfExpr(expr.left) + refsOfExpr(expr.right)
            is ModuleExpr.OverridingConfig -> refsOfExpr(expr.left)
            is ModuleExpr.Choice -> expr.branches.flatMapTo(mutableSetOf(), ::refsOfExpr)
            is ModuleExpr.BoundTo -> refsOfExpr(expr.left)
            is ModuleExpr.Nodes,
            is ModuleExpr.Unread -> emptySet()
        }

    private fun invalidateCommitted(storePath: Path) {
        Files.deleteIfExists(storePath.resolve("committed.bin"))
        Files.deleteIfExists(storePath.resolve("committed.epoch"))
    }

    private fun readValidStaging(
        store: GraphFactStore,
        attemptId: String,
        inputFingerprint: String,
    ): GraphSnapshot? {
        val file = store.stagingFileFor(attemptId)
        if (!Files.exists(file)) return null
        val bytes =
            try {
                Files.readAllBytes(file)
            } catch (_: Exception) {
                return null
            }
        return when (val decoded = decodeWithAttempt(bytes)) {
            is DecodeResult.Ok ->
                decoded.decoded
                    .takeIf {
                        it.attemptId == attemptId && it.snapshot.inputFingerprint == inputFingerprint
                    }
                    ?.snapshot

            is DecodeResult.Bad -> null
        }
    }

    private fun computeHashes(paths: Array<String>): Map<String, String> = buildMap {
        for (raw in paths) {
            val path = Path.of(raw)
            if (Files.isRegularFile(path)) {
                put(raw, sha256Hex(Files.readAllBytes(path)))
            }
        }
    }

    /** Match `kotlinc` 2.5.0: suppress a WARNING on the exact same source coordinate as an ERROR. */
    private fun filterSuppressedWarnings(findings: List<GraphFinding>): List<GraphFinding> {
        val errorSites = findings.filter { it.severity == FindingSeverity.ERROR }.map { it.at }.toSet()
        return findings.filterNot { it.severity == FindingSeverity.WARNING && it.at in errorSites }
    }
}
