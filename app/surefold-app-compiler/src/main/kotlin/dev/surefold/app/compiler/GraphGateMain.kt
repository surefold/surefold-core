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
        projectDir: String,
        currentSourcePaths: Array<String>,
        allWarningsAsErrors: Boolean,
        suppressWarnings: Boolean,
        restoredFromCache: Boolean,
    ): Array<String> {
        val storePath = Path.of(storeDir)
        val projectRoot = Path.of(projectDir).toAbsolutePath().normalize()
        val store = GraphFactStore(storePath)
        val currentHashes = computeHashes(currentSourcePaths, projectRoot)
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
        // Filter staged entries strictly to current sources so deleted/obsolete files cannot hide missing refs.
        val stagedFiles =
            stagedSnapshot
                ?.files
                .orEmpty()
                .entries
                .associate { (_, facts) ->
                    val rel = relativizeFileFacts(facts, projectRoot)
                    rel.file to rel
                }
                .filterKeys { it in currentHashes }
        val deferredRoots = stagedSnapshot?.deferredRoots.orEmpty()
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
                projectRoot = projectRoot,
                currentHashes = currentHashes,
                stagedFiles = stagedFiles,
                deferredRoots = deferredRoots,
                allWarningsAsErrors = allWarningsAsErrors,
                suppressWarnings = suppressWarnings,
            )
        }

        return validateAndCommit(
            store = store,
            storePath = storePath,
            attemptId = attemptId,
            inputFingerprint = inputFingerprint,
            epoch = epoch,
            projectRoot = projectRoot,
            committed = committed,
            currentHashes = currentHashes,
            stagedFiles = stagedFiles,
            deferredRoots = deferredRoots,
            allWarningsAsErrors = allWarningsAsErrors,
            suppressWarnings = suppressWarnings,
        )
    }

    @Suppress("LongParameterList")
    private fun handleFallbackCommit(
        store: GraphFactStore,
        storePath: Path,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        projectRoot: Path,
        currentHashes: Map<String, String>,
        stagedFiles: Map<String, FileGraphFacts>,
        deferredRoots: Set<String>,
        allWarningsAsErrors: Boolean,
        suppressWarnings: Boolean,
    ): Array<String> {
        var fallbackDiagnostics = emptyList<String>()
        if (deferredRoots.isNotEmpty()) {
            val declarations = buildMap { stagedFiles.values.forEach { putAll(it.declarations) } }
            val roots = stagedFiles.values.flatMap { it.roots }.filter { it.name in deferredRoots }
            val (diagnostics, shouldFail) =
                collectDiagnostics(
                    roots,
                    emptySet(),
                    deferredRoots,
                    declarations,
                    projectRoot,
                    allWarningsAsErrors,
                    suppressWarnings,
                )
            if (shouldFail) {
                store.abortStaging(attemptId)
                invalidateCommitted(storePath)
                return diagnostics.toTypedArray()
            }
            fallbackDiagnostics = diagnostics
        }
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
        return fallbackDiagnostics.toTypedArray()
    }

    @Suppress("LongParameterList")
    private fun validateAndCommit(
        store: GraphFactStore,
        storePath: Path,
        attemptId: String,
        inputFingerprint: String,
        epoch: String,
        projectRoot: Path,
        committed: GraphSnapshot,
        currentHashes: Map<String, String>,
        stagedFiles: Map<String, FileGraphFacts>,
        deferredRoots: Set<String>,
        allWarningsAsErrors: Boolean,
        suppressWarnings: Boolean,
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
        // Include stagedFiles.keys so recompiled providers with unchanged text hashes (e.g. constructor changes)
        // still trigger reverse-edge root validation.
        val affected =
            mergedSnapshot.affectedRoots(changedFiles = diff.allChanged + stagedFiles.keys, previous = committed)
        val declarations = buildMap { mergedFiles.values.forEach { putAll(it.declarations) } }

        val (diagnostics, shouldFail) =
            collectDiagnostics(
                affected,
                stagedFiles.keys,
                deferredRoots,
                declarations,
                projectRoot,
                allWarningsAsErrors,
                suppressWarnings,
            )

        if (shouldFail) {
            store.abortStaging(attemptId)
            return diagnostics.toTypedArray()
        }

        store.stage(mergedSnapshot, attemptId = attemptId)
        if (!store.commit(attemptId = attemptId, expectedFingerprint = inputFingerprint)) {
            invalidateCommitted(storePath)
            return arrayOf("e: surefold-app: failed to commit updated graph fact store")
        }
        Files.writeString(storePath.resolve("committed.epoch"), epoch)
        return diagnostics.toTypedArray()
    }

    @Suppress("LongParameterList")
    private fun collectDiagnostics(
        affected: List<AppRoot>,
        recompiledFiles: Set<String>,
        deferredRoots: Set<String>,
        declarations: Map<DeclKey, ModuleDecl>,
        projectRoot: Path,
        allWarningsAsErrors: Boolean,
        suppressWarnings: Boolean,
    ): Pair<List<String>, Boolean> {
        val diagnostics = mutableListOf<String>()
        var shouldFail = false
        for (root in affected.filter { needsGateValidation(it, recompiledFiles, deferredRoots, declarations) }) {
            val findings = findingsForRoot(root, declarations, suppressWarnings, allWarningsAsErrors)
            for (finding in findings) {
                val promotedToError = finding.severity == FindingSeverity.ERROR || allWarningsAsErrors
                val prefix = if (promotedToError) "e:" else "w:"
                val displayPath = absolutizePath(finding.at.file, projectRoot)
                val line = finding.at.line ?: 1
                val col = finding.at.column ?: 1
                diagnostics += "$prefix file://$displayPath:$line:$col ${finding.message}"
                if (promotedToError) shouldFail = true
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
            usesExternalDecl(root.expr, recompiledFiles, declarations, mutableSetOf())

    private fun usesExternalDecl(
        expr: ModuleExpr,
        recompiledFiles: Set<String>,
        declarations: Map<DeclKey, ModuleDecl>,
        seen: MutableSet<DeclKey>,
    ): Boolean =
        refsOfExpr(expr).any { key ->
            val decl = declarations[key]
            when {
                decl == null -> false
                decl.at.file !in recompiledFiles -> true
                !seen.add(key) -> false
                else -> usesExternalDecl(decl.expr, recompiledFiles, declarations, seen)
            }
        }

    private fun findingsForRoot(
        root: AppRoot,
        declarations: Map<DeclKey, ModuleDecl>,
        suppressWarnings: Boolean,
        allWarningsAsErrors: Boolean,
    ): List<GraphFinding> {
        val resolved = resolveExpr(root.expr, declarations, root.rootSite.file)
        // Kotlin 2.5 CLICompiler disables -nowarn / suppressWarnings filtering when -Werror is active.
        val effectiveSuppress = suppressWarnings && !allWarningsAsErrors
        val findings =
            validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
                // Only warnings may be suppressed by @Suppress or suppressWarnings; compiler errors are never hidden.
                .filterNot {
                    it.severity == FindingSeverity.WARNING &&
                        (effectiveSuppress || it.kind.diagnosticName() in root.suppressed)
                }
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
        Files.deleteIfExists(storePath.resolve("committed/committed.bin"))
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

    private fun computeHashes(paths: Array<String>, projectRoot: Path): Map<String, String> = buildMap {
        for (raw in paths) {
            val path = Path.of(raw)
            if (Files.isRegularFile(path)) {
                put(relativizePath(raw, projectRoot), sha256Hex(Files.readAllBytes(path)))
            }
        }
    }

    private fun relativizePath(raw: String, projectRoot: Path): String {
        val path = Path.of(raw)
        val normalized = if (path.isAbsolute) path.normalize() else projectRoot.resolve(path).normalize()
        return if (normalized.root == projectRoot.root) {
            projectRoot.relativize(normalized).normalize().toString().replace('\\', '/')
        } else {
            normalized.toString().replace('\\', '/')
        }
    }

    private fun absolutizePath(raw: String, projectRoot: Path): String {
        val path = Path.of(raw)
        return if (path.isAbsolute) path.normalize().toString() else projectRoot.resolve(path).normalize().toString()
    }

    private fun relativizeFileFacts(facts: FileGraphFacts, projectRoot: Path): FileGraphFacts {
        val relFile = relativizePath(facts.file, projectRoot)
        val relDecls =
            facts.declarations.entries.associate { (key, decl) ->
                val relKey = key.copy(file = key.file?.let { relativizePath(it, projectRoot) })
                relKey to
                    decl.copy(
                        key = relKey,
                        at = decl.at.copy(file = relativizePath(decl.at.file, projectRoot)),
                        expr = relativizeExpr(decl.expr, projectRoot),
                    )
            }
        val relRoots =
            facts.roots.map { root ->
                root.copy(
                    rootSite = root.rootSite.copy(file = relativizePath(root.rootSite.file, projectRoot)),
                    unreadSite = root.unreadSite.copy(file = relativizePath(root.unreadSite.file, projectRoot)),
                    expr = relativizeExpr(root.expr, projectRoot),
                )
            }
        return FileGraphFacts(file = relFile, declarations = relDecls, roots = relRoots)
    }

    private fun relativizeExpr(expr: ModuleExpr, projectRoot: Path): ModuleExpr =
        when (expr) {
            is ModuleExpr.Nodes ->
                ModuleExpr.Nodes(
                    expr.fragment.copy(
                        provides =
                            expr.fragment.provides.mapValues { (_, s) -> s?.let { relativizeSite(it, projectRoot) } },
                        needs =
                            expr.fragment.needs.map {
                                it.copy(at = it.at?.let { s -> relativizeSite(s, projectRoot) })
                            },
                        shadows =
                            expr.fragment.shadows.map {
                                it.copy(
                                    shadowed = it.shadowed?.let { s -> relativizeSite(s, projectRoot) },
                                    wins = it.wins?.let { s -> relativizeSite(s, projectRoot) },
                                )
                            },
                    ),
                )

            is ModuleExpr.Ref ->
                expr.copy(
                    at = relativizeSite(expr.at, projectRoot),
                    file = expr.file?.let { relativizePath(it, projectRoot) },
                )

            is ModuleExpr.Plus ->
                ModuleExpr.Plus(relativizeExpr(expr.left, projectRoot), relativizeExpr(expr.right, projectRoot))

            is ModuleExpr.Overriding ->
                ModuleExpr.Overriding(relativizeExpr(expr.left, projectRoot), relativizeExpr(expr.right, projectRoot))

            is ModuleExpr.OverridingConfig ->
                ModuleExpr.OverridingConfig(
                    relativizeExpr(expr.left, projectRoot),
                    relativizeSite(expr.at, projectRoot),
                )

            is ModuleExpr.Choice -> ModuleExpr.Choice(expr.branches.map { relativizeExpr(it, projectRoot) })

            is ModuleExpr.BoundTo -> ModuleExpr.BoundTo(relativizeExpr(expr.left, projectRoot), expr.key)

            is ModuleExpr.Unread -> expr.copy(at = relativizeSite(expr.at, projectRoot))
        }

    private fun relativizeSite(site: FactSite, projectRoot: Path): FactSite =
        site.copy(file = relativizePath(site.file, projectRoot))

    /** Match `kotlinc` 2.5.0: suppress a WARNING on the exact same source coordinate as an ERROR. */
    private fun filterSuppressedWarnings(findings: List<GraphFinding>): List<GraphFinding> {
        val errorSites = findings.filter { it.severity == FindingSeverity.ERROR }.map { it.at }.toSet()
        return findings.filterNot { it.severity == FindingSeverity.WARNING && it.at in errorSites }
    }
}
