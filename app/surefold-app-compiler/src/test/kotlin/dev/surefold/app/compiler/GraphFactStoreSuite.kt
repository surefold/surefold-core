package dev.surefold.app.compiler

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.junit.shouldContain
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Tests for the staging/committed [GraphFactStore]: input fingerprints, content hashes, reverse-edge root selection
 * (edits, additions, deletions, renames, shared/transitive providers, private declarations, changed constructors),
 * failed builds, corruption, and cache-restore fallback (spec 0325).
 */
object GraphFactStoreSuite : Suite() {
    init {
        test("missing committed state falls back safely") {
            val dir = createTempDirectory("surefold-graph-store")
            try {
                val store = GraphFactStore(dir)
                val loaded = store.loadCommitted("fp-1")
                (loaded is LoadResult.Fallback) shouldBe true
                (loaded as LoadResult.Fallback).reason shouldContain "missing"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("staging round-trips every ModuleExpr variant on commit and leaves committed untouched on abort") {
            val dir = createTempDirectory("surefold-graph-store")
            try {
                val store = GraphFactStore(dir)
                val baseSite = FactSite("app/App.kt", line = 10, column = 5, startOffset = 90)
                val altSite = FactSite("provider/P.kt", line = 4, column = 12, startOffset = 40)
                val privateKey = DeclKey(DeclKind.PROPERTY, "provider/secret", file = "provider/P.kt")
                val fnKey = DeclKey(DeclKind.FUNCTION, "provider/helper")
                val complexExpr =
                    ModuleExpr.Plus(
                        ModuleExpr.Overriding(
                            ModuleExpr.BoundTo(
                                ModuleExpr.Nodes(
                                    GraphFragment(
                                        provides = mapOf("p.Pump" to altSite),
                                        needs = listOf(FactNeed("p.Valve", "p.Pump", altSite)),
                                        shadows = listOf(FactShadow("p.Pump", baseSite, altSite)),
                                        alternatives = setOf("p.Pump"),
                                    ),
                                ),
                                "p.Wrapped",
                            ),
                            ModuleExpr.OverridingConfig(
                                ModuleExpr.Choice(
                                    listOf(
                                        ModuleExpr.Ref("provider/secret", baseSite, DeclKind.PROPERTY, "provider/P.kt"),
                                        ModuleExpr.Unread("a shape it does not know", baseSite),
                                    ),
                                ),
                                baseSite,
                            ),
                        ),
                        ModuleExpr.Ref("provider/helper", baseSite, DeclKind.FUNCTION),
                    )
                val providerFacts =
                    FileGraphFacts(
                        file = "provider/P.kt",
                        declarations =
                            mapOf(
                                privateKey to ModuleDecl(privateKey, complexExpr, altSite),
                                fnKey to ModuleDecl(fnKey, ModuleExpr.Nodes(GraphFragment()), altSite),
                            ),
                        roots = emptyList(),
                    )
                val appFacts =
                    FileGraphFacts(
                        file = "app/App.kt",
                        declarations = emptyMap(),
                        roots =
                            listOf(
                                AppRoot(
                                    name = "app.Main",
                                    rootKey = "app.Root",
                                    rootSite = baseSite,
                                    unreadSite = baseSite,
                                    expr = ModuleExpr.Ref("provider/helper", baseSite, DeclKind.FUNCTION),
                                ),
                            ),
                    )
                val hashes = mapOf("provider/P.kt" to sha256Hex("p1"), "app/App.kt" to sha256Hex("a1"))

                store.stage(
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = hashes,
                        files = mapOf("provider/P.kt" to providerFacts, "app/App.kt" to appFacts),
                    ),
                    attemptId = "attempt-1",
                )
                store.commit(attemptId = "attempt-1", expectedFingerprint = "fp-1") shouldBe true

                val loaded = store.loadCommitted("fp-1")
                (loaded is LoadResult.Ready) shouldBe true
                val snapshot = (loaded as LoadResult.Ready).snapshot
                snapshot.inputFingerprint shouldBe "fp-1"
                snapshot.sourceHashes shouldBe hashes
                snapshot.files shouldBe mapOf("provider/P.kt" to providerFacts, "app/App.kt" to appFacts)

                // A failed build writes staging, then aborts: committed state remains intact.
                val badHashes = hashes + ("app/App.kt" to sha256Hex("a2-broken"))
                store.stage(snapshot.copy(sourceHashes = badHashes, files = emptyMap()), attemptId = "attempt-fail")
                store.abortStaging(attemptId = "attempt-fail")
                Files.exists(store.stagingFileFor("attempt-fail")) shouldBe false
                val afterAbort = store.loadCommitted("fp-1") as LoadResult.Ready
                afterAbort.snapshot.sourceHashes shouldBe hashes
                afterAbort.snapshot.files shouldBe mapOf("provider/P.kt" to providerFacts, "app/App.kt" to appFacts)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("interrupted, stale, other-attempt, wrong-fingerprint, corrupt, or partial staging never overwrites A") {
            val dir = createTempDirectory("surefold-graph-store")
            try {
                val storeA = GraphFactStore(dir)
                val snapA =
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = mapOf("a.kt" to sha256Hex("A")),
                        files = mapOf("a.kt" to FileGraphFacts("a.kt", emptyMap(), emptyList())),
                    )
                storeA.stage(snapA, attemptId = "attempt-a")
                storeA.commit(attemptId = "attempt-a", expectedFingerprint = "fp-1") shouldBe true

                // Separate compiler process stages B and is interrupted before abort.
                val compilerB = GraphFactStore(dir)
                val snapB = snapA.copy(sourceHashes = mapOf("a.kt" to sha256Hex("B")))
                compilerB.stage(snapB, attemptId = "attempt-b")

                // Later Gradle process commits attempt-c with no new staging -> must NOT promote B.
                val gradleC = GraphFactStore(dir)
                gradleC.commit(attemptId = "attempt-c", expectedFingerprint = "fp-1") shouldBe false
                (gradleC.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapA

                // Wrong fingerprint for attempt-b -> rejected, A preserved.
                gradleC.commit(attemptId = "attempt-b", expectedFingerprint = "fp-other") shouldBe false
                (gradleC.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapA

                // Corrupt staging for attempt-d -> rejected, A preserved.
                val stagingD = gradleC.stagingFileFor("attempt-d")
                Files.write(stagingD, byteArrayOf(1, 2, 3))
                gradleC.commit(attemptId = "attempt-d", expectedFingerprint = "fp-1") shouldBe false
                (gradleC.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapA

                // Replaced/bit-flipped staging for attempt-e -> rejected, A preserved.
                gradleC.stage(snapB, attemptId = "attempt-e")
                val stagingE = gradleC.stagingFileFor("attempt-e")
                val bytes = stagingE.readBytes()
                bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
                stagingE.writeBytes(bytes)
                gradleC.commit(attemptId = "attempt-e", expectedFingerprint = "fp-1") shouldBe false
                (gradleC.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapA

                // Valid snapshot bytes from a live attempt-b2 copied into attempt-c's staging file -> rejected, A
                // preserved.
                compilerB.stage(snapB, attemptId = "attempt-b2")
                val stagingC = gradleC.stagingFileFor("attempt-c")
                Files.write(stagingC, compilerB.stagingFileFor("attempt-b2").readBytes())
                gradleC.commit(attemptId = "attempt-c", expectedFingerprint = "fp-1") shouldBe false
                (gradleC.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapA

                // Valid new attempt across separate compiler/Gradle store instances promotes cleanly.
                val compilerF = GraphFactStore(dir)
                compilerF.stage(snapB, attemptId = "attempt-f")
                val gradleF = GraphFactStore(dir)
                gradleF.commit(attemptId = "attempt-f", expectedFingerprint = "fp-1") shouldBe true
                (gradleF.loadCommitted("fp-1") as LoadResult.Ready).snapshot shouldBe snapB
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("input fingerprint mismatch, cache restore, and corruption fall back safely") {
            val dir = createTempDirectory("surefold-graph-store")
            try {
                val store = GraphFactStore(dir)
                val snapshot =
                    GraphSnapshot(
                        inputFingerprint = "fp-1",
                        sourceHashes = mapOf("a.kt" to sha256Hex("a")),
                        files = mapOf("a.kt" to FileGraphFacts("a.kt", emptyMap(), emptyList())),
                    )
                store.stage(snapshot, attemptId = "fp-test")
                store.commit(attemptId = "fp-test", expectedFingerprint = "fp-1") shouldBe true

                val wrongFp = store.loadCommitted("fp-2")
                (wrongFp is LoadResult.Fallback) shouldBe true
                (wrongFp as LoadResult.Fallback).reason shouldContain "fingerprint"

                val cached = store.loadCommitted("fp-1", restoredFromCache = true)
                (cached is LoadResult.Fallback) shouldBe true
                (cached as LoadResult.Fallback).reason shouldContain "cache"

                // Corrupt one byte of the committed payload -> checksum catches it without throwing.
                val committedPath = dir.resolve("committed/committed.bin")
                val bytes = committedPath.readBytes()
                bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
                committedPath.writeBytes(bytes)
                val corrupt = store.loadCommitted("fp-1")
                (corrupt is LoadResult.Fallback) shouldBe true
                (corrupt as LoadResult.Fallback).reason shouldContain "corrupt"

                // Truncated file -> safe fallback.
                committedPath.writeBytes(bytes.copyOf(4))
                (store.loadCommitted("fp-1") is LoadResult.Fallback) shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("reverse selection finds shared and transitive roots while skipping unrelated and other private files") {
            val leaf = DeclKey(DeclKind.PROPERTY, "p/leaf")
            val mid = DeclKey(DeclKind.PROPERTY, "p/mid")
            val privOne = DeclKey(DeclKind.PROPERTY, "p/secret", file = "p/One.kt")
            val privTwo = DeclKey(DeclKind.PROPERTY, "p/secret", file = "p/Two.kt")
            val pubOne = DeclKey(DeclKind.PROPERTY, "p/one")
            val pubTwo = DeclKey(DeclKind.PROPERTY, "p/two")
            val site = FactSite("x.kt", 1, 1)

            val snapshot =
                GraphSnapshot(
                    inputFingerprint = "fp-1",
                    sourceHashes = emptyMap(),
                    files =
                        mapOf(
                            "p/Leaf.kt" to
                                FileGraphFacts(
                                    "p/Leaf.kt",
                                    mapOf(leaf to ModuleDecl(leaf, ModuleExpr.Nodes(nodes("t.Leaf")), site)),
                                    emptyList(),
                                ),
                            "p/Mid.kt" to
                                FileGraphFacts(
                                    "p/Mid.kt",
                                    mapOf(mid to ModuleDecl(mid, ModuleExpr.Ref("p/leaf", site), site)),
                                    emptyList(),
                                ),
                            "p/One.kt" to
                                FileGraphFacts(
                                    "p/One.kt",
                                    mapOf(
                                        privOne to ModuleDecl(privOne, ModuleExpr.Nodes(nodes("t.One")), site),
                                        pubOne to
                                            ModuleDecl(
                                                pubOne,
                                                ModuleExpr.Ref("p/secret", site, DeclKind.PROPERTY, "p/One.kt"),
                                                site,
                                            ),
                                    ),
                                    emptyList(),
                                ),
                            "p/Two.kt" to
                                FileGraphFacts(
                                    "p/Two.kt",
                                    mapOf(
                                        privTwo to ModuleDecl(privTwo, ModuleExpr.Nodes(nodes("t.Two")), site),
                                        pubTwo to
                                            ModuleDecl(
                                                pubTwo,
                                                ModuleExpr.Ref("p/secret", site, DeclKind.PROPERTY, "p/Two.kt"),
                                                site,
                                            ),
                                    ),
                                    emptyList(),
                                ),
                            "app/A.kt" to rootFile("app/A.kt", "app.A", "t.A", ModuleExpr.Ref("p/mid", site)),
                            "app/B.kt" to rootFile("app/B.kt", "app.B", "t.B", ModuleExpr.Ref("p/leaf", site)),
                            "app/One.kt" to rootFile("app/One.kt", "app.One", "t.One", ModuleExpr.Ref("p/one", site)),
                            "app/Two.kt" to rootFile("app/Two.kt", "app.Two", "t.Two", ModuleExpr.Ref("p/two", site)),
                            "app/Unrelated.kt" to
                                rootFile("app/Unrelated.kt", "app.Unrelated", "t.U", ModuleExpr.Nodes(nodes("t.U"))),
                        ),
                )

            snapshot.affectedRoots(changedFiles = setOf("p/Leaf.kt")).map { it.name }.sorted() shouldBe
                listOf("app.A", "app.B")
            snapshot.affectedRoots(changedFiles = setOf("p/One.kt")).map { it.name }.sorted() shouldBe listOf("app.One")
            snapshot.affectedRoots(changedFiles = setOf("app/Other.kt")) shouldBe emptyList()
            snapshot
                .affectedRoots(changedFiles = emptySet(), changedTypes = setOf("t.Leaf"))
                .map { it.name }
                .sorted() shouldBe listOf("app.A", "app.B")
        }

        test("detects edits, additions, deletions, and renames and merges staged facts over committed") {
            val site = FactSite("x.kt", 1, 1)
            val oldKey = DeclKey(DeclKind.PROPERTY, "p/old")
            val committed =
                GraphSnapshot(
                    inputFingerprint = "fp-1",
                    sourceHashes =
                        mapOf(
                            "p/Old.kt" to sha256Hex("old"),
                            "p/Keep.kt" to sha256Hex("keep"),
                            "app/A.kt" to sha256Hex("app"),
                        ),
                    files =
                        mapOf(
                            "p/Old.kt" to
                                FileGraphFacts(
                                    "p/Old.kt",
                                    mapOf(oldKey to ModuleDecl(oldKey, ModuleExpr.Nodes(nodes("t.Old")), site)),
                                    emptyList(),
                                ),
                            "p/Keep.kt" to FileGraphFacts("p/Keep.kt", emptyMap(), emptyList()),
                            "app/A.kt" to rootFile("app/A.kt", "app.A", "t.A", ModuleExpr.Ref("p/old", site)),
                        ),
                )

            val currentHashes =
                mapOf(
                    "p/Keep.kt" to sha256Hex("keep"),
                    "p/New.kt" to sha256Hex("old"),
                    "app/A.kt" to sha256Hex("app-edited"),
                )
            val diff = committed.diffSources(currentHashes)
            diff.edited shouldBe setOf("app/A.kt")
            diff.added shouldBe setOf("p/New.kt")
            diff.deleted shouldBe setOf("p/Old.kt")
            diff.allChanged shouldBe setOf("app/A.kt", "p/New.kt", "p/Old.kt")

            val staged =
                mapOf(
                    "p/New.kt" to FileGraphFacts("p/New.kt", emptyMap(), emptyList()),
                    "app/A.kt" to committed.files.getValue("app/A.kt"),
                )
            val merged = committed.merge(stagedFiles = staged, deletedFiles = diff.deleted)
            merged.containsKey("p/Old.kt") shouldBe false
            merged.containsKey("p/New.kt") shouldBe true
            merged.containsKey("p/Keep.kt") shouldBe true
        }

        test("reverse selection retains surviving roots across deletion, rename, removal, replacement, and private") {
            val site = FactSite("x.kt", 1, 1)
            val leaf = DeclKey(DeclKind.PROPERTY, "p/leaf")
            val mid = DeclKey(DeclKind.PROPERTY, "p/mid")
            val privOne = DeclKey(DeclKind.PROPERTY, "p/secret", file = "p/One.kt")
            val privTwo = DeclKey(DeclKind.PROPERTY, "p/secret", file = "p/Two.kt")
            val pubOne = DeclKey(DeclKind.PROPERTY, "p/one")
            val pubTwo = DeclKey(DeclKind.PROPERTY, "p/two")

            val previous =
                GraphSnapshot(
                    inputFingerprint = "fp-1",
                    sourceHashes = emptyMap(),
                    files =
                        mapOf(
                            "p/Leaf.kt" to
                                FileGraphFacts(
                                    "p/Leaf.kt",
                                    mapOf(leaf to ModuleDecl(leaf, ModuleExpr.Nodes(nodes("t.Leaf")), site)),
                                    emptyList(),
                                ),
                            "p/Mid.kt" to
                                FileGraphFacts(
                                    "p/Mid.kt",
                                    mapOf(mid to ModuleDecl(mid, ModuleExpr.Ref("p/leaf", site), site)),
                                    emptyList(),
                                ),
                            "p/One.kt" to
                                FileGraphFacts(
                                    "p/One.kt",
                                    mapOf(
                                        privOne to ModuleDecl(privOne, ModuleExpr.Nodes(nodes("t.One")), site),
                                        pubOne to
                                            ModuleDecl(
                                                pubOne,
                                                ModuleExpr.Ref("p/secret", site, DeclKind.PROPERTY, "p/One.kt"),
                                                site,
                                            ),
                                    ),
                                    emptyList(),
                                ),
                            "p/Two.kt" to
                                FileGraphFacts(
                                    "p/Two.kt",
                                    mapOf(
                                        privTwo to ModuleDecl(privTwo, ModuleExpr.Nodes(nodes("t.Two")), site),
                                        pubTwo to
                                            ModuleDecl(
                                                pubTwo,
                                                ModuleExpr.Ref("p/secret", site, DeclKind.PROPERTY, "p/Two.kt"),
                                                site,
                                            ),
                                    ),
                                    emptyList(),
                                ),
                            "app/App.kt" to rootFile("app/App.kt", "app.App", "t.App", ModuleExpr.Ref("p/mid", site)),
                            "app/One.kt" to rootFile("app/One.kt", "app.One", "t.One", ModuleExpr.Ref("p/one", site)),
                            "app/Two.kt" to rootFile("app/Two.kt", "app.Two", "t.Two", ModuleExpr.Ref("p/two", site)),
                        ),
                )

            // Deletion: Leaf.kt removed while App -> Mid -> Leaf remains.
            val afterDelete =
                previous.copy(files = previous.merge(stagedFiles = emptyMap(), deletedFiles = setOf("p/Leaf.kt")))
            afterDelete.affectedRoots(changedFiles = setOf("p/Leaf.kt"), previous = previous).map { it.name } shouldBe
                listOf("app.App")

            // Rename: Leaf.kt renamed to LeafRenamed.kt.
            val renamedLeaf =
                FileGraphFacts(
                    "p/LeafRenamed.kt",
                    mapOf(leaf to ModuleDecl(leaf, ModuleExpr.Nodes(nodes("t.Leaf")), site)),
                    emptyList(),
                )
            val afterRename =
                previous.copy(
                    files =
                        previous.merge(
                            stagedFiles = mapOf("p/LeafRenamed.kt" to renamedLeaf),
                            deletedFiles = setOf("p/Leaf.kt"),
                        ),
                )
            afterRename.affectedRoots(changedFiles = setOf("p/Leaf.kt", "p/LeafRenamed.kt"), previous = previous).map {
                it.name
            } shouldBe listOf("app.App")

            // Declaration removal inside Leaf.kt: file still exists but `p/leaf` is gone.
            val emptyLeaf = FileGraphFacts("p/Leaf.kt", emptyMap(), emptyList())
            val afterRemoval = previous.copy(files = previous.files + ("p/Leaf.kt" to emptyLeaf))
            afterRemoval.affectedRoots(changedFiles = setOf("p/Leaf.kt"), previous = previous).map { it.name } shouldBe
                listOf("app.App")

            // Private declaration removal in One.kt selects app.One only, never app.Two.
            val oneWithoutSecret =
                FileGraphFacts(
                    "p/One.kt",
                    mapOf(
                        pubOne to
                            ModuleDecl(
                                pubOne,
                                ModuleExpr.Ref("p/secret", site, DeclKind.PROPERTY, "p/One.kt"),
                                site,
                            ),
                    ),
                    emptyList(),
                )
            val afterPrivateEdit = previous.copy(files = previous.files + ("p/One.kt" to oneWithoutSecret))
            afterPrivateEdit.affectedRoots(changedFiles = setOf("p/One.kt"), previous = previous).map {
                it.name
            } shouldBe listOf("app.One")

            // Replacing deleted provider reference in App.kt returns ONLY the current AppRoot object (not old + new).
            val newRoot =
                AppRoot(
                    name = "app.App",
                    rootKey = "t.App",
                    rootSite = FactSite("app/App.kt", 1, 1),
                    unreadSite = FactSite("app/App.kt", 1, 1),
                    expr = ModuleExpr.Nodes(nodes("t.App")),
                )
            val afterReplace =
                previous.copy(
                    files =
                        previous.merge(
                            stagedFiles =
                                mapOf("app/App.kt" to FileGraphFacts("app/App.kt", emptyMap(), listOf(newRoot))),
                            deletedFiles = setOf("p/Leaf.kt"),
                        ),
                )
            afterReplace.affectedRoots(changedFiles = setOf("p/Leaf.kt", "app/App.kt"), previous = previous) shouldBe
                listOf(newRoot)

            // Moved root: app.App moved from app/App.kt to app/MovedApp.kt returns only the moved current AppRoot.
            val movedRoot =
                newRoot.copy(
                    rootSite = FactSite("app/MovedApp.kt", 2, 1),
                    unreadSite = FactSite("app/MovedApp.kt", 2, 1),
                )
            val afterMove =
                previous.copy(
                    files =
                        previous.merge(
                            stagedFiles =
                                mapOf(
                                    "app/MovedApp.kt" to
                                        FileGraphFacts("app/MovedApp.kt", emptyMap(), listOf(movedRoot)),
                                ),
                            deletedFiles = setOf("app/App.kt"),
                        ),
                )
            afterMove.affectedRoots(changedFiles = setOf("app/App.kt", "app/MovedApp.kt"), previous = previous) shouldBe
                listOf(movedRoot)

            // Removed root: app.App deleted returns empty list (does not resurrect old AppRoot).
            val afterRemoveRoot =
                previous.copy(files = previous.merge(stagedFiles = emptyMap(), deletedFiles = setOf("app/App.kt")))
            afterRemoveRoot.affectedRoots(changedFiles = setOf("app/App.kt"), previous = previous) shouldBe emptyList()
        }
    }
}

private fun nodes(provided: String): GraphFragment = GraphFragment(provides = mapOf(provided to FactSite("x.kt", 1, 1)))

private fun rootFile(file: String, name: String, rootKey: String, expr: ModuleExpr): FileGraphFacts =
    FileGraphFacts(
        file = file,
        declarations = emptyMap(),
        roots = listOf(AppRoot(name, rootKey, FactSite(file, 1, 1), FactSite(file, 1, 1), expr)),
    )
