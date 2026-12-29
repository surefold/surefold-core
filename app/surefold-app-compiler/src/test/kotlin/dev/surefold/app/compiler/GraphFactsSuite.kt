package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.withClue
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

/**
 * Parity tests proving that per-file [FileGraphFacts] extracted from `Reader` and merged with [resolveExpr] produce the
 * exact same diagnostics (severity, rendered message, file, line, column, count) as fresh multi-file `kotlinc`
 * compilation (spec 0325).
 *
 * Every expected coordinate and message is written independently of `kotlinc`'s output.
 */
object GraphFactsSuite : Suite() {
    private val appSite = FactSite(file = "app/App.kt", line = 6, column = 35, startOffset = 120)
    private val appOtherSite = FactSite(file = "app/App.kt", line = 7, column = 20, startOffset = 160)

    init {
        test("a sound merged graph emits no findings across fresh and split per-file extraction") {
            val files = mapOf("app/App.kt" to SOUND_APP, "provider/Provider.kt" to SOUND_PROVIDER)
            val fresh = compileFiles(files)
            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                fresh.surefoldDiagnostics() shouldBe emptyList()
            }

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Provider.kt" to SOUND_PROVIDER),
                    appSource = SOUND_APP,
                )
            merged.root.expr.containsRef("provider/pumpModule") shouldBe true
            merged.findings shouldBe emptyList()
        }

        test("missing dependency across files matches fresh kotlinc and independent expectations") {
            val files = mapOf("app/App.kt" to MISSING_APP, "provider/Provider.kt" to MISSING_PROVIDER)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 35,
                    ),
                )

            withClue(fresh.output) {
                fresh.succeeded shouldBe false
                reported.map { it.normalize() } shouldBe expected
            }

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Provider.kt" to MISSING_PROVIDER),
                    appSource = MISSING_APP,
                )
            merged.root.expr.containsRef("provider/pumpModule") shouldBe true
            merged.findings.map { it.normalize() } shouldBe expected
        }

        test("duplicate provider across files matches exact App.kt:15 wording, severity, location, and count") {
            val files =
                mapOf(
                    "app/App.kt" to DUPLICATE_APP,
                    "provider/First.kt" to FIRST_PUMP,
                    "provider/Second.kt" to SECOND_PUMP,
                )
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_PREFIX}Pump is provided twice; this one wins over App.kt:15",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 47,
                    ),
                )

            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
            }

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/First.kt" to FIRST_PUMP, "provider/Second.kt" to SECOND_PUMP),
                    appSource = DUPLICATE_APP,
                )
            merged.root.expr.containsRef("provider/firstPump") shouldBe true
            merged.root.expr.containsRef("provider/secondPump") shouldBe true
            merged.findings.map { it.normalize() } shouldBe expected
        }

        test("duplicate provider falls back to another when shadowed line is absent") {
            val first = GraphFragment(provides = mapOf(PUMP to appSite))
            val second = GraphFragment(provides = mapOf(PUMP to appOtherSite))
            val anchored = (first + second.anchor(appSite)).copy(shadows = listOf(FactShadow(PUMP, null, appOtherSite)))

            validateGraph(PUMP, appSite, anchored) shouldBe
                listOf(
                    GraphFinding.of(
                        kind = FindingKind.DUPLICATE,
                        detail = "Pump is provided twice; this one wins over another",
                        at = appOtherSite,
                    ),
                )
        }

        test("overriding forgives merge collisions while preserving earlier shadows") {
            val a = GraphFragment(provides = mapOf(PUMP to appSite))
            val b = GraphFragment(provides = mapOf(PUMP to appOtherSite))
            validateGraph(PUMP, appSite, a.overriding(b)) shouldBe emptyList()

            val files =
                mapOf(
                    "app/App.kt" to OVERRIDING_APP,
                    "provider/First.kt" to FIRST_PUMP,
                    "provider/Second.kt" to SECOND_PUMP,
                )
            val fresh = compileFiles(files)
            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                fresh.surefoldDiagnostics() shouldBe emptyList()
            }
            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/First.kt" to FIRST_PUMP, "provider/Second.kt" to SECOND_PUMP),
                    appSource = OVERRIDING_APP,
                )
            merged.findings shouldBe emptyList()
        }

        test("choice branches treat shared keys as alternatives without duplicate or false cycle findings") {
            val branchA =
                GraphFragment(
                    provides = mapOf(PUMP to appSite),
                    needs = listOf(FactNeed(PUMP, PUMP, appSite)),
                )
            val branchB = GraphFragment(provides = mapOf(PUMP to appOtherSite))
            validateGraph(PUMP, appSite, branchA.or(branchB)) shouldBe emptyList()

            val files =
                mapOf(
                    "app/App.kt" to CHOICE_APP,
                    "provider/First.kt" to FIRST_PUMP,
                    "provider/Second.kt" to SECOND_PUMP,
                )
            val fresh = compileFiles(files)
            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                fresh.surefoldDiagnostics() shouldBe emptyList()
            }
            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/First.kt" to FIRST_PUMP, "provider/Second.kt" to SECOND_PUMP),
                    appSource = CHOICE_APP,
                )
            merged.findings shouldBe emptyList()
        }

        test("cycle across files matches fresh kotlinc and is suppressed when a key is missing") {
            val files = mapOf("app/App.kt" to CYCLE_APP, "provider/Cycle.kt" to CYCLE_PROVIDERS)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}cycle Alpha -> Beta -> Alpha",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 35,
                    ),
                )

            withClue(fresh.output) {
                fresh.succeeded shouldBe false
                reported.map { it.normalize() } shouldBe expected
            }

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Cycle.kt" to CYCLE_PROVIDERS),
                    appSource = CYCLE_APP,
                )
            merged.root.expr.containsRef("provider/cycleModule") shouldBe true
            merged.findings.map { it.normalize() } shouldBe expected

            val missingAndCyclic =
                merged.resolved.copy(needs = merged.resolved.needs + FactNeed(MISSING, BETA, appOtherSite))
            validateGraph(ROOT, merged.root.rootSite, missingAndCyclic).map { it.kind } shouldBe
                listOf(FindingKind.MISSING)
        }

        test("unreachable binding across files matches fresh kotlinc, reports subtree tops, and ignores absent root") {
            val files = mapOf("app/App.kt" to UNREACHABLE_APP, "provider/Parts.kt" to UNREACHABLE_PARTS)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_PREFIX}nothing reaches Spare, and it is built on every start",
                        fileSuffix = "app/App.kt",
                        line = 14,
                        column = 35,
                    ),
                )

            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
            }

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Parts.kt" to UNREACHABLE_PARTS),
                    appSource = UNREACHABLE_APP,
                )
            merged.root.expr.containsRef("provider/parts") shouldBe true
            merged.findings.map { it.normalize() } shouldBe expected

            val withSubtree =
                GraphFragment(
                    provides = mapOf(ROOT to appSite, "app.Audit" to appOtherSite, "app.Log" to appOtherSite),
                    needs = listOf(FactNeed("app.Log", "app.Audit", appOtherSite)),
                )
            validateGraph(ROOT, appSite, withSubtree) shouldBe
                listOf(
                    GraphFinding.of(
                        kind = FindingKind.UNREACHABLE,
                        detail = "nothing reaches Audit, and it is built on every start",
                        at = appOtherSite,
                    ),
                )
            validateGraph("app.MissingRoot", appSite, withSubtree) shouldBe emptyList()
        }

        test("genuine unread graph from precompiled provider matches DECLARATION_NAME past KDoc without harvesting") {
            val compiled = compileWithPrecompiledProvider(providerSource = PRECOMPILED_PROVIDER, appSource = UNREAD_APP)
            val reported = compiled.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/pump, which has no source here",
                        fileSuffix = "app/App.kt",
                        // Line 12 is `internal class Demo`: light-tree FIR DECLARATION_NAME points to `class` (col 10).
                        line = 12,
                        column = 10,
                    ),
                )

            withClue(compiled.output) {
                compiled.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
            }

            // Omit providerFacts to simulate a genuinely unread precompiled dependency.
            val appFacts =
                extractFactsWithPrecompiledProvider(
                        providerFiles = mapOf("provider/Provider.kt" to PRECOMPILED_PROVIDER),
                        appSource = UNREAD_APP,
                    )
                    .appFacts
            val root = appFacts.roots.single()
            root.expr.containsRef("provider/pump") shouldBe true
            val resolved = resolveExpr(root.expr, appFacts.declarations, appFacts.file)
            val findings =
                validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
            findings.map { it.normalize() } shouldBe expected
        }

        test(
            "repeated identical missing need sites from real multi-file FIR deduplicate while distinct stay separate",
        ) {
            val files = mapOf("app/App.kt" to REPEATED_APP, "provider/Provider.kt" to MISSING_PROVIDER)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 16,
                        column = 46,
                    ),
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 16,
                        column = 62,
                    ),
                )
            // Direct Reader.kt folds `branch.or(acc)`, so raw findings come out [16:62, 16:46]; kotlinc emits sorted.
            val expectedRaw = expected.reversed()

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Provider.kt" to MISSING_PROVIDER),
                    appSource = REPEATED_APP,
                )
            withClue("fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe false
                reported.map { it.normalize() } shouldBe expected
                merged.findings.map { it.normalize() } shouldBe expectedRaw
            }
        }

        test("genuine unread graph ignores keyword inside annotation string before object") {
            val compiled =
                compileWithPrecompiledProvider(
                    providerSource = PRECOMPILED_PROVIDER,
                    appSource = ANNOTATED_UNREAD_APP,
                )
            val reported = compiled.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/pump, which has no source here",
                        fileSuffix = "app/App.kt",
                        // Line 12 is `internal object Demo`: must skip `@Deprecated("class")` on line 11.
                        line = 12,
                        column = 10,
                    ),
                )

            withClue(compiled.output) {
                compiled.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
            }

            val appFacts =
                extractFactsWithPrecompiledProvider(
                        providerFiles = mapOf("provider/Provider.kt" to PRECOMPILED_PROVIDER),
                        appSource = ANNOTATED_UNREAD_APP,
                    )
                    .appFacts
            val root = appFacts.roots.single()
            root.expr.containsRef("provider/pump") shouldBe true
            val resolved = resolveExpr(root.expr, appFacts.declarations, appFacts.file)
            validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
                .map { it.normalize() } shouldBe expected
        }

        test("top-level Module function matches fresh kotlinc unread diagnostic identically") {
            val files = mapOf("app/App.kt" to FUNCTION_APP, "provider/Provider.kt" to FUNCTION_PROVIDER)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/pumpModule, which is not a surefold factory",
                        fileSuffix = "app/App.kt",
                        line = 14,
                        column = 10,
                    ),
                )

            withClue(fresh.output) {
                fresh.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
            }

            val split =
                extractFactsWithPrecompiledProvider(
                    providerFiles = mapOf("provider/Provider.kt" to FUNCTION_PROVIDER),
                    appSource = FUNCTION_APP,
                )
            val providerDecls = split.providerFacts.values.flatMap { it.declarations.keys }
            providerDecls.map { it.callableId } shouldBe listOf("provider/pumpModule")
            val root = split.appFacts.roots.single()
            val resolved = resolveExpr(root.expr, split.appFacts.declarations, split.appFacts.file)
            validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
                .map { it.normalize() } shouldBe expected
        }

        test(
            "choice with unused binding anchors unreachable at first branch matching Reader.kt branch.or(acc)",
        ) {
            val files =
                mapOf(
                    "app/App.kt" to CHOICE_UNREACHABLE_APP,
                    "provider/First.kt" to FIRST_PUMP,
                    "provider/Second.kt" to SECOND_PUMP,
                )
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_PREFIX}nothing reaches Pump, and it is built on every start",
                        fileSuffix = "app/App.kt",
                        // Line 16: `(if (flag) firstPump else secondPump) + single<Root> { Root() }`.
                        // `branch.or(acc)` keeps the first branch's site (`firstPump`, col 46).
                        line = 16,
                        column = 46,
                    ),
                )

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/First.kt" to FIRST_PUMP, "provider/Second.kt" to SECOND_PUMP),
                    appSource = CHOICE_UNREACHABLE_APP,
                )
            withClue("fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
                merged.findings.map { it.normalize() } shouldBe expected
            }
        }

        test("genuine unread graph ignores ::class in annotation before object") {
            val compiled =
                compileWithPrecompiledProvider(
                    providerSource = PRECOMPILED_PROVIDER,
                    appSource = CLASS_REF_ANNOTATED_UNREAD_APP,
                )
            val reported = compiled.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_UNREAD_PREFIX}provider/pump, which has no source here",
                        fileSuffix = "app/App.kt",
                        // Line 16 is `internal object Demo`: must skip `@Tag(Foo::class)` on line 15.
                        line = 16,
                        column = 10,
                    ),
                )

            val appFacts =
                extractFactsWithPrecompiledProvider(
                        providerFiles = mapOf("provider/Provider.kt" to PRECOMPILED_PROVIDER),
                        appSource = CLASS_REF_ANNOTATED_UNREAD_APP,
                    )
                    .appFacts
            val root = appFacts.roots.single()
            val resolved = resolveExpr(root.expr, appFacts.declarations, appFacts.file)
            val findings =
                validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
            withClue("fresh=${compiled.output}\nmerged=${findings.map { it.normalize() }}") {
                compiled.succeeded shouldBe true
                reported.map { it.normalize() } shouldBe expected
                findings.map { it.normalize() } shouldBe expected
            }
        }

        test("nested object provider, nested app root, and same-named val/fun do not collide") {
            val files =
                mapOf(
                    "app/App.kt" to NESTED_APP,
                    "provider/Nested.kt" to NESTED_PROVIDER,
                )
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expected =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 16,
                        column = 39,
                    ),
                )

            val split =
                extractFactsWithPrecompiledProvider(
                    providerFiles = mapOf("provider/Nested.kt" to NESTED_PROVIDER),
                    appSource = NESTED_APP,
                )
            val providerKeys = split.providerFacts.values.flatMap { it.declarations.keys }.toSet()
            providerKeys.any { it.callableId == "provider/Providers.pump" && it.kind == DeclKind.PROPERTY } shouldBe
                true
            providerKeys.any { it.callableId == "provider/pump" && it.kind == DeclKind.PROPERTY } shouldBe true
            providerKeys.any { it.callableId == "provider/pump" && it.kind == DeclKind.FUNCTION } shouldBe true

            val declarations = buildMap {
                split.providerFacts.values.forEach { putAll(it.declarations) }
                putAll(split.appFacts.declarations)
            }
            val root = split.appFacts.roots.single()
            root.name shouldBe "app.Outer.Inner"
            val resolved = resolveExpr(root.expr, declarations, split.appFacts.file)
            val findings =
                validateGraph(
                    root = root.rootKey,
                    rootSite = root.rootSite,
                    fragment = resolved,
                    unreadSite = root.unreadSite,
                )
            withClue("fresh=${fresh.output}\nmerged=${findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe false
                reported.map { it.normalize() } shouldBe expected
                findings.map { it.normalize() } shouldBe expected
            }
        }

        test("repeated identical missing need sites deduplicate while distinct sites stay separate") {
            val rootSite = FactSite("app/App.kt", line = 1, column = 1)
            val siteA = FactSite("app/App.kt", line = 5, column = 10)
            val siteB = FactSite("app/App.kt", line = 6, column = 12)
            val fragment =
                GraphFragment(
                    provides = mapOf(ROOT to rootSite, PUMP to rootSite),
                    needs =
                        listOf(
                            FactNeed(by = ROOT, key = PUMP, at = rootSite),
                            FactNeed(by = PUMP, key = MISSING, at = siteA),
                            FactNeed(by = PUMP, key = MISSING, at = siteA),
                            FactNeed(by = PUMP, key = MISSING, at = siteB),
                        ),
                )
            val findings = validateGraph(root = ROOT, rootSite = rootSite, fragment = fragment)
            findings.map { it.at } shouldBe listOf(siteA, siteB)
        }

        test("pumpModule plus pumpModule compares raw findings and kotlinc emitted diagnostics separately") {
            val files = mapOf("app/App.kt" to DUPLICATE_MISSING_APP, "provider/Provider.kt" to MISSING_PROVIDER)
            val fresh = compileFiles(files)
            val reported = fresh.surefoldDiagnostics()

            val expectedEmitted =
                listOf(
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 35,
                    ),
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.ERROR,
                        message = "${SUREFOLD_APP_PREFIX}Pump needs Missing, and nothing builds it",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 48,
                    ),
                )
            val expectedRaw =
                expectedEmitted +
                    ExpectedDiagnostic(
                        severity = CompilerMessageSeverity.WARNING,
                        message = "${SUREFOLD_APP_PREFIX}Pump is provided twice; this one wins over App.kt:15",
                        fileSuffix = "app/App.kt",
                        line = 15,
                        column = 48,
                    )

            val merged =
                extractAndValidateSplit(
                    providerFiles = mapOf("provider/Provider.kt" to MISSING_PROVIDER),
                    appSource = DUPLICATE_MISSING_APP,
                )
            withClue("fresh=${fresh.output}\nmerged=${merged.findings.map { it.normalize() }}") {
                fresh.succeeded shouldBe false
                // kotlinc 2.5.0 drops the DUPLICATE WARNING on the exact same source element as an ERROR.
                reported.map { it.normalize() } shouldBe expectedEmitted
                // validateGraph preserves all 3 raw findings for the eventual completion gate (entry 3).
                merged.findings.map { it.normalize() } shouldBe expectedRaw
            }
        }

        test("FindingKind severity table matches SurefoldDiagnostics severities") {
            FindingKind.MISSING.severity() shouldBe FindingSeverity.ERROR
            FindingKind.CYCLE.severity() shouldBe FindingSeverity.ERROR
            FindingKind.UNREAD.severity() shouldBe FindingSeverity.WARNING
            FindingKind.DUPLICATE.severity() shouldBe FindingSeverity.WARNING
            FindingKind.UNREACHABLE.severity() shouldBe FindingSeverity.WARNING
        }

        test("GraphFragment merge is associative across file boundaries and preserves unread reasons") {
            val siteA = FactSite("a/A.kt", line = 1, column = 1)
            val siteB = FactSite("b/B.kt", line = 2, column = 3)
            val a = GraphFragment(provides = mapOf(ROOT to siteA))
            val b = GraphFragment(provides = mapOf(PUMP to siteB), needs = listOf(FactNeed(ROOT, PUMP, siteA)))
            val c = GraphFragment(unread = "provider/pump, which has no source here")

            (a + b + c).unread shouldBe "provider/pump, which has no source here"
            (c + a + b).unread shouldBe "provider/pump, which has no source here"
            (a + b).provides shouldBe (b + a).provides
        }
    }
}

