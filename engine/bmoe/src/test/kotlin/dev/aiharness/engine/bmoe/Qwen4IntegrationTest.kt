package dev.aiharness.engine.bmoe

import dev.aiharness.core.engine.BoundedTextBudget
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Qwen4IntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val names = Qwen4Model.shards.map { it.name }
    private val texts = listOf("first", "second")

    private fun fixture(): Pair<File, VerifiedModelPair> {
        val root = temp.newFolder()
        val parts = names.zip(texts).map { (name, text) ->
            val src = temp.newFile().apply { writeText(text) }
            ModelShard(name, src.length(), sha256(src))
        }
        return root to VerifiedModelPair("pair", parts)
    }

    private fun sources() = names.zip(texts).map { (name, text) ->
        VerifiedModelPair.Source(name, text.length.toLong()) { ByteArrayInputStream(text.toByteArray()) }
    }

    @Test fun importPublishesOnlyAfterBothCompleteAndDeleteRemovesTheGroup() {
        val (root, pair) = fixture()
        val inputs = sources().map { source -> source.copy(open = {
            assertNull(pair.ready(root))
            source.open()
        }) }
        val result = pair.import(root, inputs.reversed(), 0) {}
        assertEquals(result, pair.ready(root))
        assertEquals(names[0], pair.requireFirst(root, result.first).first.name)
        assertThrows(IllegalArgumentException::class.java) { pair.requireFirst(root, File(result.first.parent, names[1])) }
        pair.verify(result) {}
        assertTrue(pair.delete(root, result.first))
        assertNull(pair.ready(root))
        assertTrue(root.list().orEmpty().isEmpty())
    }

    @Test fun missingMixedOrMisreportedShardsDoNotOpenAnySource() {
        val (root, pair) = fixture()
        val (a, b) = sources().map { it.copy(open = { error("must not open invalid selection") }) }
        assertThrows(IllegalArgumentException::class.java) { pair.import(root, listOf(a), 0) {} }
        assertThrows(IllegalArgumentException::class.java) { pair.import(root, listOf(a, a), 0) {} }
        assertThrows(IllegalArgumentException::class.java) { pair.import(root, listOf(a, b.copy(name = "other.gguf")), 0) {} }
        assertThrows(IllegalArgumentException::class.java) { pair.import(root, listOf(a, b.copy(reportedBytes = 99)), 0) {} }
        assertNull(pair.ready(root))
    }

    @Test fun badDigestShortAndOversizedStreamsDoNotLeaveHalfAnImport() {
        val (root, pair) = fixture()
        val (a, b) = sources()
        listOf("XXXXXX", "short", "too many bytes").forEach { text ->
            val bad = b.copy(open = { ByteArrayInputStream(text.toByteArray()) })
            assertThrows(IllegalStateException::class.java) { pair.import(root, listOf(a, bad), 0) {} }
            assertNull(pair.ready(root))
            assertTrue(root.list().orEmpty().isEmpty())
        }
    }

    @Test fun cancellationAfterCopyingFirstShardRemovesStaging() {
        val (root, pair) = fixture()
        val (a, b) = sources()
        val cancel = b.copy(open = { throw CancellationException("cancel after first") })
        assertThrows(CancellationException::class.java) { pair.import(root, listOf(a, cancel), 0) {} }
        assertNull(pair.ready(root))
        assertTrue(root.list().orEmpty().isEmpty())
    }

    @Test fun nextImportRecoversOnlyRecognizedAbandonedStages() {
        val (root, pair) = fixture()
        val interrupted = File(root, ".qwen4-import-42").apply { mkdir() }
        File(interrupted, names[0]).writeText("incomplete")
        val trash = File(root, ".qwen4-delete-43")
        File(trash, "group").apply { mkdirs(); File(this, names[1]).writeText("old") }
        val unknown = File(root, ".qwen4-import-44").apply { mkdir() }
        val unrelated = File(unknown, "other.txt").apply { writeText("untouched") }
        assertNull(pair.ready(root))
        assertEquals(pair.import(root, sources(), 0) {}, pair.ready(root))
        assertFalse(interrupted.exists())
        assertFalse(trash.exists())
        assertEquals("untouched", unrelated.readText())
    }

    @Test fun duplicateConflictAndInsufficientSpaceNeverReplaceAnExistingFile() {
        val (root, pair) = fixture()
        assertThrows(IllegalStateException::class.java) { pair.import(root, sources(), Long.MAX_VALUE / 2) {} }
        val loose = File(root, names[1]).apply { writeText("untouched") }
        assertThrows(IllegalStateException::class.java) { pair.import(root, sources(), 0) {} }
        assertEquals("untouched", loose.readText())
        assertTrue(loose.delete())
        val published = pair.import(root, sources(), 0) {}
        assertThrows(IllegalStateException::class.java) { pair.import(root, sources(), 0) {} }
        assertEquals(published, pair.ready(root))
    }

    @Test fun missingOrEditedSecondShardInvalidatesTheReceiptAndFirstSelection() {
        val (root, pair) = fixture()
        val identity = pair.import(root, sources(), 0) {}
        File(identity.first.parent, names[1]).apply { writeText("XXXXXX"); setLastModified(10_000) }
        assertNull(pair.ready(root))
        assertThrows(IllegalStateException::class.java) { pair.verify(identity) {} }
        assertThrows(IllegalArgumentException::class.java) { pair.requireFirst(root, identity.first) }
        assertTrue(File(identity.first.parent, names[1]).delete())
        assertNull(pair.ready(root))
        assertTrue(pair.delete(root, identity.first))
    }

    @Test fun missingShardStaysManageableCannotLaunchAndCanBeReimported() {
        val (root, pair) = fixture()
        val sourceDir = temp.newFolder()
        val originals = names.zip(texts).map { (name, text) -> File(sourceDir, name).apply { writeText(text) } }
        val inputs = originals.map { file -> VerifiedModelPair.Source(file.name, file.length()) { file.inputStream() } }
        val first = pair.import(root, inputs, 0) {}.first
        assertTrue(File(first.parentFile, names[1]).delete())
        assertEquals(VerifiedModelPair.Published(first, ready = false), pair.published(root))
        assertNull(pair.ready(root))
        assertThrows(IllegalArgumentException::class.java) { BmoePlanner.resolveLaunch(root, first, false, pair) }
        assertTrue(pair.delete(root, first))
        assertNull(pair.published(root))
        assertFalse(first.exists())
        assertEquals(first, pair.import(root, inputs, 0) {}.first)
        assertEquals(VerifiedModelPair.Published(first, ready = true), pair.published(root))
        assertEquals(BmoeProfile.QWEN4_35B, BmoePlanner.resolveLaunch(root, first, false, pair).profile)
        assertEquals(texts, originals.map { it.readText() })
    }

    // Complete v3 header and tensor directory, with one scalar F32 value.
    private fun gguf(arch: String, order: ByteOrder = ByteOrder.LITTLE_ENDIAN, duplicate: Boolean = false): ByteArray {
        val b = ByteBuffer.allocate(4096).order(order)
        fun text(s: String) { val bytes = s.toByteArray(); b.putLong(bytes.size.toLong()).put(bytes) }
        fun architecture() { text("general.architecture"); b.putInt(8); text(arch) }
        b.put("GGUF".toByteArray()).putInt(3).putLong(1).putLong(if (duplicate) 4 else 3)
        architecture()
        text("general.alignment"); b.putInt(4).putInt(32)
        text("tokenizer.ggml.tokens"); b.putInt(9).putInt(8).putLong(2); text(""); text("汉字")
        if (duplicate) architecture()
        text("test.weight"); b.putInt(1).putLong(1).putInt(0).putLong(0)
        while (b.position() % 32 != 0) b.put(0.toByte())
        b.putFloat(0f)
        return b.array().copyOf(b.position())
    }

    @Test fun managerBoundaryRejectsLooseFirstSecondVariantRenamedQwen4AndLegacy() {
        val root = temp.newFolder()
        val renamed = File(root, "Qwen3.6-35B-A3B-renamed.gguf")
        renamed.writeBytes(gguf("qwen4exp"))
        assertEquals(GgufModelKind.QWEN4, Qwen4Model.classification(renamed))
        assertThrows(IllegalArgumentException::class.java) { Qwen4Model.requireOther(renamed) }
        for (invalid in names.map { File(root, it) } + listOf(File(root, "qwen-4-35B-A3B-Q4_K.gguf"), renamed)) {
            assertThrows(IllegalArgumentException::class.java) { BmoePlanner.resolveLaunch(root, invalid, false) }
            assertThrows(IllegalArgumentException::class.java) { BmoePlanner.resolveLaunch(root, invalid, true) }
        }
        // resolveLaunch 拒绝已退役的 qwen35moe 架构。
        val legacy = File(root, "Qwen3.6-35B-A3B-Uncensored-HauhauCS-Aggressive-IQ4_NL.gguf").apply {
            writeBytes(gguf("qwen35moe"))
        }
        assertEquals(GgufModelKind.OTHER, Qwen4Model.classification(legacy))
        for (share in listOf(false, true)) {
            assertThrows(IllegalArgumentException::class.java) { BmoePlanner.resolveLaunch(root, legacy, share) }
        }
    }

    @Test fun otherArchitecturesWithValidMetadataRemainEligible() {
        val file = temp.newFile("other.gguf")
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            file.writeBytes(gguf("llama", order))
            assertEquals(GgufModelKind.OTHER, Qwen4Model.classification(file))
            Qwen4Model.requireOther(file)
        }
    }

    @Test fun unreadableMalformedAndOverBudgetGgufsAreNotLegacy() {
        val root = temp.newFolder()
        val file = File(root, "Qwen3.6-35B-A3B.gguf")
        fun blocked(label: String) {
            assertEquals(label, GgufModelKind.UNVERIFIED, Qwen4Model.classification(file))
            assertThrows(IllegalArgumentException::class.java) { Qwen4Model.requireOther(file) }
            for (share in listOf(false, true)) {
                assertThrows(IllegalArgumentException::class.java) { BmoePlanner.resolveLaunch(root, file, share) }
            }
        }
        blocked("missing file")
        val valid = gguf("qwen35moe")
        val cases = mapOf(
            "bad magic" to valid.copyOf().apply { this[0] = 0 },
            "unsupported version" to valid.copyOf().apply { this[4] = 7 },
            "truncated after architecture" to valid.copyOf(120),
            "no tensor bytes" to valid.copyOf(valid.size - 4),
            "duplicate architecture" to gguf("qwen35moe", duplicate = true),
            "malformed architecture" to gguf("qwen 35"),
        )
        for ((why, bytes) in cases) {
            file.writeBytes(bytes)
            blocked(why)
        }
        val excess = ByteBuffer.allocate(24 + 8 + 4 + 4 + 8).order(ByteOrder.LITTLE_ENDIAN)
            .put("GGUF".toByteArray()).putInt(3).putLong(1).putLong(1)
            .putLong(4).put("test".toByteArray()).putInt(8).putLong(64L * 1024 * 1024).array()
        file.writeBytes(excess)
        RandomAccessFile(file, "rw").use { it.setLength(excess.size + 64L * 1024 * 1024 + 1024) }
        blocked("header exceeds budget even though file is large enough")
    }

    @Test fun verifiedFirstShardSelectsQwen4ButCannotBeSharedOrSelectedFromLegacyRoot() {
        val (root, pair) = fixture()
        val published = pair.import(root, sources(), 0) {}
        assertEquals(BmoeLaunch(published.first, BmoeProfile.QWEN4_35B, published),
            BmoePlanner.resolveLaunch(root, published.first, false, pair))
        assertThrows(IllegalArgumentException::class.java) {
            BmoePlanner.resolveLaunch(root, published.first, true, pair)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BmoePlanner.resolveLaunch(temp.newFolder(), published.first, false, pair)
        }
    }

    @Test fun qwen4ProfileHasOnlyTheApprovedCpuAndWindowFlags() {
        val q4 = BmoePlanner.profileArgs(BmoeProfile.QWEN4_35B, 0)
        fun value(options: List<String>, flag: String) = options[options.indexOf(flag) + 1]
        assertEquals("2048", value(q4, "--ctx-size"))
        assertEquals("mmap", value(q4, "--dense-weights"))
        assertEquals("per_layer_token_embd.weight", value(q4, "--dense-mapped"))
        assertEquals("64", value(q4, "--row-stream-mb"))
        assertEquals("4", value(q4, "--threads"))
        assertEquals("4", value(q4, "--io-threads"))
        assertEquals("16", value(q4, "--ubatch"))
        assertTrue("--row-stream" in q4 && "--moe-stream" in q4 && "--no-auto" in q4)
        assertFalse(q4.any { it in listOf("-ctk", "-ctv", "pinned", "--io-two-wave", "--gpu-layers") })
    }

    @Test fun cacheSubtractsRealDenseReserveAndRoundsRatherThanPinningLegacyBudget() {
        val minimum = Qwen4Model.DENSE_MIB + 2304 + 64
        assertThrows(IllegalArgumentException::class.java) { BmoePlanner.qwen4CacheMbFor(minimum - 1) }
        assertEquals(0, BmoePlanner.qwen4CacheMbFor(minimum))
        assertEquals(0, BmoePlanner.qwen4CacheMbFor(minimum + 1535))
        assertEquals(1536, BmoePlanner.qwen4CacheMbFor(minimum + 1536))
        assertEquals(1664, BmoePlanner.qwen4CacheMbFor(minimum + 1700))
        assertEquals(5120, BmoePlanner.qwen4CacheMbFor(minimum + 6000))
    }

    @Test fun windowKeepsUserAndSystemTrimsWholeTurnsAndReservesPositiveOutput() {
        val b = BoundedTextBudget(2048)
        val system = ChatMessage(Role.SYSTEM, "system")
        val latest = ChatMessage(Role.USER, "latest")
        val recent = listOf(ChatMessage(Role.USER, "near"), ChatMessage(Role.ASSISTANT, "answer"))
        val old = listOf(ChatMessage(Role.USER, "x".repeat(2000)), ChatMessage(Role.ASSISTANT, "old"))
        assertEquals(recent + latest, b.fit(system, old + recent, latest))
        val prompt = listOf(system) + recent + latest
        assertEquals(512, b.outputLimit(prompt, 0))
        assertEquals(512, b.outputLimit(prompt, 8000))
        assertEquals(17, b.outputLimit(prompt, 17))
        assertThrows(IllegalArgumentException::class.java) { b.fit(system, emptyList(), ChatMessage(Role.USER, "界".repeat(700))) }
        assertThrows(IllegalArgumentException::class.java) { b.fit(system.copy(content = "x".repeat(1800)), emptyList(), latest) }
    }
}

/** Read-only check against an existing GGUF, without invoking native inference. */
object Qwen4GgufHeaderCheck {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2)
        val model = File(args[1]).absoluteFile
        check(Qwen4Model.classification(model) == GgufModelKind.OTHER) { "Header rejected: ${model.name}" }
        if (args[0] == "legacy") {
            // 退役模型的 GGUF 头仍可识别，resolveLaunch 必须拒绝启动。
            for (share in listOf(false, true)) {
                try {
                    BmoePlanner.resolveLaunch(File(model.parentFile, Qwen4Model.ROOT_DIRECTORY), model, share)
                    error("Expected resolveLaunch to reject legacy file: ${model.name}")
                } catch (_: IllegalArgumentException) { /* expected */ }
            }
        }
        println("PASS: ${model.name} header accepted as OTHER (${args[0]})")
    }
}
