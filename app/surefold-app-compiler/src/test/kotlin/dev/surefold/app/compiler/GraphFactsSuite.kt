package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/**
 * Direct FIR reads and merged per-file fragments go through one validator and produce the exact same findings: kind,
 * severity, message, source location, unread reasons, and no duplicates (spec 0325).
 */
object GraphFactsSuite : Suite() {
    private val appSite = FactSite(file = "App.kt", line = 6, column = 35, startOffset = 120)
    private val appOtherSite = FactSite(file = "App.kt", line = 7, column = 20, startOffset = 160)
    private val providerSite = FactSite(file = "Provider.kt", line = 4, column = 24, startOffset = 64)

    init {
        test("a sound merged graph emits no findings") {
            val direct =
                GraphFragment(
                    provides = mapOf("p.Pump" to appSite),
                    needs = listOf(FactNeed("dev.surefold.app.HealthRegistry", "p.Pump", appSite)),
                )
            val provider = GraphFragment(provides = mapOf("p.Pump" to providerSite))
            val merged = provider.anchor(appSite)

            validateGraph("p.Pump", appSite, direct) shouldBe emptyList()
            validateGraph("p.Pump", appSite, merged) shouldBe emptyList()
        }

        test("missing dependency matches across direct and merged fragments including location and severity") {
            val direct =
                GraphFragment(
                    provides = mapOf("p.Pump" to appSite),
                    needs = listOf(FactNeed("p.Missing", "p.Pump", appSite)),
                )
            val provider =
                GraphFragment(
                    provides = mapOf("p.Pump" to providerSite),
                    needs = listOf(FactNeed("p.Missing", "p.Pump", providerSite)),
                )
            val merged = provider.anchor(appSite)

            val expected =
                listOf(
                    GraphFinding(
                        kind = FindingKind.MISSING,
                        severity = FindingSeverity.ERROR,
                        message = "Pump needs Missing, and nothing builds it",
                        at = appSite,
                    ),
                )

            validateGraph("p.Pump", appSite, direct) shouldBe expected
            validateGraph("p.Pump", appSite, merged) shouldBe expected
        }

        test("duplicate provider matches wording and falls back to another when shadowed line is absent") {
            val first = GraphFragment(provides = mapOf("p.Pump" to appSite))
            val second = GraphFragment(provides = mapOf("p.Pump" to appOtherSite))
            val combined = first + second

            validateGraph("p.Pump", appSite, combined) shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.DUPLICATE,
                        severity = FindingSeverity.WARNING,
                        message = "Pump is provided twice; this one wins over App.kt:6",
                        at = appOtherSite,
                    ),
                )

            val anchored =
                (first + second.anchor(appSite)).copy(shadows = listOf(FactShadow("p.Pump", null, appOtherSite)))
            validateGraph("p.Pump", appSite, anchored) shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.DUPLICATE,
                        severity = FindingSeverity.WARNING,
                        message = "Pump is provided twice; this one wins over another",
                        at = appOtherSite,
                    ),
                )
        }

        test("overriding forgives merge collisions while preserving earlier shadows") {
            val a = GraphFragment(provides = mapOf("p.Pump" to appSite))
            val b = GraphFragment(provides = mapOf("p.Pump" to appOtherSite))
            val merged = a.overriding(b)

            validateGraph("p.Pump", appSite, merged) shouldBe emptyList()
        }

        test("choice branches treat shared keys as alternatives without duplicate or false cycle findings") {
            val branchA =
                GraphFragment(
                    provides = mapOf("p.Pump" to appSite),
                    needs = listOf(FactNeed("p.Pump", "p.Pump", appSite)),
                )
            val branchB = GraphFragment(provides = mapOf("p.Pump" to appOtherSite))
            val chosen = branchA.or(branchB)

            validateGraph("p.Pump", appSite, chosen) shouldBe emptyList()
        }

        test("cycle is reported as an error unless a key is missing") {
            val cyclic =
                GraphFragment(
                    provides = mapOf("p.A" to appSite, "p.B" to appOtherSite),
                    needs =
                        listOf(
                            FactNeed("p.B", "p.A", appSite),
                            FactNeed("p.A", "p.B", appOtherSite),
                        ),
                )
            validateGraph("p.A", appSite, cyclic) shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.CYCLE,
                        severity = FindingSeverity.ERROR,
                        message = "cycle A -> B -> A",
                        at = appSite,
                    ),
                )

            val missingAndCyclic = cyclic.copy(needs = cyclic.needs + FactNeed("p.Missing", "p.B", appOtherSite))
            val kinds = validateGraph("p.A", appSite, missingAndCyclic).map { it.kind }
            kinds shouldBe listOf(FindingKind.MISSING)
        }

        test("unreachable reports only subtree tops and stays silent when root is absent") {
            val withOrphans =
                GraphFragment(
                    provides = mapOf("p.Root" to appSite, "p.Audit" to appOtherSite, "p.Log" to appOtherSite),
                    needs = listOf(FactNeed("p.Log", "p.Audit", appOtherSite)),
                )
            validateGraph("p.Root", appSite, withOrphans) shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.UNREACHABLE,
                        severity = FindingSeverity.WARNING,
                        message = "nothing reaches Audit, and it is built on every start",
                        at = appOtherSite,
                    ),
                )

            validateGraph("p.MissingRoot", appSite, withOrphans) shouldBe emptyList()
        }

        test("unread fragment emits exact unread reason warning and no invented graph errors") {
            val unread = GraphFragment(unread = "probe/provider, which has no source here")

            validateGraph("p.Pump", appSite, null, unreadReason = "probe/provider, which has no source here") shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.UNREAD,
                        severity = FindingSeverity.WARNING,
                        message = "probe/provider, which has no source here",
                        at = appSite,
                    ),
                )

            validateGraph("p.Pump", appSite, unread) shouldBe
                listOf(
                    GraphFinding(
                        kind = FindingKind.UNREAD,
                        severity = FindingSeverity.WARNING,
                        message = "probe/provider, which has no source here",
                        at = appSite,
                    ),
                )
        }

        test("merged duplicate diagnostics are never emitted twice for identical fragments") {
            val provider =
                GraphFragment(
                    provides = mapOf("p.Pump" to providerSite),
                    needs = listOf(FactNeed("p.Missing", "p.Pump", providerSite)),
                )
            val result = validateGraph("p.Pump", appSite, provider.anchor(appSite))

            result.size shouldBe 1
            result.single().kind shouldBe FindingKind.MISSING
        }
    }
}