private const val ROOT = "app.Root"
private const val PUMP = "app.Pump"
private const val MISSING = "app.Missing"
private const val BETA = "app.Beta"

internal data class ExpectedDiagnostic(
    val severity: CompilerMessageSeverity,
    val message: String,
    val fileSuffix: String,
    val line: Int?,
    val column: Int?,
)

private fun FindingSeverity.toCompilerSeverity(): CompilerMessageSeverity =
    when (this) {
        FindingSeverity.ERROR -> CompilerMessageSeverity.ERROR
        FindingSeverity.WARNING -> CompilerMessageSeverity.WARNING
    }

private fun String?.suffixOf(): String =
    this?.replace('\\', '/')?.let { path ->
        listOf("app/App.kt", "provider/").firstNotNullOfOrNull { marker ->
            val index = path.indexOf(marker)
            if (index >= 0) path.substring(index) else null
        } ?: path.substringAfterLast('/')
    } ?: "unknown"

internal fun CompilerDiagnostic.normalize() = ExpectedDiagnostic(severity, message, file.suffixOf(), line, column)

internal fun GraphFinding.normalize() =
    ExpectedDiagnostic(severity.toCompilerSeverity(), message, at.file.suffixOf(), at.line, at.column)

internal fun Compiled.surefoldDiagnostics(): List<CompilerDiagnostic> = diagnostics.filter {
    (it.severity == CompilerMessageSeverity.ERROR || it.severity == CompilerMessageSeverity.WARNING) &&
        it.message.startsWith(SUREFOLD_APP_PREFIX)
}

