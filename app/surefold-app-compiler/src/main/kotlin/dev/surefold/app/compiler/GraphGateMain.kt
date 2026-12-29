package dev.surefold.app.compiler

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.declarations.FirFile

/** Configuration passed from Gradle via public `SubpluginOption`s (spec 0325). */
internal data class GraphStoreConfig(
    val directory: Path,
    val attemptId: String,
    val inputFingerprint: String,
)

/**
 * Records per-file [FileGraphFacts] during normal Kotlin FIR analysis into the current attempt's staging file without
 * crossing file boundaries or touching `committed.bin` (spec 0325).
 */
internal class GraphFactsRecorder(private val config: GraphStoreConfig) : FirFileChecker(MppCheckerKind.Common) {
    private val store = GraphFactStore(config.directory)
    private val collected = ConcurrentHashMap<String, FileGraphFacts>()
    private val writeLock = Any()

    private fun resolveAttemptId(): String {
        if (config.attemptId != "@file") return config.attemptId
        val attemptFile = config.directory.resolve("attempt.id")
        return if (Files.exists(attemptFile)) Files.readString(attemptFile).trim() else "default"
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirFile) {
        val attemptId = resolveAttemptId()
        val facts = extractFileFacts(declaration)
        collected[facts.file] = facts
        synchronized(writeLock) {
            store.stage(
                GraphSnapshot(
                    inputFingerprint = config.inputFingerprint,
                    sourceHashes = emptyMap(),
                    files = collected.toMap(),
                ),
                attemptId = attemptId,
            )
        }
    }
}

/**
 * Completion gate invoked by `SurefoldCheckerPlugin` after `compileKotlin` succeeds (spec 0325).
 *
 * Uses the exact same [GraphFactStore], [resolveExpr], and [validateGraph] implementation as the compiler plugin.
 * Invoked reflectively over the resolved compiler-plugin classpath so `surefold-app-gradle` never duplicates validation
 * logic and `surefold-app-compiler` never depends on `gradleApi()`.
 */
object GraphGateMain {
    /**
     * Validate every affected **unchanged** application root against merged committed + staged facts.
     *
     * Returns a non-empty list of formatted diagnostic lines when the task must fail; returns an empty list on pass
     * (after atomically committing the updated snapshot).
     */
    @JvmStatic
    fun runGate(
        storeDir: String,
        attemptId: String,
        inputFingerprint: String,
        currentSourcePaths: Array<String>,
        allWarningsAsErrors: Boolean,
        restoredFromCache: Boolean,
    ): Array<String> {
        val store = GraphFactStore(Path.of(storeDir))
        val currentHashes = computeHashes(currentSourcePaths)
        val stagedSnapshot = readValidStaging(store, attemptId, inputFingerprint)
        val stagedFiles = stagedSnapshot?.files.orEmpty()
        val committed =
            when (val loaded = store.loadCommitted(inputFingerprint, restoredFromCache = restoredFromCache)) {
                is LoadResult.Ready -> loaded.snapshot
                is LoadResult.Fallback -> null
            }

        if (committed == null) {
            // Fresh / fallback build: kotlinc already compiled and checked every file. Seed committed state.
            val seed = GraphSnapshot(inputFingerprint, currentHashes, stagedFiles)
            store.stage(seed, attemptId = attemptId)
            store.commit(attemptId = attemptId, expectedFingerprint = inputFingerprint)
            return emptyArray()
        }

        val diff = committed.diffSources(currentHashes)
        val mergedFiles = committed.merge(stagedFiles = stagedFiles, deletedFiles = diff.deleted)
        val mergedSnapshot = GraphSnapshot(inputFingerprint, currentHashes, mergedFiles)
        val affected = mergedSnapshot.affectedRoots(changedFiles = diff.allChanged, previous = committed)
        val declarations = buildMap { mergedFiles.values.forEach { putAll(it.declarations) } }

        val (diagnostics, shouldFail) =
            collectDiagnostics(affected, stagedFiles.keys, declarations, allWarningsAsErrors)

        if (shouldFail) {
            store.abortStaging(attemptId)
            return diagnostics.toTypedArray()
        }

        store.stage(mergedSnapshot, attemptId = attemptId)
        store.commit(attemptId = attemptId, expectedFingerprint = inputFingerprint)
        return diagnostics.toTypedArray()
    }

    private fun collectDiagnostics(
        affected: List<AppRoot>,
        recompiledFiles: Set<String>,
        declarations: Map<DeclKey, ModuleDecl>,
        allWarningsAsErrors: Boolean,
    ): Pair<List<String>, Boolean> {
        val diagnostics = mutableListOf<String>()
        var shouldFail = false
        for (root in affected) {
            // Recompiled roots were already checked and reported by kotlinc itself (no duplicate diagnostics).
            if (root.rootSite.file in recompiledFiles) continue
            val resolved = resolveExpr(root.expr, declarations, root.rootSite.file)
            val findings =
                validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
            for (finding in filterSuppressedWarnings(findings)) {
                val prefix = if (finding.severity == FindingSeverity.ERROR) "e:" else "w:"
                diagnostics +=
                    "$prefix file://${finding.at.file}:${finding.at.line ?: 1}:${finding.at.column ?: 1} ${finding.message}"
                if (finding.severity == FindingSeverity.ERROR || allWarningsAsErrors) shouldFail = true
            }
        }
        return diagnostics to shouldFail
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
