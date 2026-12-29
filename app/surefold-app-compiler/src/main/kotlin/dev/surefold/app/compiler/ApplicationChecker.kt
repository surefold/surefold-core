package dev.surefold.app.compiler

import org.jetbrains.kotlin.KtLightSourceElement
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.LightTreePositioningStrategies
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirClassChecker
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** The class every application extends, which is how one is recognised without an annotation. */
private val surefoldApp = ClassId(FqName("dev.surefold.app"), Name.identifier("SurefoldApp"))

private val module = Name.identifier("module")

/**
 * Every `SurefoldApp` in what is being compiled, and what its `module` was written as.
 *
 * A graph this cannot read is left alone rather than guessed at, so an application assembled in a way the reader does
 * not know is silent here and still checked by `surefoldWiring`, which runs it.
 */
internal class ApplicationChecker(
    private val verbose: Boolean,
    private val graphStore: GraphStoreConfig? = null,
) : FirClassChecker(MppCheckerKind.Common) {

    @OptIn(SymbolInternals::class)
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirClass) {
        if (!declaration.isApplication()) return

        // Nothing is read in a compiler this was not built for. What it would find there is not
        // wrong so much as unknown, and an unknown answer reported as an error is the one outcome
        // this checker must never have.
        if (!builtForThisCompiler()) {
            reporter.reportOn(declaration.source, SurefoldDiagnostics.SUREFOLD_APP_UNREAD, versionMismatch(), context)
            return
        }

        val gave = Gave()
        val graph = declaration.graph(gave)
        val sitesByOffset = mutableMapOf<Int, KtSourceElement>()
        val file = context.containingFileSymbol?.fir
        val rootSite = siteOfIn(declaration.source, file, sitesByOffset) ?: FactSite(filePath(file) ?: "unknown")
        val unreadSite = declarationNameSite(declaration, file) ?: rootSite
        // When a cross-file symbol lives in committed.bin, defer validation to GraphGateMain.doLast so there is ONE
        // authoritative result against the complete merged snapshot (no premature stale errors or duplicate reports).
        if (graph == null && canDeferToCommittedStore(declaration, file, gave.at)) return
        val fragment = graph?.toFragment { siteOfIn(it, file, sitesByOffset) }
        val findings = validateGraph(declaration.rootKey(), rootSite, fragment, gave.at, unreadSite)
        reportFindings(findings, sitesByOffset, declaration.source)

        if (verbose) {
            val unreached = graph?.unreachedFrom(declaration).orEmpty()
            val read = declaration.read(graph, gave, unreached)
            reporter.reportOn(declaration.source, SurefoldDiagnostics.SUREFOLD_APP_FOUND, read, context)
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun reportFindings(
        findings: List<GraphFinding>,
        sitesByOffset: Map<Int, KtSourceElement>,
        fallback: KtSourceElement?,
    ) {
        findings.forEach { finding ->
            val at = finding.at.startOffset?.let { sitesByOffset[it] } ?: fallback
            reporter.reportOn(at, finding.kind.diagnostic(), finding.detail, context)
        }
    }

    private fun canDeferToCommittedStore(
        declaration: FirClass,
        file: FirFile?,
        reason: String?,
    ): Boolean {
        val config = graphStore ?: return false
        if (file == null || reason?.contains("has no source here") != true) return false
        val loaded = GraphFactStore(config.directory).loadCommitted(config.inputFingerprint)
        if (loaded !is LoadResult.Ready) return false
        val fileFacts = extractFileFacts(file)
        val rootName = declaration.symbol.classId.asFqNameString()
        val appRoot = fileFacts.roots.firstOrNull { it.name == rootName } ?: return false
        val declarations = buildMap {
            loaded.snapshot.files.values.forEach { putAll(it.declarations) }
            putAll(fileFacts.declarations)
        }
        val missingId = reason.substringBefore(", which has no source here").trim()
        val missingKnown = declarations.keys.any { it.callableId == missingId }
        if (!missingKnown && resolveExpr(appRoot.expr, declarations, fileFacts.file).unread != null) return false
        // Record this exact deferral so GraphGateMain authoritatively validates this root without guessing.
        recordDeferredRoot(config, rootName)
        return true
    }

    private fun recordDeferredRoot(config: GraphStoreConfig, rootName: String) {
        val attemptId =
            if (config.attemptId != "@file") {
                config.attemptId
            } else {
                val attemptFile = config.directory.resolve("attempt.id")
                if (java.nio.file.Files.exists(attemptFile)) {
                    java.nio.file.Files.readString(attemptFile).trim()
                } else {
                    "default"
                }
            }
        val staging = GraphFactStore(config.directory).stagingFileFor(attemptId)
        val deferredFile = staging.resolveSibling("${staging.fileName}.deferred")
        java.nio.file.Files.createDirectories(deferredFile.parent)
        synchronized(DEFERRED_LOCK) {
            val existing =
                if (java.nio.file.Files.exists(deferredFile)) {
                    java.nio.file.Files.readAllLines(deferredFile).filter { it.isNotBlank() }.toMutableSet()
                } else {
                    mutableSetOf()
                }
            if (existing.add(rootName)) {
                java.nio.file.Files.writeString(deferredFile, existing.sorted().joinToString("\n"))
            }
        }
    }

    private companion object {
        val DEFERRED_LOCK = Any()
    }

    private fun FindingKind.diagnostic() =
        when (this) {
            FindingKind.UNREAD -> SurefoldDiagnostics.SUREFOLD_APP_UNREAD
            FindingKind.MISSING -> SurefoldDiagnostics.SUREFOLD_APP_MISSING
            FindingKind.DUPLICATE -> SurefoldDiagnostics.SUREFOLD_APP_DUPLICATE
            FindingKind.CYCLE -> SurefoldDiagnostics.SUREFOLD_APP_CYCLE
            FindingKind.UNREACHABLE -> SurefoldDiagnostics.SUREFOLD_APP_UNREACHABLE
        }

    /** What the root reaches nothing of, or nothing at all where the root is not a key this builds. */
    private fun Graph.unreachedFrom(declaration: FirClass): List<String> =
        declaration.rootKey()?.takeIf { it in provides }?.let { unreached(it) }.orEmpty()

    private fun FirClass.read(graph: Graph?, gave: Gave, unreached: List<String>): String =
        when (graph) {
            null -> "${name()} was not read: gave up at ${gave.at}"

            else ->
                "${name()} provides ${graph.provides.keys.map(::labelOf).sorted()}" +
                    ", and is short of ${graph.missing().map { labelOf(it.key) }.distinct().sorted()}" +
                    read(unreached)
        }

    /** Silent where everything is reached, so a working graph's line stays the one it was. */
    private fun read(unreached: List<String>): String =
        if (unreached.isEmpty()) "" else ", and nothing reaches ${unreached.map(::labelOf)}"

    private fun FirClass.isApplication(): Boolean = superTypeRefs.any { it.coneType.classId == surefoldApp }

    @OptIn(DirectDeclarationsAccess::class, SymbolInternals::class)
    context(context: CheckerContext)
    private fun FirClass.graph(gave: Gave): Graph? =
        declarations
            .filterIsInstance<FirProperty>()
            .firstOrNull { it.name == module }
            ?.initializer
            ?.let { read(it, gave, Here.of(context.session, context.containingFileSymbol?.fir)) }

    private fun FirClass.name(): String = symbol.classId.asFqNameString()
}

/**
 * The root, read off the type argument the subclass wrote.
 *
 * The same place `SurefoldApp.root` reads it from — a type argument on a subclass declaration is kept, where one at a
 * use site is erased.
 */
internal fun FirClass.rootKey(): String? =
    superTypeRefs
        .firstOrNull { it.coneType.classId == surefoldApp }
        ?.coneType
        ?.typeArguments
        ?.firstOrNull()
        ?.let { (it as? ConeKotlinTypeProjection)?.type }
        ?.let(::keyOf)

/** The full file path reported by the compiler, falling back to file name when no path is attached. */
internal fun filePath(file: FirFile?): String? = file?.sourceFile?.path ?: file?.sourceFile?.name

/**
 * Maps a [KtSourceElement] in [file] to a [FactSite] preserving full path, 1-based line and column, and raw
 * [KtSourceElement.startOffset] for in-compiler diagnostic reporting.
 */
internal fun siteOfIn(
    source: KtSourceElement?,
    file: FirFile?,
    sitesByOffset: MutableMap<Int, KtSourceElement>,
): FactSite? {
    if (source == null) return null
    val offset = source.startOffset
    sitesByOffset.putIfAbsent(offset, source)
    val path = filePath(file) ?: return FactSite("unknown", startOffset = offset)
    val lineAndColumn = file?.sourceFileLinesMapping?.getLineAndColumnByOffset(offset)
    val line = lineAndColumn?.first?.plus(1)
    val column = lineAndColumn?.second?.plus(1)
    return FactSite(file = path, line = line, column = column, startOffset = offset)
}

/**
 * Matches [SourceElementPositioningStrategies.DECLARATION_NAME] on a [FirClass] declaration using Kotlin's own
 * [LightTreePositioningStrategies.DECLARATION_NAME] so `UNREAD` findings carry the exact same `file:line:column` as
 * `kotlinc` without brittle source-text scanning.
 */
internal fun declarationNameSite(declaration: FirClass, file: FirFile?): FactSite? {
    val source = declaration.source ?: return null
    val path = filePath(file) ?: return null
    val offset =
        if (source is KtLightSourceElement) {
            LightTreePositioningStrategies.DECLARATION_NAME.mark(
                    source.lighterASTNode,
                    source.startOffset,
                    source.endOffset,
                    source.treeStructure,
                )
                .firstOrNull()
                ?.startOffset ?: source.startOffset
        } else {
            source.startOffset
        }
    val lineAndColumn = file?.sourceFileLinesMapping?.getLineAndColumnByOffset(offset)
    return FactSite(
        file = path,
        line = lineAndColumn?.first?.plus(1),
        column = lineAndColumn?.second?.plus(1),
        startOffset = offset,
    )
}