private fun ModuleExpr.containsRef(callableId: String): Boolean =
    when (this) {
        is ModuleExpr.Ref -> this.callableId == callableId
        is ModuleExpr.Plus -> left.containsRef(callableId) || right.containsRef(callableId)
        is ModuleExpr.Overriding -> left.containsRef(callableId) || right.containsRef(callableId)
        is ModuleExpr.OverridingConfig -> left.containsRef(callableId)
        is ModuleExpr.Choice -> branches.any { it.containsRef(callableId) }
        is ModuleExpr.BoundTo -> left.containsRef(callableId)
        is ModuleExpr.Nodes,
        is ModuleExpr.Unread -> false
    }

internal data class SplitResult(
    val root: AppRoot,
    val resolved: GraphFragment,
    val findings: List<GraphFinding>,
)

internal data class ExtractedSplit(
    val providerFacts: Map<String, FileGraphFacts>,
    val appFacts: FileGraphFacts,
)

internal fun extractAndValidateSplit(providerFiles: Map<String, String>, appSource: String): SplitResult {
    val split = extractFactsWithPrecompiledProvider(providerFiles, appSource)
    val declarations = buildMap {
        split.providerFacts.values.forEach { putAll(it.declarations) }
        putAll(split.appFacts.declarations)
    }
    val root = split.appFacts.roots.single()
    val resolved = resolveExpr(root.expr, declarations, split.appFacts.file)
    val findings =
        validateGraph(
            root = root.rootKey,
            rootSite = root.rootSite,
            fragment = resolved,
            unreadSite = root.unreadSite,
        )
    return SplitResult(root, resolved, findings)
}

