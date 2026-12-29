package dev.surefold.app.compiler

import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.lazyResolveToPhase
import org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * The first shape the reader did not know, kept so that `verbose` can say why it stayed quiet.
 *
 * A reader that gives up silently is one nobody can tell from a reader that found nothing wrong.
 */
internal class Gave {
    var at: String? = null

    fun <T> up(what: String): T? {
        if (at == null) at = what
        return null
    }
}

/**
 * The file being checked, and the last reference in it that a read passed through.
 *
 * A diagnostic is reported into one file, so a source element from another lands at that offset in this one — which is
 * how a fault in `Arrivals.kt` came out underlined in an import. A read that leaves the file keeps the reference that
 * took it there and anchors everything it finds on that.
 */
internal class Here(
    private val session: FirSession,
    private val path: String?,
    private val at: KtSourceElement? = null,
) {

    /** The last reference seen while still inside the file being checked. */
    fun at(source: KtSourceElement?): Here = if (at == null) Here(session, path, source) else this

    /** Reading on, still anchored where this file mentioned it unless the declaration is in it. */
    fun inside(symbol: FirCallableSymbol<*>): Here = if (pathOf(symbol) == path) Here(session, path) else this

    /** What was read beyond this file, reported where this file mentions it. */
    fun anchor(graph: Graph): Graph =
        when (at) {
            null -> graph

            else ->
                Graph(
                    graph.provides.mapValues { at },
                    graph.needs.map { Need(it.key, it.by, at) },
                    graph.shadows.map { Shadow(it.key, at, at) },
                    graph.alternatives,
                )
        }

    private fun pathOf(symbol: FirCallableSymbol<*>): String? =
        session.firProvider.getFirCallableContainerFile(symbol)?.sourceFile?.path

    internal companion object {
        fun of(session: FirSession, file: FirFile?): Here = Here(session, file?.sourceFile?.path)
    }
}

/** A key something needs, and where the recipe that needs it was written. */
internal class Need(val key: String, val by: String, val at: KtSourceElement?)

/** A key two merged graphs both provided, and where each was written. */
internal class Shadow(val key: String, val shadowed: KtSourceElement?, val wins: KtSourceElement?)

/**
 * What an expression builds: each key and the call that built it, and what those recipes ask for.
 *
 * [alternatives] are the keys a choice merged. Every branch of an `if` is read into one graph, because a key is missing
 * only where all of them miss it — but only one branch is ever assembled, so a key two branches provide is one recipe
 * and not a collision.
 */
internal class Graph(
    val provides: Map<String, KtSourceElement?>,
    val needs: List<Need>,
    val shadows: List<Shadow> = emptyList(),
    val alternatives: Set<String> = emptySet(),
) {

    // A key provided twice keeps the later site, which is the one `Module.plus` keeps the node of.
    operator fun plus(other: Graph): Graph =
        Graph(
            provides + other.provides,
            needs + other.needs,
            // Kept rather than discarded, as `Module.plus` keeps them: a merge cannot tell a deliberate
            // override from a typo, and only `overriding` knows which it was.
            shadows + other.shadows + collisions(other),
            alternatives + other.alternatives,
        )

    /** [plus] with this merge's own collisions forgiven, which is what `Module.shadowing` does. */
    fun overriding(other: Graph): Graph =
        Graph(provides + other.provides, needs + other.needs, shadows + other.shadows, alternatives)

    /** One branch of a choice merged with the others: the keys they share are the same recipe. */
    fun or(other: Graph): Graph =
        Graph(
            provides + other.provides,
            needs + other.needs,
            shadows + other.shadows,
            alternatives + other.alternatives + provides.keys.intersect(other.provides.keys),
        )

    private fun collisions(other: Graph): List<Shadow> =
        other.provides.keys.filter { it in provides }.map { Shadow(it, provides[it], other.provides[it]) }

    /** The keys this and [other] would collide on where one of them came out of a choice. */
    fun ambiguous(other: Graph): String? =
        provides.keys.intersect(other.provides.keys).firstOrNull { it in alternatives || it in other.alternatives }

    /** The same graph under one key instead of the one it had, which is what `boundTo` does. */
    fun keyedAs(key: String): Graph =
        Graph(
            mapOf(key to provides.values.singleOrNull()),
            needs.map { Need(it.key, key, it.at) },
            shadows,
            if (alternatives.isEmpty()) emptySet() else setOf(key),
        )

    /** Convert this FIR-backed graph into a serializable [GraphFragment] using [siteOf]. */
    fun toFragment(siteOf: (KtSourceElement?) -> FactSite?): GraphFragment =
        GraphFragment(
            provides = provides.mapValues { (_, site) -> siteOf(site) },
            needs = needs.map { FactNeed(it.key, it.by, siteOf(it.at)) },
            shadows = shadows.map { FactShadow(it.key, siteOf(it.shadowed), siteOf(it.wins)) },
            alternatives = alternatives,
        )

    /** What nothing here builds. A key is missing only where every branch of a choice misses it. */
    fun missing(): List<Need> = needs.filterNot { it.key in provides || it.key in RUNTIME_PROVIDED }

    /**
     * The nodes [root] does not reach, each the top of what it took with it.
     *
     * Delegates to [GraphFragment.unreached] so direct FIR reads and merged fragments share one implementation.
     */
    fun unreached(root: String): List<String> = toFragment { null }.unreached(root)

    /**
     * One ring among the keys this builds, or null where there is none to be sure of.
     *
     * Delegates to [GraphFragment.cycle] so direct FIR reads and merged fragments share one implementation.
     */
    fun cycle(): List<String>? = toFragment { null }.cycle()

    internal companion object {
        val nothing = Graph(emptyMap(), emptyList())
    }
}

