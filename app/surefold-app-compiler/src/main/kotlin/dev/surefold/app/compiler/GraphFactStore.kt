package dev.surefold.app.compiler

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Result of loading committed graph facts for incremental validation (spec 0325). */
internal sealed interface LoadResult {
    data class Ready(val snapshot: GraphSnapshot) : LoadResult

    data class Fallback(val reason: String) : LoadResult
}

/** Source changes detected between a committed [GraphSnapshot] and current source content hashes. */
internal data class SourceDiff(
    val edited: Set<String>,
    val added: Set<String>,
    val deleted: Set<String>,
) {
    val allChanged: Set<String>
        get() = edited + added + deleted
}

/** Immutable snapshot of per-file graph facts keyed by [inputFingerprint] and per-file [sourceHashes] (spec 0325). */
internal data class GraphSnapshot(
    val inputFingerprint: String,
    val sourceHashes: Map<String, String>,
    val files: Map<String, FileGraphFacts>,
    val deferredRoots: Set<String> = emptySet(),
) {
    /** Compare committed hashes against [currentHashes] to detect edits, additions, deletions, and renames. */
    fun diffSources(currentHashes: Map<String, String>): SourceDiff {
        val edited = currentHashes.keys.filter { it in sourceHashes && sourceHashes[it] != currentHashes[it] }.toSet()
        val added = currentHashes.keys - sourceHashes.keys
        val deleted = sourceHashes.keys - currentHashes.keys
        return SourceDiff(edited = edited, added = added, deleted = deleted)
    }

    /** Overlay [stagedFiles] onto committed facts and drop [deletedFiles]. */
    fun merge(stagedFiles: Map<String, FileGraphFacts>, deletedFiles: Set<String>): Map<String, FileGraphFacts> =
        (files - deletedFiles) + stagedFiles

    /**
     * Reverse-edge closure from [changedFiles] and [changedTypes] (changed constructors/signatures) across both
     * [previous] and current facts to every surviving transitively affected [AppRoot].
     */
    fun affectedRoots(
        changedFiles: Set<String>,
        changedTypes: Set<String> = emptySet(),
        previous: GraphSnapshot? = null,
    ): List<AppRoot> {
        val index = buildReverseIndex(previous)
        val affectedDecls = seedAffectedDecls(changedFiles, changedTypes, index.declsByType, previous)
        expandReverse(affectedDecls, index.reverseDecls)

        // Use old edges for selection only; always return the current AppRoot objects from this snapshot.
        val currentRootsByName = files.values.flatMap { it.roots }.associateBy { it.name }
        val selectedNames = linkedSetOf<String>()
        changedFiles.forEach { file -> files[file]?.roots?.forEach { selectedNames += it.name } }
        changedTypes.forEach { type -> index.rootsByType[type]?.let(selectedNames::addAll) }
        affectedDecls.forEach { key -> index.rootsByDecl[key]?.let(selectedNames::addAll) }
        return selectedNames.mapNotNull { currentRootsByName[it] }.sortedBy { it.name }
    }

    private fun buildReverseIndex(previous: GraphSnapshot?): ReverseIndex {
        val reverseDecls = mutableMapOf<DeclKey, MutableSet<DeclKey>>()
        val rootsByDecl = mutableMapOf<DeclKey, MutableSet<String>>()
        val declsByType = mutableMapOf<String, MutableSet<DeclKey>>()
        val rootsByType = mutableMapOf<String, MutableSet<String>>()

        val allFacts = files.values + previous?.files?.values.orEmpty()
        for (facts in allFacts) {
            for ((key, decl) in facts.declarations) {
                refsOf(decl.expr).forEach { reverseDecls.getOrPut(it) { mutableSetOf() } += key }
                typesOf(decl.expr).forEach { declsByType.getOrPut(it) { mutableSetOf() } += key }
            }
            for (root in facts.roots) {
                refsOf(root.expr).forEach { rootsByDecl.getOrPut(it) { mutableSetOf() } += root.name }
                typesOf(root.expr).forEach { rootsByType.getOrPut(it) { mutableSetOf() } += root.name }
                root.rootKey?.let { rootsByType.getOrPut(it) { mutableSetOf() } += root.name }
            }
        }
        return ReverseIndex(reverseDecls, rootsByDecl, declsByType, rootsByType)
    }

    private class ReverseIndex(
        val reverseDecls: Map<DeclKey, Set<DeclKey>>,
        val rootsByDecl: Map<DeclKey, Set<String>>,
        val declsByType: Map<String, Set<DeclKey>>,
        val rootsByType: Map<String, Set<String>>,
    )

    private fun seedAffectedDecls(
        changedFiles: Set<String>,
        changedTypes: Set<String>,
        declsByType: Map<String, Set<DeclKey>>,
        previous: GraphSnapshot?,
    ): MutableSet<DeclKey> {
        val seeded = mutableSetOf<DeclKey>()
        changedFiles.forEach { file ->
            files[file]?.declarations?.keys?.let(seeded::addAll)
            previous?.files?.get(file)?.declarations?.keys?.let(seeded::addAll)
        }
        changedTypes.forEach { type -> declsByType[type]?.let(seeded::addAll) }
        return seeded
    }
}