internal fun extractFactsWithPrecompiledProvider(
    providerFiles: Map<String, String>,
    appSource: String,
): ExtractedSplit {
    val dir = createTempDirectory("surefold-app-facts-split")
    try {
        val baseClasspath = System.getProperty("java.class.path")
        val typesFile =
            dir.resolve("types/Types.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(
                    """
                    package app
                    class Root
                    class Pump(val label: String = "")
                    class Missing
                    class Spare
                    class Alpha
                    class Beta
                    """
                        .trimIndent(),
                )
            }
        val typesOut = dir.resolve("types-out").apply { Files.createDirectories(this) }
        val typesCollector = CollectingMessages()
        val typesExit =
            K2JVMCompiler()
                .exec(
                    typesCollector,
                    Services.EMPTY,
                    K2JVMCompilerArguments().apply {
                        freeArgs = listOf(typesFile.toString())
                        destination = typesOut.toString()
                        classpath = baseClasspath
                        noStdlib = true
                        noReflect = true
                        jvmTarget = "25"
                    },
                )
        check(typesExit == ExitCode.OK) {
            "types failed to compile:\n${typesCollector.messages.joinToString("\n")}"
        }
        val providerPaths = providerFiles.map { (name, source) ->
            dir.resolve(name).apply {
                parent?.let(Files::createDirectories)
                writeText(source)
            }
        }
        val providerOut = dir.resolve("provider-out").apply { Files.createDirectories(this) }
        val providerFacts = mutableMapOf<String, FileGraphFacts>()
        val providerCollector = CollectingMessages()
        val providerExit =
            runWithFactsCapture(
                sourcePaths = providerPaths.map { it.toString() },
                destination = providerOut.toString(),
                classpath = "$typesOut${File.pathSeparator}$baseClasspath",
                collector = providerCollector,
            ) { facts ->
                providerFacts[facts.file] = facts
            }
        check(providerExit == ExitCode.OK) {
            "provider failed to compile:\n${providerCollector.messages.joinToString("\n")}"
        }

        val appFile =
            dir.resolve("app/App.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(appSource)
            }
        val appFactsList = mutableListOf<FileGraphFacts>()
        val appCollector = CollectingMessages()
        runWithFactsCapture(
            sourcePaths = listOf(appFile.toString()),
            destination = dir.resolve("app-out").toString(),
            classpath = "$providerOut${File.pathSeparator}$baseClasspath",
            collector = appCollector,
        ) { facts ->
            appFactsList += facts
        }
        return ExtractedSplit(providerFacts, appFactsList.single())
    } finally {
        dir.toFile().deleteRecursively()
    }
}