/**
 * The graph an expression builds, or null where it cannot be read.
 *
 * Null is the whole design. A reader that guessed would put a red line under working code, and a reader that gives up
 * costs nothing, because `surefoldWiring` still runs the graph and fails the build. So every shape not listed here
 * abandons the application rather than assuming it provides nothing.
 */
internal fun read(
    expression: FirExpression,
    gave: Gave,
    here: Here,
    seen: Set<FirCallableSymbol<*>> = emptySet(),
): Graph? =
    when (expression) {
        is FirFunctionCall -> call(expression, gave, here, seen)

        is FirPropertyAccessExpression -> through(expression.symbol(), gave, here.at(expression.source), seen)

        // `if` is a `when` in FIR. A branch that cannot be read makes the choice unreadable, since
        // the key it would have provided is exactly what decides whether another is missing.
        is FirWhenExpression ->
            expression.branches.fold(Graph.nothing as Graph?) { all, branch ->
                val result = branch.result.singleExpression() ?: return gave.up("a branch of several statements")
                all?.let { read(result, gave, here, seen)?.or(it) }
            }

        // `single { ... } as Module` and its like: the cast says nothing the operand did not.
        is FirTypeOperatorCall -> expression.arguments.singleOrNull()?.let { read(it, gave, here, seen) }

        else -> gave.up(expression::class.simpleName ?: "an expression")
    }

private fun FirPropertyAccessExpression.symbol(): FirPropertySymbol? =
    calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol

/** A `val` or a function returning a module: read what it was written as, once. */
@OptIn(org.jetbrains.kotlin.fir.symbols.SymbolInternals::class)
private fun through(symbol: FirCallableSymbol<*>?, gave: Gave, here: Here, seen: Set<FirCallableSymbol<*>>): Graph? {
    if (symbol == null) return gave.up("a reference that did not resolve")
    if (symbol in seen) return gave.up("${symbol.callableId}, which refers to itself")
    symbol.lazyResolveToPhase(FirResolvePhase.BODY_RESOLVE)
    val written =
        when (symbol) {
            is FirPropertySymbol -> symbol.fir.initializer
            is FirNamedFunctionSymbol -> symbol.fir.body?.singleExpression()
            else -> null
        } ?: return gave.up("${symbol.callableId}, which has no source here")
    // The place the reading moves to, which is also the place its findings are reported: within the
    // file being checked there is no anchor and every recipe keeps its own line; beyond it, the
    // reference that led here is the only source this file can be told about.
    val target = here.inside(symbol)
    return read(written, gave, target, seen + symbol)?.let { target.anchor(it) }
}

/** A block that is one expression, which is what a `= ...` function and a `when` branch are. */
private fun FirBlock.singleExpression(): FirExpression? =
    statements.singleOrNull().let { it as? FirExpression ?: (it as? FirReturnExpression)?.result }

/**
 * A call, which is either a factory that builds a node or a combinator over modules already read.
 *
 * Split that way because only the second kind needs the expressions around it: a factory is decided by its name and its
 * type arguments alone.
 */
