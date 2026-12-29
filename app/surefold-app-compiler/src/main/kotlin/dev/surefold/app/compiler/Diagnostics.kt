package dev.surefold.app.compiler

import kotlin.reflect.KClass
import org.jetbrains.kotlin.diagnostics.AbstractSourceElementPositioningStrategy
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactory1
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.Severity
import org.jetbrains.kotlin.diagnostics.SourceElementPositioningStrategies
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers

/**
 * What the plugin can say.
 *
 * A container rather than loose factories because the compiler finds a plugin's renderers through it: a diagnostic
 * whose factory nobody registered prints as its own name and nothing else.
 */
object SurefoldDiagnostics : KtDiagnosticsContainer() {

    /** What was read, when asked. Off by default, because a build that is working has nothing to say. */
    val SUREFOLD_APP_FOUND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_APP_FOUND", Severity.WARNING, SourceElementPositioningStrategies.DECLARATION_NAME)

    /**
     * A graph this could not read, said whether or not anybody asked.
     *
     * Otherwise silence means two things — the graph is sound, and the graph was never looked at — and a reader who
     * takes the first for the second has been told the opposite of the truth.
     */
    val SUREFOLD_APP_UNREAD: KtDiagnosticFactory1<String> =
        factory(
            "SUREFOLD_APP_UNREAD",
            FindingKind.UNREAD.toCompilerSeverity(),
            SourceElementPositioningStrategies.DECLARATION_NAME,
        )

    /** A key nothing in the graph provides. */
    // Reported on the call that asked, which is not a declaration: `DECLARATION_NAME` casts its
    // source to one, and the editor drops every diagnostic whose strategy throws. The compiler is
    // more forgiving, so the cost of getting this wrong is silence in the only place it matters.
    val SUREFOLD_APP_MISSING: KtDiagnosticFactory1<String> =
        factory(
            "SUREFOLD_APP_MISSING",
            FindingKind.MISSING.toCompilerSeverity(),
            SourceElementPositioningStrategies.DEFAULT,
        )

    /** A node the root does not reach. A warning, because `rootFindings` gives it `Severity.WARN`. */
    val SUREFOLD_APP_UNREACHABLE: KtDiagnosticFactory1<String> =
        factory(
            "SUREFOLD_APP_UNREACHABLE",
            FindingKind.UNREACHABLE.toCompilerSeverity(),
            SourceElementPositioningStrategies.DEFAULT,
        )

    /** A key two recipes provide. A warning, as `Findings.kt` gives a `Duplicate` `Severity.WARN`. */
    val SUREFOLD_APP_DUPLICATE: KtDiagnosticFactory1<String> =
        factory(
            "SUREFOLD_APP_DUPLICATE",
            FindingKind.DUPLICATE.toCompilerSeverity(),
            SourceElementPositioningStrategies.DEFAULT,
        )

    /** A ring of recipes. An error, as `Findings.kt` gives a `Cycle` `Severity.FAIL`. */
    val SUREFOLD_APP_CYCLE: KtDiagnosticFactory1<String> =
        factory(
            "SUREFOLD_APP_CYCLE",
            FindingKind.CYCLE.toCompilerSeverity(),
            SourceElementPositioningStrategies.DEFAULT,
        )

    /** A test waiting a fixed time where `eventually` waits only as long as it takes. Test compilations only. */
    val SUREFOLD_SLEEP_IN_TEST: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_SLEEP_IN_TEST", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A scheduler built by hand where a `Stream.tick` on the graph's backend runs, stops and is tested the same. */
    val SUREFOLD_SCHEDULER_BY_HAND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_SCHEDULER_BY_HAND", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A thread or pool started by hand, which belongs to no scope, where `scope { async { } }` does (spec 0312). */
    val SUREFOLD_THREAD_BY_HAND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_THREAD_BY_HAND", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A latch, barrier or bare future made to hand over one signal, where a `Promise` does (spec 0312). */
    val SUREFOLD_LATCH_BY_HAND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_LATCH_BY_HAND", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /**
     * A lock taken by hand, `synchronized` or `@Synchronized` included, where a `Shared` holds the state (spec 0312).
     */
    val SUREFOLD_LOCK_BY_HAND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_LOCK_BY_HAND", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A blocking queue between threads, where a scope's `channel` is bounded and closes with it (spec 0312). */
    val SUREFOLD_QUEUE_BY_HAND: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_QUEUE_BY_HAND", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A secret read as a `String`, which prints itself, where `secret(path)` reads one that does not. Main only. */
    val SUREFOLD_SECRET_AS_STRING: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_SECRET_AS_STRING", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** A `run` that parks on its root and never on `awaitShutdown`, so a SIGTERM releases nothing. */
    val SUREFOLD_RUN_NEVER_RETURNS_ON_SHUTDOWN: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_RUN_NEVER_RETURNS_ON_SHUTDOWN", Severity.WARNING, SourceElementPositioningStrategies.DEFAULT)