@OptIn(ExperimentalCompilerApi::class)
private fun runWithFactsCapture(
    sourcePaths: List<String>,
    destination: String,
    classpath: String,
    collector: MessageCollector,
    onFacts: (FileGraphFacts) -> Unit,
): ExitCode {
    val previous = FactCaptureRegistrar.sink.get()
    FactCaptureRegistrar.sink.set(onFacts)
    return try {
        val args =
            K2JVMCompilerArguments().apply {
                freeArgs = sourcePaths
                this.destination = destination
                this.classpath = classpath
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
            }
        val registrarDir = createTempDirectory("surefold-facts-registrar")
        try {
            val serviceFile =
                registrarDir.resolve("META-INF/services/${CompilerPluginRegistrar::class.java.name}").apply {
                    parent?.let(Files::createDirectories)
                    writeText(FactCaptureRegistrar::class.java.name)
                }
            check(Files.exists(serviceFile))
            args.pluginClasspaths = arrayOf(registrarDir.toString())
            K2JVMCompiler().exec(collector, Services.EMPTY, args)
        } finally {
            registrarDir.toFile().deleteRecursively()
        }
    } finally {
        FactCaptureRegistrar.sink.set(previous)
    }
}

@OptIn(ExperimentalCompilerApi::class)
internal class FactCaptureRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = "dev.surefold.app.test.facts"
    override val supportsK2: Boolean = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val sink = sink.get() ?: return
        FirExtensionRegistrarAdapter.registerExtension(
            object : FirExtensionRegistrar() {
                override fun ExtensionRegistrarContext.configurePlugin() {
                    +{ session: FirSession ->
                        object : FirAdditionalCheckersExtension(session) {
                            override val declarationCheckers: DeclarationCheckers =
                                object : DeclarationCheckers() {
                                    override val fileCheckers: Set<FirFileChecker> =
                                        setOf(
                                            object : FirFileChecker(MppCheckerKind.Common) {
                                                context(
                                                context: CheckerContext,
                                                reporter: org.jetbrains.kotlin.diagnostics.DiagnosticReporter)
                                                override fun check(declaration: FirFile) {
                                                    sink(extractFileFacts(declaration))
                                                }
                                            },
                                        )
                                }
                        }
                    }
                }
            },
        )
    }

    companion object {
        val sink = ThreadLocal<((FileGraphFacts) -> Unit)?>()
    }
}

