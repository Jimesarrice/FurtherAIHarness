package dev.aiharness.device.video

import kotlinx.serialization.json.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/** Declarative, deterministic 48 kHz synthesis. No project I/O or platform dependencies. */
internal object VideoSfx {
    const val RATE = 48_000
    const val PATH = "audio/sfx/sfx.json"
    const val MAX_RECIPE_BYTES = 128 * 1024
    private const val MAX_MS = 8_000
    private val idPattern = Regex("[A-Za-z0-9_-]{1,48}")

    data class Recipe(val sounds: Map<String, Sound>, val triggers: List<Trigger>, val gainDb: Double, val seed: Int)
    data class Sound(val id: String, val layers: List<Layer>) {
        val length get() = layers.maxOf { it.duration } * (RATE / 1000)
    }
    data class Layer(
        val wave: String, val duration: Int, val frequency: Double, val endFrequency: Double,
        val attack: Int, val decay: Int, val sustain: Double, val release: Int, val gainDb: Double,
        val lowPass: Double?, val highPass: Double?, val seed: Int,
    )
    data class Trigger(val sound: String, val sentence: String?, val timeMs: Int)
    data class Placement(val sound: String, val start: Long, val end: Long, val peak: Double)

    fun parse(root: JsonObject): Recipe {
        root.fields("sounds", "triggers", "gain_db", "seed")
        val sounds = linkedMapOf<String, Sound>()
        val definitions = root.array("sounds", 32)
        for (element in definitions) {
            val row = element.jsonObject
            row.fields("id", "layers")
            val id = row.string("id")
            require(idPattern.matches(id) && id !in sounds) { "音效 ID 无效或重复" }
            val layers = row.array("layers", 4)
            require(layers.isNotEmpty()) { "每个音效至少需要一层" }
            sounds[id] = Sound(id, layers.map { parseLayer(it.jsonObject) })
        }
        val triggers = root.array("triggers", 400).map { element ->
            val row = element.jsonObject
            row.fields("sound", "sentence", "at_ms", "offset_ms")
            val sound = row.string("sound")
            require(sound in sounds) { "触发点引用了未定义的音效" }
            if ("sentence" in row) {
                require("at_ms" !in row) { "触发点只可指定 sentence 或 at_ms" }
                val sentence = row.string("sentence")
                require(idPattern.matches(sentence)) { "无效的句子 ID" }
                Trigger(sound, sentence, row.integer("offset_ms", 0))
            } else {
                require("at_ms" in row && "offset_ms" !in row) { "绝对触发时间应使用 at_ms" }
                Trigger(sound, null, row.integer("at_ms", 0).also { require(it >= 0) { "at_ms 不能为负" } })
            }
        }
        return Recipe(sounds, triggers, root.decimal("gain_db", -6.0, -48.0..12.0)!!, root.integer("seed", 0))
    }

    private fun parseLayer(row: JsonObject): Layer {
        row.fields("waveform", "duration_ms", "frequency_hz", "end_frequency_hz", "attack_ms", "decay_ms", "sustain", "release_ms", "gain_db", "low_pass_hz", "high_pass_hz", "seed")
        val wave = row.string("waveform")
        require(wave in setOf("sine", "square", "saw", "triangle", "white_noise", "pink_noise")) { "不支持的音效波形" }
        val duration = row.integer("duration_ms", 250)
        require(duration in 1..MAX_MS) { "音效时长须为1–8000毫秒" }
        val attack = row.integer("attack_ms", minOf(5, duration / 4))
        val decay = row.integer("decay_ms", minOf(30, duration / 4))
        val release = row.integer("release_ms", minOf(80, duration / 4))
        require(attack in 0..duration && decay in 0..duration && release in 0..duration && attack + decay + release <= duration) {
            "ADSR 超出音效时长"
        }
        val band = 1.0..20_000.0
        val frequency = row.decimal("frequency_hz", 440.0, band)!!
        return Layer(wave, duration, frequency, row.decimal("end_frequency_hz", frequency, band)!!,
            attack, decay, row.decimal("sustain", 0.7, 0.0..1.0)!!, release,
            row.decimal("gain_db", -6.0, -48.0..12.0)!!, row.decimal("low_pass_hz", null, band),
            row.decimal("high_pass_hz", null, band), row.integer("seed", 0))
    }

