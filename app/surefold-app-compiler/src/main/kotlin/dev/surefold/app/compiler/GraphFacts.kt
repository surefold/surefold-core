package dev.surefold.app.compiler

/** Shared message prefix for every `surefold-app` diagnostic (spec 0325). */
internal const val SUREFOLD_APP_PREFIX = "surefold-app: "

/** Shared message prefix for unread application graphs (spec 0325). */
internal const val SUREFOLD_APP_UNREAD_PREFIX =
    "surefold-app: this graph was not read here, and is checked by surefoldWiring alone: "

/** The kind of finding reported for an application graph (spec 0325). */
internal enum class FindingKind {
    UNREAD,
    MISSING,
    DUPLICATE,
    CYCLE,
    UNREACHABLE,
}

/** Severity matching [SurefoldDiagnostics] for each [FindingKind]. */
internal enum class FindingSeverity {
    WARNING,
    ERROR,
}

/** Single shared severity table for both [validateGraph] and [SurefoldDiagnostics]. */
internal fun FindingKind.severity(): FindingSeverity =
    when (this) {
        FindingKind.MISSING,
        FindingKind.CYCLE -> FindingSeverity.ERROR

        FindingKind.UNREAD,
        FindingKind.DUPLICATE,
        FindingKind.UNREACHABLE -> FindingSeverity.WARNING
    }

/** Single shared renderer matching [SurefoldDiagnostics]'s rendered diagnostic text verbatim. */
internal fun renderedMessage(kind: FindingKind, detail: String): String =
    when (kind) {
        FindingKind.UNREAD -> "$SUREFOLD_APP_UNREAD_PREFIX$detail"
        else -> "$SUREFOLD_APP_PREFIX$detail"
    }

/**
 * A source coordinate within one file (1-based line and column when known).
 *
 * [startOffset] preserves exact mapping back to a `KtSourceElement` during in-compiler reporting while keeping graph
 * facts free of compiler-internal types so they can be merged across files.
 */
internal data class FactSite(
    val file: String,
    val line: Int? = null,
    val column: Int? = null,
    val startOffset: Int? = null,
) {
    /** Same `File.kt:line` rendering as `ApplicationChecker.shortly`. */
    fun shortly(): String = if (line != null) "${file.substringAfterLast('/')}:$line" else "another"
}

/** A key something needs, and where the recipe that needs it was written. */
internal data class FactNeed(val key: String, val by: String, val at: FactSite? = null)

/** A key two merged fragments both provided, and where each was written. */
internal data class FactShadow(val key: String, val shadowed: FactSite? = null, val wins: FactSite? = null)

/**
 * A finding produced by [validateGraph], independent of whether the graph came from direct FIR traversal or merged
 * per-file fragments.
 *
 * [detail] is the raw `{0}` argument handed to `reporter.reportOn`; [message] is the exact rendered text emitted by
 * `kotlinc` via [renderedMessage].
 */
internal data class GraphFinding(
    val kind: FindingKind,
    val severity: FindingSeverity,
    val detail: String,
    val message: String,
    val at: FactSite,
) {
    companion object {
        fun of(kind: FindingKind, detail: String, at: FactSite): GraphFinding =
            GraphFinding(
                kind = kind,
                severity = kind.severity(),
                detail = detail,
                message = renderedMessage(kind, detail),
                at = at,
            )
    }
}

/**
 * Serializable graph facts for one expression, declaration, or merged application.
 *
 * [alternatives] are keys merged across branches of a choice (`if` / `when`): a key is missing only when every branch
 * misses it, and a key provided by two branches is one recipe, not a collision.
 */
internal data class GraphFragment(
    val provides: Map<String, FactSite?> = emptyMap(),
    val needs: List<FactNeed> = emptyList(),
    val shadows: List<FactShadow> = emptyList(),
    val alternatives: Set<String> = emptySet(),
    val unread: String? = null,
) {
    operator fun plus(other: GraphFragment): GraphFragment =
        GraphFragment(
            provides = provides + other.provides,
            needs = needs + other.needs,
            shadows = shadows + other.shadows + collisions(other),
            alternatives = alternatives + other.alternatives,
            unread = unread ?: other.unread,
        )

    /** [plus] with this merge's own collisions forgiven, matching `Module.overriding`. */
    fun overriding(other: GraphFragment): GraphFragment =
        GraphFragment(
            provides = provides + other.provides,
            needs = needs + other.needs,
            shadows = shadows + other.shadows,
            alternatives = alternatives,
            unread = unread ?: other.unread,
        )

    /** One branch of a choice merged with another: shared keys are alternatives, not duplicates. */
    fun or(other: GraphFragment): GraphFragment =
        GraphFragment(
            provides = provides + other.provides,
            needs = needs + other.needs,
            shadows = shadows + other.shadows,
            alternatives = alternatives + other.alternatives + provides.keys.intersect(other.provides.keys),
            unread = unread ?: other.unread,
        )

    /** Anchor every site in this fragment onto a reference site in the root file. */
    fun anchor(at: FactSite?): GraphFragment =
        when (at) {
            null -> this

            else ->
                copy(
                    provides = provides.mapValues { at },
                    needs = needs.map { it.copy(at = at) },
                    shadows = shadows.map { it.copy(shadowed = at, wins = at) },
                )
        }

    /** What nothing in this fragment provides. */
    fun missing(): List<FactNeed> = needs.filterNot { it.key in provides || it.key in RUNTIME_PROVIDED }

    /** The nodes [root] does not reach, each the top of what it took with it. */
    fun unreached(root: String): List<String> {
        val edges = needs.groupBy({ it.by }, { it.key })
        val lost = provides.keys - reached(edges, setOf(root), setOf(root))
        return lost.filterNot { key -> lost.any { it != key && key in edges[it].orEmpty() } }.sorted()
    }

    /** One cycle among provided keys (skipping cycles through choice alternatives), or null if acyclic. */
    fun cycle(): List<String>? {
        val edges = needs.groupBy({ it.by }, { it.key })
        val stalled = stalled(provides.keys.associateWith { edges[it].orEmpty().toSet() - RUNTIME_PROVIDED })
        val ring = stalled?.let { walk(it, it.keys.sorted().first(), emptyList()) } ?: return null
        return if (ring.any { it in alternatives }) null else ring
    }

    private fun collisions(other: GraphFragment): List<FactShadow> =
        other.provides.keys.filter { it in provides }.map { FactShadow(it, provides[it], other.provides[it]) }
}