internal fun compileWithPrecompiledProvider(providerSource: String, appSource: String): Compiled {
    val plugin =
        requireNotNull(System.getProperty("surefold.app.compiler.plugin")) {
            "the build must pass -Dsurefold.app.compiler.plugin; see surefold-app-compiler/build.gradle.kts"
        }
    val dir = createTempDirectory("surefold-app-precompiled")
    try {
        val providerFile =
            dir.resolve("provider/Provider.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(providerSource)
            }
        val providerOut = dir.resolve("provider-out").apply { Files.createDirectories(this) }
        val baseClasspath = System.getProperty("java.class.path")

        val providerCollector = CollectingMessages()
        val providerArgs =
            K2JVMCompilerArguments().apply {
                freeArgs = listOf(providerFile.toString())
                destination = providerOut.toString()
                classpath = baseClasspath
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
            }
        val providerExit = K2JVMCompiler().exec(providerCollector, Services.EMPTY, providerArgs)
        check(providerExit == ExitCode.OK) {
            "provider failed to compile:\n${providerCollector.messages.joinToString("\n")}"
        }

        val appFile =
            dir.resolve("app/App.kt").apply {
                parent?.let(Files::createDirectories)
                writeText(appSource)
            }
        val appCollector = CollectingMessages()
        val appArgs =
            K2JVMCompilerArguments().apply {
                freeArgs = listOf(appFile.toString())
                destination = dir.resolve("app-out").toString()
                classpath = "$providerOut${File.pathSeparator}$baseClasspath"
                noStdlib = true
                noReflect = true
                jvmTarget = "25"
                pluginClasspaths = plugin.split(File.pathSeparator).toTypedArray()
                pluginOptions = arrayOf("plugin:$PLUGIN_ID:test=false", "plugin:$PLUGIN_ID:verbose=false")
            }
        val appExit = K2JVMCompiler().exec(appCollector, Services.EMPTY, appArgs)
        return Compiled(appExit, appCollector.messages, appCollector.diagnostics)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

private class CollectingMessages : MessageCollector {
    val messages = mutableListOf<String>()
    val diagnostics = mutableListOf<CompilerDiagnostic>()

    override fun clear() {
        messages.clear()
        diagnostics.clear()
    }

    override fun hasErrors(): Boolean = diagnostics.any { it.severity == CompilerMessageSeverity.ERROR }

    override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
    ) {
        if (severity == CompilerMessageSeverity.ERROR || severity == CompilerMessageSeverity.WARNING) {
            messages += "$severity: $message"
            diagnostics += CompilerDiagnostic(severity, message, location?.path, location?.line, location?.column)
        }
    }
}

private const val SOUND_PROVIDER =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val pumpModule: Module = single<Pump> { Pump() }
"""

private const val SOUND_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pumpModule + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val MISSING_PROVIDER =
    """
package provider

import app.Missing
import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val pumpModule: Module = single { _: Missing -> Pump() }
"""

private const val MISSING_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pumpModule + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val REPEATED_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) pumpModule else pumpModule) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val FIRST_PUMP =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val firstPump: Module = single<Pump> { Pump("first") }
"""

private const val SECOND_PUMP =
    """
package provider

import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

val secondPump: Module = single<Pump> { Pump("second") }
"""

private const val DUPLICATE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.firstPump
import provider.secondPump

class Root
class Pump(val label: String)

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = firstPump + secondPump + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val OVERRIDING_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.overriding
import dev.surefold.app.single
import provider.firstPump
import provider.secondPump

class Root
class Pump(val label: String)

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = firstPump.overriding(secondPump) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CHOICE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.firstPump
import provider.secondPump

class Root
class Pump(val label: String)

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) firstPump else secondPump) + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CYCLE_PROVIDERS =
    """
package provider

import app.Alpha
import app.Beta
import dev.surefold.app.Module
import dev.surefold.app.single

val cycleModule: Module = single { _: Beta -> Alpha() } + single { _: Alpha -> Beta() }
"""

