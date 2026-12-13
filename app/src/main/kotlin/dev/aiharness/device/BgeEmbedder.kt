package dev.aiharness.device

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/** Xenova's BGE-small-zh-v1.5 export: BERT WordPiece, CLS pooling, 512 features. */
@Singleton
class BgeEmbedder @Inject constructor(private val assets: SpeechAssets) : TextEmbedder {
    override val dimensions = 512
    // Bump on upstream artifact, chunk schema or tokenizer/pooling changes.
    override val modelKey = "bge-small-zh-v1.5:69a0b846:cls:chunks-v1"
    private val lock = Mutex()

    private class Model(val session: OrtSession, val tokenizer: BgeWordPiece)
    private var model: Model? = null

    override suspend fun isReady() = assets.verifiedSemantic() != null

    internal suspend fun deleteModel() = lock.withLock {
        model?.session?.close()
        model = null
        assets.deletePack(SpeechAssets.ModelPack.SEMANTIC)
    }

    override suspend fun embed(texts: List<String>, query: Boolean): List<FloatArray> = withContext(Dispatchers.IO) {
        require(texts.size in 1..8)
        lock.withLock {
            val files = assets.verifiedSemantic() ?: error("BGE model not verified")
            val env = OrtEnvironment.getEnvironment()
            val loaded = model ?: run {
                val tokenizer = BgeWordPiece(files.single { it.name == "vocab.txt" }.readLines(Charsets.UTF_8))
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(2)
                    Model(env.createSession(files.single { it.name == "model.onnx" }.path, options), tokenizer)
                }.also { model = it }
            }
            val tokens = texts.map { loaded.tokenizer.encode(if (query) "为这个句子生成表示以用于检索相关文章：$it" else it) }
            val width = tokens.maxOf { it.size }
            val ids = LongArray(tokens.size * width) { loaded.tokenizer.pad }
            val mask = LongArray(ids.size)
            tokens.forEachIndexed { row, seq -> seq.forEachIndexed { col, token ->
                val index = row * width + col
                ids[index] = token; mask[index] = 1L
            } }
            val shape = longArrayOf(tokens.size.toLong(), width.toLong())
            fun tensor(values: LongArray) = OnnxTensor.createTensor(env, LongBuffer.wrap(values), shape)
            coroutineContext.ensureActive()
            tensor(ids).use { input -> tensor(mask).use { attention -> tensor(LongArray(ids.size)).use { types ->
                val feeds = mapOf("input_ids" to input, "attention_mask" to attention, "token_type_ids" to types)
                val outputs = loaded.session.run(feeds.filterKeys { it in loaded.session.inputNames })
                outputs.use { results ->
                    coroutineContext.ensureActive()
                    val output = results.get("last_hidden_state").orElse(null) as? OnnxTensor
                        ?: error("BGE model has no last_hidden_state tensor")
                    val hidden = output.floatBuffer
                    List(tokens.size) { row -> FloatArray(dimensions).also {
                        hidden.position(row * width * dimensions)
                        hidden.get(it)
                    } }
                }
            } } }
        }
    }
}

internal class BgeWordPiece(vocabulary: List<String>) {
    private val ids = vocabulary.withIndex().associate { (index, text) -> text to index.toLong() }
    val pad = ids.getValue("[PAD]")
    private val unknown = ids.getValue("[UNK]")

    fun encode(text: String): List<Long> {
        val result = mutableListOf(ids.getValue("[CLS]"))
        val clean = buildString {
            text.codePoints().forEach { cp ->
                when {
                    Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> append(' ')
                    Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT.toInt() || cp == 0xfffd -> Unit
                    Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN || isPunctuation(cp) -> {
                        append(' '); appendCodePoint(cp); append(' ')
                    }
                    else -> appendCodePoint(cp)
                }
            }
        }
        val normalized = Normalizer.normalize(clean.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(marks, "")
        for (word in normalized.splitToSequence(spaces)) {
            if (word.isEmpty()) continue
            result += wordPieces(word).take(511 - result.size)
            if (result.size >= 511) break
        }
        result += ids.getValue("[SEP]")
        return result
    }

    private fun wordPieces(word: String): List<Long> {
        if (word.length > 100) return listOf(unknown)
        val tokens = mutableListOf<Long>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            var token: Long? = null
            while (end > start) {
                if (end == word.length || !word[end].isLowSurrogate()) {
                    token = ids[(if (start == 0) "" else "##") + word.substring(start, end)]
                    if (token != null) break
                }
                end--
            }
            tokens += token ?: return listOf(unknown)
            start = end
        }
        return tokens
    }

    private fun isPunctuation(cp: Int) = cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126 ||
        Character.getType(cp) in punctTypes

    private companion object {
        val spaces = Regex(" +")
        val marks = Regex("\\p{Mn}+")
        val punctTypes = setOf(Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
            Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION).mapTo(hashSetOf()) { it.toInt() }
    }
}
