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
 *
 * Merges with any existing valid staging snapshot for the same `attemptId` so multiple FIR rounds or checker instances
 * in one compilation never overwrite earlier files.
 */
internal class GraphFactsRecorder(private val config: GraphStoreConfig) : FirFileChecker(MppCheckerKind.Common) {
    private val store = GraphFactStore(config.directory)

    private fun resolveAttemptId(): String {
        if (config.attemptId != "@file") return config.attemptId
        val attemptFile = config.directory.resolve("attempt.id")
        return if (Files.exists(attemptFile)) Files.readString(attemptFile).trim() else "default"
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirFile) {
        val attemptId = resolveAttemptId()
        val facts = extractFileFacts(declaration)
        val lock = attemptLocks.computeIfAbsent(attemptId) { Any() }
        synchronized(lock) {
            val existing = readExisting(attemptId)
            val merged = existing + (facts.file to facts)
            store.stage(
                GraphSnapshot(
                    inputFingerprint = config.inputFingerprint,
                    sourceHashes = emptyMap(),
                    files = merged,
                ),
                attemptId = attemptId,
            )
        }
    }

    private fun readExisting(attemptId: String): Map<String, FileGraphFacts> {
        val file = store.stagingFileFor(attemptId)
        if (!Files.exists(file)) return emptyMap()
        val bytes =
            try {
                Files.readAllBytes(file)
            } catch (_: Exception) {
                return taint(attemptId)
            }
        return when (val decoded = decodeWithAttempt(bytes)) {
            is DecodeResult.Ok ->
                decoded.decoded
                    .takeIf {
                        it.attemptId == attemptId && it.snapshot.inputFingerprint == config.inputFingerprint
                    }
                    ?.snapshot
                    ?.files ?: taint(attemptId)

            is DecodeResult.Bad -> taint(attemptId)
        }
    }

    private fun taint(attemptId: String): Map<String, FileGraphFacts> {
        val staging = store.stagingFileFor(attemptId)
        val taintFile = staging.resolveSibling("${staging.fileName}.corrupt")
        Files.createDirectories(taintFile.parent)
        Files.writeString(taintFile, "corrupt")
        return emptyMap()
    }

    private companion object {
        val attemptLocks = ConcurrentHashMap<String, Any>()
    }
}