/**
 * The single shared validator for both direct FIR reads and merged per-file fragments.
 *
 * Returns findings in the same order, with the same severity, wording, and source anchor as fresh compilation.
 */
internal fun validateGraph(
    root: String?,
    rootSite: FactSite,
    fragment: GraphFragment?,
    unreadReason: String? = null,
    unreadSite: FactSite = rootSite,
): List<GraphFinding> {
    if (fragment == null || fragment.unread != null) {
        val why = fragment?.unread ?: unreadReason ?: "a shape it does not know"
        return listOf(GraphFinding.of(FindingKind.UNREAD, why, unreadSite))
    }

    val missing = fragment.missing()
    val findings = buildList {
        addAll(missingFindings(missing, rootSite))
        addAll(shadowFindings(fragment.shadows, rootSite))
        // Only where nothing is missing, as `validate` does it: a graph short of a key stalls for that reason.
        if (missing.isEmpty()) cycleFinding(fragment, rootSite)?.let(::add)
        addAll(unreachableFindings(fragment, root, rootSite))
    }
    return findings.distinct()
}

private fun missingFindings(missing: List<FactNeed>, rootSite: FactSite): List<GraphFinding> = missing.map { need ->
    val detail = "${labelOf(need.by)} needs ${labelOf(need.key)}, and nothing builds it"
    GraphFinding.of(FindingKind.MISSING, detail, need.at ?: rootSite)
}

private fun shadowFindings(shadows: List<FactShadow>, rootSite: FactSite): List<GraphFinding> = shadows.map { shadow ->
    val detail =
        "${labelOf(shadow.key)} is provided twice; this one wins over ${shadow.shadowed?.shortly() ?: "another"}"
    GraphFinding.of(FindingKind.DUPLICATE, detail, shadow.wins ?: rootSite)
}

private fun cycleFinding(fragment: GraphFragment, rootSite: FactSite): GraphFinding? =
    fragment.cycle()?.let { ring ->
        val detail = "cycle ${ring.joinToString(" -> ", transform = ::labelOf)}"
        GraphFinding.of(FindingKind.CYCLE, detail, fragment.provides[ring.first()] ?: rootSite)
    }

private fun unreachableFindings(fragment: GraphFragment, root: String?, rootSite: FactSite): List<GraphFinding> =
    // Only where the graph provides the root: an unmatched root would falsely report every node as unreached.
    root
        ?.takeIf { it in fragment.provides }
        ?.let { fragment.unreached(it) }
        .orEmpty()
        .map { key ->
            val detail = "nothing reaches ${labelOf(key)}, and it is built on every start"
            GraphFinding.of(FindingKind.UNREACHABLE, detail, fragment.provides[key] ?: rootSite)
        }

private tailrec fun stalled(remaining: Map<String, Set<String>>): Map<String, Set<String>>? {
    val ready = remaining.filterValues { it.isEmpty() }.keys
    return when {
        remaining.isEmpty() -> null
        ready.isEmpty() -> remaining
        else -> stalled((remaining - ready).mapValues { (_, needs) -> needs - ready })
    }
}

private tailrec fun walk(edges: Map<String, Set<String>>, at: String, seen: List<String>): List<String> =
    when (at) {
        in seen -> seen.dropWhile { it != at } + at
        else -> walk(edges, edges.getValue(at).sorted().first(), seen + at)
    }

private tailrec fun reached(edges: Map<String, List<String>>, found: Set<String>, frontier: Set<String>): Set<String> {
    val next = frontier.flatMap { edges[it].orEmpty() }.toSet() - found
    return if (next.isEmpty()) found else reached(edges, found + next, next)
}

/** What a started graph hands its nodes without any module providing it; `surefold-app` says the same. */
internal val RUNTIME_PROVIDED: Set<String> = setOf("dev.surefold.app.HealthRegistry")