private fun call(call: FirFunctionCall, gave: Gave, here: Here, seen: Set<FirCallableSymbol<*>>): Graph? {
    val called =
        call.calleeReference.toResolvedCallableSymbol()?.callableId ?: return gave.up("a call that did not resolve")
    val arguments =
        call.typeArguments.map { projection ->
            (projection as? FirTypeProjectionWithVariance)?.typeRef?.coneType?.let(::keyOf)
                ?: return gave.up("a type argument of $called")
        }

    return factory(called, arguments, call.source)
        ?: combinator(call, called, arguments, gave, here, seen)
        ?: gave.up("$called, which is not a surefold factory")
}

/** What a call builds on its own. Its type arguments are `A` and then what the recipe takes. */
private fun factory(called: CallableId, arguments: List<String>, at: KtSourceElement?): Graph? {
    val key = arguments.firstOrNull()
    val rest = arguments.drop(1)
    return when {
        called == SINGLE || called == SINGLE_OF || called == CLOSING_OF -> key?.let { node(it, rest, at) }

        // choice<S, P>: a node providing P that needs S; which branch is built is a start's business (spec 0136).
        called == CHOICE ->
            rest.singleOrNull()?.let { provided ->
                key?.let { setting -> node(provided, listOf(setting), at) }
            }

        called in CONFIGS -> key?.let { node(it, listOf(TYPESAFE_CONFIG), at) }

        called == ACTOR -> key?.let { node("$ACTOR_REF<$it>", listOf(ACTOR_SYSTEM) + rest, at) }

        called == ACTORS -> node(SUREFOLD_ACTORS, emptyList(), at)

        called == SUREFOLD_ACTOR -> key?.let { node("$SUREFOLD_ACTOR_REF<$it>", listOf(SUREFOLD_ACTORS) + rest, at) }

        // Either needs the graph's DataSource, or with connect, `{ s: S -> source }`, its S instead.
        called == MIGRATIONS || called == FLYWAY -> node(MIGRATED, arguments.ifEmpty { listOf(DATA_SOURCE) }, at)

        // openFeature { provider } needs nothing; openFeature { d: D -> provider } needs its D.
        called == OPEN_FEATURE -> node(OPENFEATURE_CLIENT, arguments, at)

        called == FLAGD_FLAGS -> node(OPENFEATURE_CLIENT, listOf(TYPESAFE_CONFIG), at)

        called == JOB_WORKER -> node(JOBS_WORKER, listOf(DATA_SOURCE, MIGRATED, JOBS_SETTINGS), at)

        // A source provides its Layered and the merge of it, which is the Config: reaching one reaches both.
        called in SOURCES -> node(TYPESAFE_CONFIG, listOf(LAYERED), at) + node(LAYERED, emptyList(), at)

        else -> null
    }
}

/** What a call does to modules already built: a merge, a re-keying, or nothing at all. */
private fun combinator(
    call: FirFunctionCall,
    called: CallableId,
    arguments: List<String>,
    gave: Gave,
    here: Here,
    seen: Set<FirCallableSymbol<*>>,
): Graph? {
    val left = { call.explicitReceiver?.let { read(it, gave, here, seen) } }
    val right = {
        call.arguments.singleOrNull()?.let { read(it, gave, here, seen) } ?: gave.up<Graph>("a merge of no one thing")
    }
    return when (called) {
        PLUS -> left()?.let { base -> right()?.let { merged(base, it, gave) } }
        OVERRIDING -> left()?.let { base -> right()?.let { base.overriding(it) } }
        OVERRIDING_CONFIG -> left()?.overriding(node(LAYERED, emptyList(), call.source))
        BOUND_TO -> arguments.singleOrNull()?.let { key -> left()?.keyedAs(key) }
        PROBE -> left()
        else -> null
    }
}

/**
 * Two modules merged, unless one of them came out of a choice.
 *
 * A key provided both inside a choice and outside one collides in some assemblies and not in others, and the reader
 * cannot say which it is looking at. Neither answer is worth a warning.
 */
private fun merged(base: Graph, other: Graph, gave: Gave): Graph? =
    base.ambiguous(other)?.let { gave.up<Graph>("$it, provided both inside a choice and outside one") }
        ?: (base + other)

private fun node(key: String, dependencies: List<String>, at: KtSourceElement?): Graph =
    Graph(mapOf(key to at), dependencies.map { Need(it, key, at) })