private const val CYCLE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.cycleModule

class Root
class Alpha
class Beta

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = cycleModule + single { _: Alpha -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val UNREACHABLE_PARTS =
    """
package provider

import app.Spare
import dev.surefold.app.Module
import dev.surefold.app.single

val parts: Module = single<Spare> { Spare() }
"""

private const val UNREACHABLE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.parts

class Root
class Spare

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = parts + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

internal const val PRECOMPILED_PROVIDER =
    """
package provider

import dev.surefold.app.Module
import dev.surefold.app.single

class Root
class Pump

val pump: Module = single<Pump> { Pump() }
"""

private const val UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.Root
import provider.pump

/** Mentioning Demo in KDoc must not fool DECLARATION_NAME site matching. */
internal class Demo : SurefoldApp<Root>() {
    override val module: Module = pump + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val ANNOTATED_UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.Root
import provider.pump

@Deprecated("class")
internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pump + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val FUNCTION_PROVIDER =
    """
package provider

import app.Missing
import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

fun pumpModule(): Module = single { _: Missing -> Pump() }
"""

private const val CHOICE_UNREACHABLE_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.firstPump
import provider.secondPump

class Root
class Pump(val label: String)

internal object Demo : SurefoldApp<Root>() {
    private val flag = true
    override val module: Module = (if (flag) firstPump else secondPump) + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val CLASS_REF_ANNOTATED_UNREAD_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import kotlin.reflect.KClass
import provider.Root
import provider.pump

annotation class Tag(val target: KClass<*>)
class Foo

@Tag(Foo::class)
internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pump + single<Root> { Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val NESTED_PROVIDER =
    """
package provider

import app.Missing
import app.Pump
import dev.surefold.app.Module
import dev.surefold.app.single

object Providers {
    val pump: Module = single { _: Missing -> Pump() }
}

val pump: Module = single<Pump> { Pump() }
fun pump(): Module = single<Pump> { Pump() }
"""

private const val NESTED_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.Providers

class Root
class Pump
class Missing

object Outer {
    internal object Inner : SurefoldApp<Root>() {
        override val module: Module = Providers.pump + single { _: Pump -> Root() }
        override fun AppScope.run(root: Root) = Unit
    }
}
"""

private const val DUPLICATE_MISSING_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pumpModule + pumpModule + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""

private const val FUNCTION_APP =
    """
package app

import dev.surefold.app.AppScope
import dev.surefold.app.Module
import dev.surefold.app.SurefoldApp
import dev.surefold.app.single
import provider.pumpModule

class Root
class Pump
class Missing

internal object Demo : SurefoldApp<Root>() {
    override val module: Module = pumpModule() + single { _: Pump -> Root() }
    override fun AppScope.run(root: Root) = Unit
}
"""
