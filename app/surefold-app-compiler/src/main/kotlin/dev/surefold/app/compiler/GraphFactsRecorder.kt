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
 * Records per-file [FileGraphFacts] and deferred root names into the current attempt's integrity-protected staging
 * snapshot without crossing file boundaries or touching `committed.bin` (spec 0325).
 */
internal class GraphFactsRecorder(private val config: GraphStoreConfig) : FirFileChecker(MppCheckerKind.Common) {

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirFile) {
        val facts = extractFileFacts(declaration)
        updateAttemptStage(config) { existing ->
            existing.copy(files = existing.files + (facts.file to facts))
        }
    }

    internal companion object {
        private val attemptLocks = ConcurrentHashMap<String, Any>()

        fun resolveAttemptId(config: GraphStoreConfig): String {
            if (config.attemptId != "@file") return config.attemptId
            val attemptFile = config.directory.resolve("attempt.id")
            return if (Files.exists(attemptFile)) Files.readString(attemptFile).trim() else "default"
        }

        fun recordDeferred(config: GraphStoreConfig, rootName: String) {
            updateAttemptStage(config) { existing ->
                existing.copy(deferredRoots = existing.deferredRoots + rootName)
            }
        }

        private fun updateAttemptStage(
            config: GraphStoreConfig,
            transform: (GraphSnapshot) -> GraphSnapshot,
        ) {
            val store = GraphFactStore(config.directory)
            val attemptId = resolveAttemptId(config)
            val lock = attemptLocks.computeIfAbsent(attemptId) { Any() }
            synchronized(lock) {
                val existing = readExisting(store, attemptId, config.inputFingerprint)
                store.stage(transform(existing), attemptId = attemptId)
            }
        }

        private fun readExisting(
            store: GraphFactStore,
            attemptId: String,
            expectedFingerprint: String,
        ): GraphSnapshot {
            val empty = GraphSnapshot(expectedFingerprint, emptyMap(), emptyMap(), emptySet())
            val file = store.stagingFileFor(attemptId)
            if (!Files.exists(file)) return empty
            val bytes =
                try {
                    Files.readAllBytes(file)
                } catch (_: Exception) {
                    taint(store, attemptId)
                    return empty
                }
            return when (val decoded = decodeWithAttempt(bytes)) {
                is DecodeResult.Ok ->
                    decoded.decoded
                        .takeIf {
                            it.attemptId == attemptId && it.snapshot.inputFingerprint == expectedFingerprint
                        }
                        ?.snapshot
                        ?: run {
                            taint(store, attemptId)
                            empty
                        }

                is DecodeResult.Bad -> {
                    taint(store, attemptId)
                    empty
                }
            }
        }

        private fun taint(store: GraphFactStore, attemptId: String) {
            val staging = store.stagingFileFor(attemptId)
            val taintFile = staging.resolveSibling("${staging.fileName}.corrupt")
            Files.createDirectories(taintFile.parent)
            Files.writeString(taintFile, "corrupt")
        }
    }
}