private const val APP = "dev.surefold.app"

private fun app(name: String) = CallableId(FqName(APP), Name.identifier(name))

// Spelled out as `extension("module", "name")` at every use: ReaderKnowsFactoriesTest reads them from this file.
private fun extension(module: String, name: String) = CallableId(FqName("$APP.$module"), Name.identifier(name))

private val SINGLE = app("single")
private val SINGLE_OF = app("singleOf")
private val CLOSING_OF = app("closingOf")
private val CHOICE = app("choice")
private val BOUND_TO = app("boundTo")
private val PROBE = app("probe")
private val OVERRIDING = app("overriding")
private val PLUS = CallableId(ClassId(FqName(APP), Name.identifier("Module")), Name.identifier("plus"))

private val ACTOR = extension("pekko", "actor")
private val ACTORS = extension("actor", "actors")
private val SUREFOLD_ACTOR = extension("actor", "actor")

/** Every `config`, the block form and the class form alike: each is a node built from a `Config`. */
private val CONFIGS =
    setOf(
        extension("typesafe", "config"),
        extension("typesafe", "configured"),
        extension("kotlinx", "config"),
    )

private val OVERRIDING_CONFIG = extension("typesafe", "overridingConfig")
private val MIGRATIONS = extension("liquibase", "migrations")
private val FLYWAY = extension("flyway", "flyway")
private val OPEN_FEATURE = extension("openfeature", "openFeature")
private val FLAGD_FLAGS = extension("flagd", "flagdFlags")
private val JOB_WORKER = extension("jobs", "jobWorker")

/**
 * The factories surefold ships whose bodies are not in the source being compiled.
 *
 * A library function is a symbol with no initialiser to read, so the reader would give up on a graph for using one —
 * and every graph that reads configuration at all starts with one of these. They are listed rather than read because
 * what each builds is part of surefold's own API.
 */
private val SOURCES =
    setOf(
        extension("typesafe", "loadedConfig"),
        extension("typesafe", "configOf"),
        extension("typesafe", "configFromResource"),
        extension("typesafe", "configFromFile"),
    )

/** The `SurefoldApp` health registry key is defined once in [GraphFacts.kt]. */
private const val ACTOR_REF = "org.apache.pekko.actor.typed.ActorRef"
private const val ACTOR_SYSTEM = "org.apache.pekko.actor.ActorSystem"
private const val SUREFOLD_ACTOR_REF = "dev.surefold.actor.ActorRef"
private const val SUREFOLD_ACTORS = "$APP.actor.Actors"
private const val TYPESAFE_CONFIG = "com.typesafe.config.Config"
private const val LAYERED = "$APP.typesafe.Layered"
private const val DATA_SOURCE = "javax.sql.DataSource"
private const val MIGRATED = "$APP.Migrated"
private const val OPENFEATURE_CLIENT = "dev.openfeature.sdk.Client"
private const val JOBS_WORKER = "dev.surefold.jobs.JobWorker"
private const val JOBS_SETTINGS = "dev.surefold.jobs.JobSettings"

private val MODULE_CLASS_ID = ClassId(FqName(APP), Name.identifier("Module"))
private val SUREFOLD_APP_CLASS_ID = ClassId(FqName(APP), Name.identifier("SurefoldApp"))
private val MODULE_PROP_NAME = Name.identifier("module")

/**
 * Extract per-file [FileGraphFacts] (top-level `Module` properties/functions and `SurefoldApp` roots) without reading
 * across file boundaries (spec 0325).
 */
@OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)
internal fun extractFileFacts(
    file: FirFile,
    sites: MutableMap<Int, KtSourceElement> = mutableMapOf(),
): FileGraphFacts {
    val path = filePath(file) ?: "unknown"
    val declarations = linkedMapOf<DeclKey, ModuleDecl>()
    val roots = mutableListOf<AppRoot>()

    for (declaration in file.declarations) {
        collectFileFacts(declaration, file, path, sites, declarations, roots, suppressedNames(file.annotations))
    }

    return FileGraphFacts(file = path, declarations = declarations, roots = roots)
}

@OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)
private fun collectFileFacts(
    declaration: org.jetbrains.kotlin.fir.declarations.FirDeclaration,
    file: FirFile,
    path: String,
    sites: MutableMap<Int, KtSourceElement>,
    declarations: MutableMap<DeclKey, ModuleDecl>,
    roots: MutableList<AppRoot>,
    enclosingSuppressed: Set<String>,
) {
    extractModuleDecl(declaration, file, path, sites)?.let { declarations[it.key] = it }
    extractAppRoot(declaration, file, path, sites, enclosingSuppressed)?.let { roots += it }
    if (declaration is org.jetbrains.kotlin.fir.declarations.FirRegularClass) {
        val nextSuppressed = enclosingSuppressed + suppressedNames(declaration.annotations)
        for (nested in declaration.declarations) {
            collectFileFacts(nested, file, path, sites, declarations, roots, nextSuppressed)
        }
    }
}

private fun extractModuleDecl(
    declaration: org.jetbrains.kotlin.fir.declarations.FirDeclaration,
    file: FirFile,
    path: String,
    sites: MutableMap<Int, KtSourceElement>,
): ModuleDecl? =
    when (declaration) {
        is org.jetbrains.kotlin.fir.declarations.FirProperty ->
            declaration.initializer
                ?.takeIf { declaration.returnTypeRef.coneType.classId == MODULE_CLASS_ID }
                ?.let { init ->
                    val at = siteOfIn(declaration.source, file, sites) ?: FactSite(path)
                    val scope =
                        if (declaration.status.visibility == org.jetbrains.kotlin.descriptors.Visibilities.Private) {
                            path
                        } else {
                            null
                        }
                    val key = DeclKey(DeclKind.PROPERTY, declaration.symbol.callableId.toString(), scope)
                    ModuleDecl(key, readExpr(init, file, sites), at)
                }

        is org.jetbrains.kotlin.fir.declarations.FirNamedFunction ->
            declaration.body
                ?.singleExpression()
                ?.takeIf { declaration.returnTypeRef.coneType.classId == MODULE_CLASS_ID }
                ?.let { body ->
                    val at = siteOfIn(declaration.source, file, sites) ?: FactSite(path)
                    val scope =
                        if (declaration.status.visibility == org.jetbrains.kotlin.descriptors.Visibilities.Private) {
                            path
                        } else {
                            null
                        }
                    val key = DeclKey(DeclKind.FUNCTION, declaration.symbol.callableId.toString(), scope)
                    ModuleDecl(key, readExpr(body, file, sites), at)
                }

        else -> null
    }

@OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)
private fun extractAppRoot(
    declaration: org.jetbrains.kotlin.fir.declarations.FirDeclaration,
    file: FirFile,
    path: String,
    sites: MutableMap<Int, KtSourceElement>,
    enclosingSuppressed: Set<String>,
): AppRoot? {
    if (declaration !is org.jetbrains.kotlin.fir.declarations.FirClass) return null
    if (declaration.superTypeRefs.none { it.coneType.classId == SUREFOLD_APP_CLASS_ID }) return null
    val rootSite = siteOfIn(declaration.source, file, sites) ?: FactSite(path)
    val unreadSite = declarationNameSite(declaration, file) ?: rootSite
    val prop =
        declaration.declarations.filterIsInstance<org.jetbrains.kotlin.fir.declarations.FirProperty>().firstOrNull {
            it.name == MODULE_PROP_NAME
        }
    val init = prop?.initializer
    val expr =
        if (init != null) {
            readExpr(init, file, sites)
        } else {
            ModuleExpr.Unread("a shape it does not know", rootSite)
        }
    val suppressed =
        enclosingSuppressed +
            suppressedNames(declaration.annotations) +
            prop?.annotations?.let(::suppressedNames).orEmpty()
    return AppRoot(
        declaration.symbol.classId.asFqNameString(),
        declaration.rootKey(),
        rootSite,
        unreadSite,
        expr,
        suppressed,
    )
}

private fun suppressedNames(
    annotations: List<org.jetbrains.kotlin.fir.expressions.FirAnnotation>,
): Set<String> = buildSet {
    annotations
        .filter { it.annotationTypeRef.coneType.classId?.asFqNameString() == "kotlin.Suppress" }
        .filterIsInstance<org.jetbrains.kotlin.fir.expressions.FirAnnotationCall>()
        .flatMap { it.argumentList.arguments }
        .forEach { extractStringLiterals(it, this) }
}