    private fun JsonObject.fields(vararg names: String) {
        require(keys.all { it in names }) { "音效配方有未知字段" }
    }
    private fun JsonObject.array(key: String, max: Int): JsonArray = (get(key) as? JsonArray)
        ?.takeIf { it.size <= max } ?: throw IllegalArgumentException("$key 必须为数组（最多 $max 项）")
    private fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)
        ?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("$key 必须为字符串")
    private fun JsonObject.integer(key: String, default: Int): Int = if (key !in this) default else
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: throw IllegalArgumentException("$key 必须为整数")
    private fun JsonObject.decimal(key: String, default: Double?, range: ClosedFloatingPointRange<Double>): Double? =
        if (key !in this) default else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            ?.takeIf { it in range } ?: throw IllegalArgumentException("$key 超出数值范围 $range")

    class Mix private constructor(private val events: List<Event>) {
        private data class Event(val placement: Placement, val samples: FloatArray, val sourceOffset: Int)
        val placements get() = events.map { it.placement }

        /** Sum only intersections with the current WAV block, not a full-length float track. */
        fun addTo(start: Long, buffer: FloatArray, count: Int) {
            val end = start + count
            for ((placement, samples, sourceOffset) in events) {
                if (placement.start >= end) break
                val from = maxOf(start, placement.start)
                val until = minOf(end, placement.end)
                if (from >= until) continue
                val dest = (from - start).toInt()
                val src = sourceOffset + (from - placement.start).toInt()
                for (i in 0 until (until - from).toInt()) buffer[dest + i] += samples[src + i]
            }
        }

        companion object {
            fun render(recipe: Recipe, sentenceStartsUs: Map<String, Long>, duration: Long, checkpoint: () -> Unit = {}): Mix {
                val cache = mutableMapOf<String, FloatArray>()
                val gain = dbToGain(recipe.gainDb).toFloat()
                val events = recipe.triggers.mapNotNull { trigger ->
                    checkpoint()
                    val sound = recipe.sounds.getValue(trigger.sound)
                    // AudioSpan timestamps are floored microseconds; round back to the original PCM sample.
                    val base = trigger.sentence?.let { sentence ->
                        val micros = requireNotNull(sentenceStartsUs[sentence]) { "找不到句子：$sentence" }
                        (micros * RATE + 500_000) / 1_000_000
                    } ?: 0L
                    val from = base + trigger.timeMs.toLong() * (RATE / 1000)
                    val start = maxOf(0L, from)
                    val end = minOf(duration, from + sound.length)
                    if (end <= start) return@mapNotNull null
                    val samples = cache.getOrPut(sound.id) {
                        renderSound(sound, recipe.seed, gain, checkpoint)
                    }
                    val sourceOffset = (start - from).toInt()
                    var peak = 0f
                    for (i in sourceOffset until (end - from).toInt()) peak = maxOf(peak, abs(samples[i]))
                    Event(Placement(sound.id, start, end, peak.toDouble()), samples, sourceOffset)
                }.sortedBy { it.placement.start }
                return Mix(events)
            }
        }
    }

    // Preserve ordinary narration levels; soft knee smoothly approaches full scale.
    fun softLimit(sample: Float): Float {
        val magnitude = abs(sample)
        val knee = 0.9f
        return if (magnitude <= knee) sample else
            (knee + (1f - knee) * tanh((magnitude - knee) / (1f - knee))) * if (sample < 0f) -1f else 1f
    }

    private fun dbToGain(db: Double) = 10.0.pow(db / 20.0)

    private fun renderSound(sound: Sound, seed: Int, masterGain: Float, checkpoint: () -> Unit): FloatArray {
        val output = FloatArray(sound.length)
        sound.layers.forEachIndexed { n, layer ->
            val length = layer.duration * (RATE / 1000)
            val attack = layer.attack * (RATE / 1000)
            val decay = layer.decay * (RATE / 1000)
            val release = layer.release * (RATE / 1000)
            val random = Random(seed xor sound.id.hashCode() xor (n * 0x45d9f3b) xor layer.seed)
            val pink = if (layer.wave == "pink_noise") PinkNoise() else null
            val low = layer.lowPass?.let { exp(-2.0 * PI * it / RATE) }
            val high = layer.highPass?.let { exp(-2.0 * PI * it / RATE) }
            val gain = dbToGain(layer.gainDb) * masterGain
            val sweep = exp(ln(layer.endFrequency / layer.frequency) / maxOf(1, length - 1))
            var step = layer.frequency / RATE
            var phase = 0.0
            var previousInput = 0.0
            var lowState = 0.0
            var highState = 0.0
            for (i in 0 until length) {
                if (i % 4096 == 0) checkpoint()
                var sample = when (layer.wave) {
                    "white_noise" -> random.nextDouble(-1.0, 1.0)
                    "pink_noise" -> pink!!.next(random.nextDouble(-1.0, 1.0))
                    "square" -> if (phase < 0.5) 1.0 else -1.0
                    "saw" -> 2.0 * phase - 1.0
                    "triangle" -> 1.0 - 4.0 * abs(phase - 0.5)
                    else -> sin(2.0 * PI * phase)
                }
                if (low != null) {
                    lowState = (1 - low) * sample + low * lowState
                    sample = lowState
                }
                if (high != null) {
                    highState = high * (highState + sample - previousInput)
                    previousInput = sample
                    sample = highState
                }
                val envelope = when {
                    i < attack -> i.toDouble() / attack
                    i < attack + decay -> 1.0 - (1.0 - layer.sustain) * (i - attack) / decay
                    release > 0 && i >= length - release -> layer.sustain * (length - 1 - i) / maxOf(1, release - 1)
                    else -> layer.sustain
                }
                output[i] += (sample * envelope * gain).toFloat()
                phase += step
                phase -= floor(phase)
                step *= sweep
            }
        }
        return output
    }

    /** Paul Kellet's economy approximation to a -3 dB/octave response. */
    private class PinkNoise {
        private var b0 = 0.0
        private var b1 = 0.0
        private var b2 = 0.0
        fun next(white: Double): Double {
            b0 = 0.99765 * b0 + 0.0990460 * white
            b1 = 0.96300 * b1 + 0.2965164 * white
            b2 = 0.57000 * b2 + 1.0526913 * white
            return (b0 + b1 + b2 + 0.1848 * white) * 0.2
        }
    }
}
