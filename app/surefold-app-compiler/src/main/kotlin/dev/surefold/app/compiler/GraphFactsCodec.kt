package dev.surefold.app.compiler

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.HexFormat

private const val MAGIC: Int = 0x53463332 // "SF32"
private const val FORMAT_VERSION: Int = 1

private const val EXPR_NODES: Byte = 1
private const val EXPR_REF: Byte = 2
private const val EXPR_PLUS: Byte = 3
private const val EXPR_OVERRIDING: Byte = 4
private const val EXPR_OVERRIDING_CONFIG: Byte = 5
private const val EXPR_CHOICE: Byte = 6
private const val EXPR_BOUND_TO: Byte = 7
private const val EXPR_UNREAD: Byte = 8

internal fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

internal fun sha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal data class DecodedSnapshot(val snapshot: GraphSnapshot, val attemptId: String?)

internal fun encodeSnapshot(snapshot: GraphSnapshot, attemptId: String? = null): ByteArray {
    val payload = ByteArrayOutputStream()
    DataOutputStream(payload).use { out ->
        out.writeUTF(snapshot.inputFingerprint)
        out.writeNullableUtf(attemptId)
        out.writeInt(snapshot.sourceHashes.size)
        snapshot.sourceHashes.toSortedMap().forEach { (path, hash) ->
            out.writeUTF(path)
            out.writeUTF(hash)
        }
        out.writeInt(snapshot.files.size)
        snapshot.files.toSortedMap().forEach { (_, facts) -> writeFileFacts(out, facts) }
        out.writeInt(snapshot.deferredRoots.size)
        snapshot.deferredRoots.toSortedSet().forEach(out::writeUTF)
    }
    val payloadBytes = payload.toByteArray()
    val checksum = sha256Hex(payloadBytes)
    val frame = ByteArrayOutputStream()
    DataOutputStream(frame).use { out ->
        out.writeInt(MAGIC)
        out.writeInt(FORMAT_VERSION)
        out.writeUTF(checksum)
        out.writeInt(payloadBytes.size)
        out.write(payloadBytes)
    }
    return frame.toByteArray()
}

internal fun decodeSnapshot(bytes: ByteArray): LoadResult =
    when (val result = decodeWithAttempt(bytes)) {
        is DecodeResult.Ok -> LoadResult.Ready(result.decoded.snapshot)
        is DecodeResult.Bad -> LoadResult.Fallback(result.reason)
    }

internal sealed interface DecodeResult {
    data class Ok(val decoded: DecodedSnapshot) : DecodeResult

    data class Bad(val reason: String) : DecodeResult
}

internal fun decodeWithAttempt(bytes: ByteArray): DecodeResult =
    try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) return DecodeResult.Bad("corrupt committed state: bad magic")
            val version = input.readInt()
            if (version != FORMAT_VERSION) {
                return DecodeResult.Bad("corrupt committed state: unsupported version $version")
            }
            val expectedChecksum = input.readUTF()
            val length = input.readInt()
            if (length < 0 || length != input.available()) {
                return DecodeResult.Bad("corrupt committed state: invalid payload length")
            }
            val payload = ByteArray(length)
            input.readFully(payload)
            if (sha256Hex(payload) != expectedChecksum) {
                return DecodeResult.Bad("corrupt committed state: checksum mismatch")
            }
            DecodeResult.Ok(readPayload(payload))
        }
    } catch (_: Exception) {
        DecodeResult.Bad("corrupt committed state: unreadable binary format")
    }

private fun readPayload(payload: ByteArray): DecodedSnapshot =
    DataInputStream(ByteArrayInputStream(payload)).use { input ->
        val fingerprint = input.readUTF()
        val attemptId = input.readNullableUtf()
        val hashes = linkedMapOf<String, String>()
        repeat(input.readInt()) { hashes[input.readUTF()] = input.readUTF() }
        val files = linkedMapOf<String, FileGraphFacts>()
        repeat(input.readInt()) {
            val facts = readFileFacts(input)
            files[facts.file] = facts
        }
        val deferredRoots = LinkedHashSet<String>().apply { repeat(input.readInt()) { add(input.readUTF()) } }
        DecodedSnapshot(
            snapshot =
                GraphSnapshot(
                    inputFingerprint = fingerprint,
                    sourceHashes = hashes,
                    files = files,
                    deferredRoots = deferredRoots,
                ),
            attemptId = attemptId,
        )
    }