/**
 * Staging and committed fact store backed by per-attempt `staging-<id>.bin` and `committed.bin` (spec 0325).
 *
 * Only a passing `compileKotlin` calls [commit] for its own [attemptId] and [expectedFingerprint]; missing, corrupt,
 * stale, replaced, or mismatched staging is rejected and never overwrites `committed.bin`.
 */
internal class GraphFactStore(private val directory: Path) {
    private val committedDir: Path = directory.resolve("committed")
    private val committedFile: Path = committedDir.resolve("committed.bin")

    fun stagingFileFor(attemptId: String): Path =
        directory.resolve("staging-${sha256Hex(attemptId).take(ATTEMPT_HASH_LENGTH)}.bin")

    fun loadCommitted(expectedFingerprint: String, restoredFromCache: Boolean = false): LoadResult {
        if (restoredFromCache) return LoadResult.Fallback("cache restore requires fresh graph analysis")
        if (!Files.exists(committedFile)) return LoadResult.Fallback("missing committed state")
        val bytes =
            try {
                Files.readAllBytes(committedFile)
            } catch (_: Exception) {
                return LoadResult.Fallback("corrupt committed state: unable to read file")
            }
        return when (val decoded = decodeSnapshot(bytes)) {
            is LoadResult.Fallback -> decoded

            is LoadResult.Ready ->
                if (decoded.snapshot.inputFingerprint != expectedFingerprint) {
                    LoadResult.Fallback("input fingerprint changed")
                } else {
                    decoded
                }
        }
    }

    fun stage(snapshot: GraphSnapshot, attemptId: String) {
        Files.createDirectories(directory)
        val stagingFile = stagingFileFor(attemptId)
        val tmp = directory.resolve("${stagingFile.fileName}.tmp")
        Files.write(tmp, encodeSnapshot(snapshot, attemptId = attemptId))
        moveReplacing(tmp, stagingFile)
    }

    fun commit(attemptId: String, expectedFingerprint: String): Boolean {
        val stagingFile = stagingFileFor(attemptId)
        if (!Files.exists(stagingFile)) return false
        val bytes =
            try {
                Files.readAllBytes(stagingFile)
            } catch (_: Exception) {
                abortStaging(attemptId)
                return false
            }
        val decoded = decodeWithAttempt(bytes)
        if (
            decoded !is DecodeResult.Ok ||
                decoded.decoded.attemptId != attemptId ||
                decoded.decoded.snapshot.inputFingerprint != expectedFingerprint
        ) {
            abortStaging(attemptId)
            return false
        }
        // Write deterministic committed bytes without attemptId or deferredRoots (both live in staging only).
        Files.createDirectories(committedDir)
        val committedTmp = committedDir.resolve("committed.bin.tmp")
        Files.write(
            committedTmp,
            encodeSnapshot(decoded.decoded.snapshot.copy(deferredRoots = emptySet()), attemptId = null),
        )
        moveReplacing(committedTmp, committedFile)
        Files.deleteIfExists(stagingFile)
        Files.deleteIfExists(directory.resolve("${stagingFile.fileName}.tmp"))
        return true
    }

    fun abortStaging(attemptId: String) {
        val stagingFile = stagingFileFor(attemptId)
        Files.deleteIfExists(stagingFile)
        Files.deleteIfExists(directory.resolve("${stagingFile.fileName}.tmp"))
    }
}

private const val ATTEMPT_HASH_LENGTH = 16

private fun moveReplacing(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun expandReverse(affected: MutableSet<DeclKey>, reverseEdges: Map<DeclKey, Set<DeclKey>>) {
    val frontier = ArrayDeque(affected)
    while (frontier.isNotEmpty()) {
        val current = frontier.removeFirst()
        for (dependent in reverseEdges[current].orEmpty()) {
            if (affected.add(dependent)) frontier.addLast(dependent)
        }
    }
}

private fun refsOf(expr: ModuleExpr): Set<DeclKey> =
    when (expr) {
        is ModuleExpr.Ref -> setOf(expr.key)
        is ModuleExpr.Plus -> refsOf(expr.left) + refsOf(expr.right)
        is ModuleExpr.Overriding -> refsOf(expr.left) + refsOf(expr.right)
        is ModuleExpr.OverridingConfig -> refsOf(expr.left)
        is ModuleExpr.Choice -> expr.branches.flatMapTo(mutableSetOf(), ::refsOf)
        is ModuleExpr.BoundTo -> refsOf(expr.left)
        is ModuleExpr.Nodes,
        is ModuleExpr.Unread -> emptySet()
    }

private fun typesOf(expr: ModuleExpr): Set<String> =
    when (expr) {
        is ModuleExpr.Nodes -> expr.fragment.provides.keys + expr.fragment.needs.map { it.key }
        is ModuleExpr.Plus -> typesOf(expr.left) + typesOf(expr.right)
        is ModuleExpr.Overriding -> typesOf(expr.left) + typesOf(expr.right)
        is ModuleExpr.OverridingConfig -> typesOf(expr.left)
        is ModuleExpr.Choice -> expr.branches.flatMapTo(mutableSetOf(), ::typesOf)
        is ModuleExpr.BoundTo -> typesOf(expr.left) + expr.key
        is ModuleExpr.Ref,
        is ModuleExpr.Unread -> emptySet()
    }
