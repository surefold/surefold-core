package dev.surefold.app.compiler

import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirClassChecker
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirClass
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
internal class ApplicationChecker(private val verbose: Boolean) : FirClassChecker(MppCheckerKind.Common) {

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
        val rootSite = siteOf(declaration.source, sitesByOffset) ?: FactSite(fileName() ?: "unknown")
        val fragment = graph?.toFragment { siteOf(it, sitesByOffset) }
        val findings = validateGraph(declaration.root(), rootSite, fragment, gave.at)

        findings.forEach { finding ->
            val at = finding.at.startOffset?.let { sitesByOffset[it] } ?: declaration.source
            reporter.reportOn(at, finding.kind.diagnostic(), finding.message, context)
        }

        if (verbose) {
            val unreached = graph?.unreachedFrom(declaration).orEmpty()
            val read = declaration.read(graph, gave, unreached)
            reporter.reportOn(declaration.source, SurefoldDiagnostics.SUREFOLD_APP_FOUND, read, context)
        }
    }

    private fun FindingKind.diagnostic() =
        when (this) {
            FindingKind.UNREAD -> SurefoldDiagnostics.SUREFOLD_APP_UNREAD
            FindingKind.MISSING -> SurefoldDiagnostics.SUREFOLD_APP_MISSING
            FindingKind.DUPLICATE -> SurefoldDiagnostics.SUREFOLD_APP_DUPLICATE
            FindingKind.CYCLE -> SurefoldDiagnostics.SUREFOLD_APP_CYCLE
            FindingKind.UNREACHABLE -> SurefoldDiagnostics.SUREFOLD_APP_UNREACHABLE
        }

    @OptIn(SymbolInternals::class)
    context(context: CheckerContext)
    private fun fileName(): String? = context.containingFileSymbol?.fir?.sourceFile?.name?.substringAfterLast('/')

    @OptIn(SymbolInternals::class)
    context(context: CheckerContext)
    private fun siteOf(source: KtSourceElement?, sitesByOffset: MutableMap<Int, KtSourceElement>): FactSite? {
        if (source == null) return null
        val offset = source.startOffset
        sitesByOffset.putIfAbsent(offset, source)
        val file = context.containingFileSymbol?.fir
        val name = file?.sourceFile?.name?.substringAfterLast('/') ?: return FactSite("unknown", startOffset = offset)
        val line = file.sourceFileLinesMapping?.getLineByOffset(offset)?.plus(1)
        return FactSite(file = name, line = line, startOffset = offset)
    }

    /**
     * What the root reaches nothing of, or nothing at all where the root is not a key this builds.
     *
     * A root the graph does not provide would leave every node unreached, which is the one wrong answer this must never
     * give: `surefoldWiring` fails that build on the root itself.
     */
    private fun Graph.unreachedFrom(declaration: FirClass): List<String> =
        declaration.root()?.takeIf { it in provides }?.let { unreached(it) }.orEmpty()

    /**
     * The root, read off the type argument the subclass wrote.
     *
     * The same place `SurefoldApp.root` reads it from — a type argument on a subclass declaration is kept, where one at
     * a use site is erased.
     */
    private fun FirClass.root(): String? =
        superTypeRefs
            .firstOrNull { it.coneType.classId == surefoldApp }
            ?.coneType
            ?.typeArguments
            ?.firstOrNull()
            ?.let { (it as? ConeKotlinTypeProjection)?.type }
            ?.let(::keyOf)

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