private fun writeFileFacts(out: DataOutputStream, facts: FileGraphFacts) {
    out.writeUTF(facts.file)
    out.writeInt(facts.declarations.size)
    facts.declarations.forEach { (key, decl) ->
        writeDeclKey(out, key)
        writeSite(out, decl.at)
        writeExpr(out, decl.expr)
    }
    out.writeInt(facts.roots.size)
    facts.roots.forEach { root ->
        out.writeUTF(root.name)
        out.writeNullableUtf(root.rootKey)
        writeSite(out, root.rootSite)
        writeSite(out, root.unreadSite)
        writeExpr(out, root.expr)
        out.writeInt(root.suppressed.size)
        root.suppressed.toSortedSet().forEach(out::writeUTF)
    }
}

private fun readFileFacts(input: DataInputStream): FileGraphFacts {
    val file = input.readUTF()
    val decls = linkedMapOf<DeclKey, ModuleDecl>()
    repeat(input.readInt()) {
        val key = readDeclKey(input)
        val at = readSite(input)
        val expr = readExpr(input)
        decls[key] = ModuleDecl(key, expr, at)
    }
    val roots =
        List(input.readInt()) {
            AppRoot(
                name = input.readUTF(),
                rootKey = input.readNullableUtf(),
                rootSite = readSite(input),
                unreadSite = readSite(input),
                expr = readExpr(input),
                suppressed = LinkedHashSet<String>().apply { repeat(input.readInt()) { add(input.readUTF()) } },
            )
        }
    return FileGraphFacts(file = file, declarations = decls, roots = roots)
}

private fun writeDeclKey(out: DataOutputStream, key: DeclKey) {
    out.writeUTF(key.kind.name)
    out.writeUTF(key.callableId)
    out.writeNullableUtf(key.file)
}

private fun readDeclKey(input: DataInputStream): DeclKey =
    DeclKey(
        kind = DeclKind.valueOf(input.readUTF()),
        callableId = input.readUTF(),
        file = input.readNullableUtf(),
    )

private fun writeSite(out: DataOutputStream, site: FactSite) {
    out.writeUTF(site.file)
    out.writeNullableInt(site.line)
    out.writeNullableInt(site.column)
    out.writeNullableInt(site.startOffset)
}

private fun readSite(input: DataInputStream): FactSite =
    FactSite(
        file = input.readUTF(),
        line = input.readNullableInt(),
        column = input.readNullableInt(),
        startOffset = input.readNullableInt(),
    )

private fun writeFragment(out: DataOutputStream, fragment: GraphFragment) {
    out.writeInt(fragment.provides.size)
    fragment.provides.forEach { (key, site) ->
        out.writeUTF(key)
        out.writeBoolean(site != null)
        if (site != null) writeSite(out, site)
    }
    out.writeInt(fragment.needs.size)
    fragment.needs.forEach { need ->
        out.writeUTF(need.key)
        out.writeUTF(need.by)
        out.writeBoolean(need.at != null)
        if (need.at != null) writeSite(out, need.at)
    }
    out.writeInt(fragment.shadows.size)
    fragment.shadows.forEach { shadow ->
        out.writeUTF(shadow.key)
        out.writeBoolean(shadow.shadowed != null)
        if (shadow.shadowed != null) writeSite(out, shadow.shadowed)
        out.writeBoolean(shadow.wins != null)
        if (shadow.wins != null) writeSite(out, shadow.wins)
    }
    out.writeInt(fragment.alternatives.size)
    fragment.alternatives.forEach(out::writeUTF)
    out.writeNullableUtf(fragment.unread)
}

