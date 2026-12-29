package dev.surefold.app.compiler

import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirClassChecker
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.text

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
        val fragment = graph?.toFragment { siteOfIn(it, file, sitesByOffset) }
        val findings = validateGraph(declaration.rootKey(), rootSite, fragment, gave.at, unreadSite)

        findings.forEach { finding ->
            val at = finding.at.startOffset?.let { sitesByOffset[it] } ?: declaration.source
            reporter.reportOn(at, finding.kind.diagnostic(), finding.detail, context)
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
 * Matches [SourceElementPositioningStrategies.DECLARATION_NAME] on a [FirClass] declaration so `UNREAD` findings carry
 * the same `file:line:column` as `kotlinc`'s rendered diagnostic.
 */
internal fun declarationNameSite(declaration: FirClass, file: FirFile?): FactSite? {
    val source = declaration.source ?: return null
    val path = filePath(file) ?: return null
    if (declaration !is FirRegularClass) return null
    val relative = declarationNameOffset(source.text.toString()) ?: return null
    val offset = source.startOffset + relative
    val lineAndColumn = file?.sourceFileLinesMapping?.getLineAndColumnByOffset(offset)
    val line = lineAndColumn?.first?.plus(1)
    val column = lineAndColumn?.second?.plus(1)
    return FactSite(file = path, line = line, column = column, startOffset = offset)
}

private fun declarationNameOffset(text: String): Int? {
    val keyword = Regex("""\b(class|object|interface)\b""")
    var index = 0
    while (index < text.length) {
        val skipped = skipNonCode(text, index)
        if (skipped != null) {
            if (skipped < 0) return null
            index = skipped
            continue
        }
        val match = keyword.matchAt(text, index)
        if (match != null) return match.range.first
        index++
    }
    return null
}

private const val TRIPLE_QUOTE = "\"\"\""

/**
 * Skip comments, string literals (raw and escaped), and char literals. Returns null if [index] starts code, -1 if a
 * literal/comment is unterminated, else the next index past it.
 */
private fun skipNonCode(text: String, index: Int): Int? =
    when {
        text.startsWith("/*", index) -> text.indexOf("*/", index + 2).let { if (it >= 0) it + 2 else -1 }

        text.startsWith("//", index) -> text.indexOf('\n', index + 2).let { if (it >= 0) it + 1 else -1 }

        text.startsWith(TRIPLE_QUOTE, index) ->
            text.indexOf(TRIPLE_QUOTE, index + TRIPLE_QUOTE.length).let {
                if (it >= 0) it + TRIPLE_QUOTE.length else -1
            }

        text[index] == '"' -> skipQuoted(text, index, '"')

        text[index] == '\'' -> skipQuoted(text, index, '\'')

        text[index] == '@' -> skipAnnotation(text, index)

        else -> null
    }

/** Skip an annotation token including its balanced parenthesised argument list (e.g. `@Tag(Foo::class)`). */
private fun skipAnnotation(text: String, start: Int): Int {
    var index = start + 1
    while (index < text.length && (text[index].isLetterOrDigit() || text[index] in "._:")) index++
    return if (index < text.length && text[index] == '(') skipParens(text, index) else index
}

private fun skipParens(text: String, openIndex: Int): Int {
    var index = openIndex + 1
    var depth = 1
    while (index < text.length && depth > 0) {
        val ch = text[index]
        val next =
            when {
                ch == '(' || ch == ')' -> {
                    depth += if (ch == '(') 1 else -1
                    index + 1
                }

                else -> skipNonCode(text, index) ?: (index + 1)
            }
        if (next < 0) return -1
        index = next
    }
    return if (depth == 0) index else -1
}

private fun skipQuoted(text: String, start: Int, quote: Char): Int {
    var index = start + 1
    while (index < text.length) {
        when (text[index]) {
            '\\' -> index += 2
            quote -> return index + 1
            else -> index++
        }
    }
    return -1
}