    /** Something inside a step besides changing `Shared` values: it runs again each time the step does (spec 0210). */
    val SUREFOLD_EFFECT_IN_TRANSACT: KtDiagnosticFactory1<String> =
        factory("SUREFOLD_EFFECT_IN_TRANSACT", Severity.ERROR, SourceElementPositioningStrategies.DEFAULT)

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = Renderers

    private fun factory(
        name: String,
        severity: Severity,
        where: AbstractSourceElementPositioningStrategy,
    ) = KtDiagnosticFactory1<String>(name, severity, where, psiElement, Renderers)
}

/**
 * `PsiElement`, under whichever name it has where this is running.
 *
 * `kotlin-compiler-embeddable` relocates IntelliJ's classes under its own package, and the IDE runs the compiler
 * unrelocated — so a `warning1<PsiElement, _>()` written the usual way compiles to a reference to the relocated name,
 * and the checker dies with `NoClassDefFoundError` the moment the editor reaches it. Resolving the name at runtime is
 * what lets one jar serve both.
 */
private val psiElement: KClass<*> =
    sequenceOf(
            "org.jetbrains.kotlin.com.intellij.psi.PsiElement",
            "com.intellij.psi.PsiElement",
        )
        .firstNotNullOfOrNull(::classNamed)
        ?: error("neither the relocated nor the plain PsiElement is on the classpath")

private fun classNamed(name: String): KClass<*>? =
    try {
        Class.forName(name).kotlin
    } catch (_: ClassNotFoundException) {
        null
    } catch (_: LinkageError) {
        null
    }

private fun FindingKind.toCompilerSeverity(): Severity =
    when (severity()) {
        FindingSeverity.ERROR -> Severity.ERROR
        FindingSeverity.WARNING -> Severity.WARNING
    }

private object Renderers : BaseDiagnosticRendererFactory() {

    // The name is the compiler's, on an abstract property this has to override.
    @Suppress("ktlint:standard:property-naming")
    override val MAP: KtDiagnosticFactoryToRendererMap by
        KtDiagnosticFactoryToRendererMap("Surefold") { map ->
            map.put(SurefoldDiagnostics.SUREFOLD_APP_FOUND, "${SUREFOLD_APP_PREFIX}{0}", CommonRenderers.STRING)
            map.put(SurefoldDiagnostics.SUREFOLD_APP_MISSING, "${SUREFOLD_APP_PREFIX}{0}", CommonRenderers.STRING)
            map.put(SurefoldDiagnostics.SUREFOLD_APP_UNREACHABLE, "${SUREFOLD_APP_PREFIX}{0}", CommonRenderers.STRING)
            map.put(SurefoldDiagnostics.SUREFOLD_APP_DUPLICATE, "${SUREFOLD_APP_PREFIX}{0}", CommonRenderers.STRING)
            map.put(SurefoldDiagnostics.SUREFOLD_APP_CYCLE, "${SUREFOLD_APP_PREFIX}{0}", CommonRenderers.STRING)
            map.put(
                SurefoldDiagnostics.SUREFOLD_APP_UNREAD,
                "${SUREFOLD_APP_UNREAD_PREFIX}{0}",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_SLEEP_IN_TEST,
                // MessageFormat: a single quote opens a quoted run, so an apostrophe is written twice.
                "surefold: {0} waits a fixed time; wait for the condition with " +
                    "surefold-test''s eventually(within) instead",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_SCHEDULER_BY_HAND,
                "surefold: {0} schedules work by hand; run it as " +
                    "Stream.tick(every) started on the graph''s StreamBackend",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_THREAD_BY_HAND,
                "surefold: {0} starts threads by hand, which belong to no scope, so a failure never reaches " +
                    "the caller; fork with scope.async, or parMap over a list",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_LATCH_BY_HAND,
                "surefold: {0} hands a signal between threads by hand; use a Promise, " +
                    "Promise<Nothing, Unit> for a latch, completed with succeed and waited on with awaitValue",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_LOCK_BY_HAND,
                "surefold: {0} guards shared state with a lock by hand; keep the state in a Shared, " +
                    "changed with update or modify, or several together in transact",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_QUEUE_BY_HAND,
                "surefold: {0} hands values between threads by hand; use a scope''s channel(capacity), " +
                    "and select to wait on several",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_SECRET_AS_STRING,
                "surefold: string(\"{0}\") reads a secret as a String that prints itself; read it with secret(\"{0}\")",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_EFFECT_IN_TRANSACT,
                "surefold: {0}",
                CommonRenderers.STRING,
            )
            map.put(
                SurefoldDiagnostics.SUREFOLD_RUN_NEVER_RETURNS_ON_SHUTDOWN,
                "surefold: run parks on {0}, which waits for the release that only runs after run returns; " +
                    "park on awaitShutdown() so a SIGTERM releases the graph",
                CommonRenderers.STRING,
            )
        }
}