private fun readFragment(input: DataInputStream): GraphFragment {
    val provides = linkedMapOf<String, FactSite?>()
    repeat(input.readInt()) { provides[input.readUTF()] = if (input.readBoolean()) readSite(input) else null }
    val needs =
        List(input.readInt()) {
            FactNeed(input.readUTF(), input.readUTF(), if (input.readBoolean()) readSite(input) else null)
        }
    val shadows =
        List(input.readInt()) {
            FactShadow(
                input.readUTF(),
                if (input.readBoolean()) readSite(input) else null,
                if (input.readBoolean()) readSite(input) else null,
            )
        }
    val alternatives = LinkedHashSet<String>()
    repeat(input.readInt()) { alternatives += input.readUTF() }
    val unread = input.readNullableUtf()
    return GraphFragment(provides, needs, shadows, alternatives, unread)
}

private fun writeExpr(out: DataOutputStream, expr: ModuleExpr) {
    when (expr) {
        is ModuleExpr.Nodes -> {
            out.writeByte(EXPR_NODES.toInt())
            writeFragment(out, expr.fragment)
        }

        is ModuleExpr.Ref -> {
            out.writeByte(EXPR_REF.toInt())
            out.writeUTF(expr.callableId)
            writeSite(out, expr.at)
            out.writeUTF(expr.kind.name)
            out.writeNullableUtf(expr.file)
        }

        is ModuleExpr.Plus -> {
            out.writeByte(EXPR_PLUS.toInt())
            writeExpr(out, expr.left)
            writeExpr(out, expr.right)
        }

        is ModuleExpr.Overriding -> {
            out.writeByte(EXPR_OVERRIDING.toInt())
            writeExpr(out, expr.left)
            writeExpr(out, expr.right)
        }

        is ModuleExpr.OverridingConfig -> {
            out.writeByte(EXPR_OVERRIDING_CONFIG.toInt())
            writeExpr(out, expr.left)
            writeSite(out, expr.at)
        }

        is ModuleExpr.Choice -> {
            out.writeByte(EXPR_CHOICE.toInt())
            out.writeInt(expr.branches.size)
            expr.branches.forEach { writeExpr(out, it) }
        }

        is ModuleExpr.BoundTo -> {
            out.writeByte(EXPR_BOUND_TO.toInt())
            writeExpr(out, expr.left)
            out.writeUTF(expr.key)
        }

        is ModuleExpr.Unread -> {
            out.writeByte(EXPR_UNREAD.toInt())
            out.writeUTF(expr.reason)
            writeSite(out, expr.at)
        }
    }
}

private fun readExpr(input: DataInputStream): ModuleExpr =
    when (val tag = input.readByte()) {
        EXPR_NODES -> ModuleExpr.Nodes(readFragment(input))

        EXPR_REF ->
            ModuleExpr.Ref(
                input.readUTF(),
                readSite(input),
                DeclKind.valueOf(input.readUTF()),
                input.readNullableUtf(),
            )

        EXPR_PLUS -> ModuleExpr.Plus(readExpr(input), readExpr(input))

        EXPR_OVERRIDING -> ModuleExpr.Overriding(readExpr(input), readExpr(input))

        EXPR_OVERRIDING_CONFIG -> ModuleExpr.OverridingConfig(readExpr(input), readSite(input))

        EXPR_CHOICE -> ModuleExpr.Choice(List(input.readInt()) { readExpr(input) })

        EXPR_BOUND_TO -> ModuleExpr.BoundTo(readExpr(input), input.readUTF())

        EXPR_UNREAD -> ModuleExpr.Unread(input.readUTF(), readSite(input))

        else -> error("unknown expr tag $tag")
    }

private fun DataOutputStream.writeNullableUtf(value: String?) {
    writeBoolean(value != null)
    if (value != null) writeUTF(value)
}

private fun DataInputStream.readNullableUtf(): String? = if (readBoolean()) readUTF() else null

private fun DataOutputStream.writeNullableInt(value: Int?) {
    writeBoolean(value != null)
    if (value != null) writeInt(value)
}

private fun DataInputStream.readNullableInt(): Int? = if (readBoolean()) readInt() else null