@OptIn(org.jetbrains.kotlin.fir.symbols.SymbolInternals::class)
private fun extractStringLiterals(
    expression: FirExpression,
    out: MutableSet<String>,
    seen: MutableSet<FirPropertySymbol> = mutableSetOf(),
) {
    when (expression) {
        is org.jetbrains.kotlin.fir.expressions.FirLiteralExpression -> (expression.value as? String)?.let(out::add)

        is FirPropertyAccessExpression -> {
            val symbol = expression.symbol()
            if (symbol != null && symbol.rawStatus.isConst && seen.add(symbol)) {
                symbol.fir.initializer?.let { extractStringLiterals(it, out, seen) }
            }
        }

        is org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression ->
            expression.arguments.forEach { extractStringLiterals(it, out, seen) }

        is org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral ->
            expression.argumentList.arguments.forEach { extractStringLiterals(it, out, seen) }

        else -> Unit
    }
}

private fun readExpr(
    expression: FirExpression,
    file: FirFile,
    sites: MutableMap<Int, KtSourceElement>,
): ModuleExpr {
    val fallback = siteOfIn(expression.source, file, sites) ?: FactSite(filePath(file) ?: "unknown")
    return when (expression) {
        is FirFunctionCall -> readCallExpr(expression, file, sites, fallback)

        is FirPropertyAccessExpression -> {
            val symbol = expression.symbol()
            if (symbol == null) {
                ModuleExpr.Unread("a reference that did not resolve", fallback)
            } else {
                val scope =
                    if (symbol.rawStatus.visibility == org.jetbrains.kotlin.descriptors.Visibilities.Private) {
                        filePath(file)
                    } else {
                        null
                    }
                ModuleExpr.Ref(symbol.callableId.toString(), fallback, DeclKind.PROPERTY, scope)
            }
        }

        is FirWhenExpression -> {
            val branches =
                expression.branches.map { branch ->
                    val result = branch.result.singleExpression()
                    if (result == null) {
                        ModuleExpr.Unread("a branch of several statements", fallback)
                    } else {
                        readExpr(result, file, sites)
                    }
                }
            ModuleExpr.Choice(branches)
        }

        is FirTypeOperatorCall ->
            expression.arguments.singleOrNull()?.let { readExpr(it, file, sites) }
                ?: ModuleExpr.Unread("a cast of no one thing", fallback)

        else -> ModuleExpr.Unread(expression::class.simpleName ?: "an expression", fallback)
    }
}

private fun readCallExpr(
    call: FirFunctionCall,
    file: FirFile,
    sites: MutableMap<Int, KtSourceElement>,
    fallback: FactSite,
): ModuleExpr {
    val symbol =
        call.calleeReference.toResolvedCallableSymbol()
            ?: return ModuleExpr.Unread("a call that did not resolve", fallback)
    val called = symbol.callableId ?: return ModuleExpr.Unread("a call that did not resolve", fallback)
    val arguments =
        call.typeArguments.map { projection ->
            (projection as? FirTypeProjectionWithVariance)?.typeRef?.coneType?.let(::keyOf)
                ?: return ModuleExpr.Unread("a type argument of $called", fallback)
        }

    factory(called, arguments, call.source)?.let { graph ->
        return ModuleExpr.Nodes(graph.toFragment { siteOfIn(it, file, sites) })
    }

    return readCombinatorExpr(call, called, arguments, file, sites, fallback)
        ?: ModuleExpr.Unread("$called, which is not a surefold factory", fallback)
}

private fun readCombinatorExpr(
    call: FirFunctionCall,
    called: CallableId,
    arguments: List<String>,
    file: FirFile,
    sites: MutableMap<Int, KtSourceElement>,
    fallback: FactSite,
): ModuleExpr? {
    val left = { call.explicitReceiver?.let { readExpr(it, file, sites) } }
    val right = {
        call.arguments.singleOrNull()?.let { readExpr(it, file, sites) }
            ?: ModuleExpr.Unread("a merge of no one thing", fallback)
    }
    return when (called) {
        PLUS -> left()?.let { ModuleExpr.Plus(it, right()) }
        OVERRIDING -> left()?.let { ModuleExpr.Overriding(it, right()) }
        OVERRIDING_CONFIG -> left()?.let { ModuleExpr.OverridingConfig(it, fallback) }
        BOUND_TO -> arguments.singleOrNull()?.let { key -> left()?.let { ModuleExpr.BoundTo(it, key) } }
        PROBE -> left()
        else -> null
    }
}
