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
                )
                store.commit() shouldBe true

                val loaded = store.loadCommitted("fp-1")
                (loaded is LoadResult.Ready) shouldBe true
                val snapshot = (loaded as LoadResult.Ready).snapshot
                snapshot.inputFingerprint shouldBe "fp-1"
                snapshot.sourceHashes shouldBe hashes
                snapshot.files shouldBe mapOf("provider/P.kt" to providerFacts, "app/App.kt" to appFacts)

                // A failed build writes staging, then aborts: committed state remains intact.
                val badHashes = hashes + ("app/App.kt" to sha256Hex("a2-broken"))
                store.stage(snapshot.copy(sourceHashes = badHashes, files = emptyMap()))
                store.abortStaging()
                Files.exists(dir.resolve("staging.bin")) shouldBe false
                val afterAbort = store.loadCommitted("fp-1") as LoadResult.Ready
                afterAbort.snapshot.sourceHashes shouldBe hashes
                afterAbort.snapshot.files shouldBe mapOf("provider/P.kt" to providerFacts, "app/App.kt" to appFacts)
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
                store.stage(snapshot)
                store.commit() shouldBe true

                val wrongFp = store.loadCommitted("fp-2")
                (wrongFp is LoadResult.Fallback) shouldBe true
                (wrongFp as LoadResult.Fallback).reason shouldContain "fingerprint"

                val cached = store.loadCommitted("fp-1", restoredFromCache = true)
                (cached is LoadResult.Fallback) shouldBe true
                (cached as LoadResult.Fallback).reason shouldContain "cache"

                // Corrupt one byte of the committed payload -> checksum catches it without throwing.
                val committedPath = dir.resolve("committed.bin")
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
    }
}

private fun nodes(provided: String): GraphFragment = GraphFragment(provides = mapOf(provided to FactSite("x.kt", 1, 1)))

private fun rootFile(file: String, name: String, rootKey: String, expr: ModuleExpr): FileGraphFacts =
    FileGraphFacts(
        file = file,
        declarations = emptyMap(),
        roots = listOf(AppRoot(name, rootKey, FactSite(file, 1, 1), FactSite(file, 1, 1), expr)),
    )
