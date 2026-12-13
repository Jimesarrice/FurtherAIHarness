package dev.aiharness.device.video

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VideoSfxTest {
    private val layer = """{"waveform":"sine","duration_ms":8000}"""
    private val trigger = """{"sound":"a","at_ms":0}"""
    private fun sound(id: String, layers: String = layer) = """{"id":"$id","layers":[$layers]}"""
    private fun parse(sounds: String, triggers: String, seed: Int = 0) = VideoSfx.parse(
        Json.parseToJsonElement("""{"sounds":[$sounds],"triggers":[$triggers],"seed":$seed,"gain_db":0}""").jsonObject
    )

    @Test fun `recipe enforces bounds and validates references and trigger shape`() {
        val sounds = (0..31).joinToString { sound(if (it == 0) "a" else "a$it", List(4) { layer }.joinToString()) }
        val triggers = List(400) { trigger }.joinToString()
        val atLimit = parse(sounds, triggers)
        assertEquals(32, atLimit.sounds.size)
        assertEquals(400, atLimit.triggers.size)
        assertEquals(384_000, atLimit.sounds.getValue("a").length)
        assertTrue(parse("", "").triggers.isEmpty())
        assertFailsWith<IllegalArgumentException> { parse(sounds + "," + sound("extra"), "") }
        assertFailsWith<IllegalArgumentException> { parse(sound("a"), "$triggers,$trigger") }
        assertFailsWith<IllegalArgumentException> { parse(sound("a", List(5) { layer }.joinToString()), "") }
        assertFailsWith<IllegalArgumentException> { parse("${sound("a")},${sound("a")}", "") }
        assertFailsWith<IllegalArgumentException> { parse(sound("b"), trigger) }
        for (invalid in listOf(
            """{"sound":"a","sentence":"s1","at_ms":0}""",
            """{"sound":"a","at_ms":-1}""",
            """{"sound":"a","at_ms":"0"}""",
            """{"sound":"a","offset_ms":0}""",
        )) assertFailsWith<IllegalArgumentException>(invalid) { parse(sound("a"), invalid) }
        for (invalid in listOf(
            """{"waveform":"sine","duration_ms":8001}""",
            """{"waveform":"sine","duration_ms":10,"attack_ms":9,"decay_ms":2}""",
            """{"waveform":"square","low_pass_hz":20001}""",
            """{"waveform":"sine","frequency_hz":"440"}""",
            """{"waveform":"unknown"}""",
        )) assertFailsWith<IllegalArgumentException>(invalid) { parse(sound("a", invalid), trigger) }
    }

    @Test fun `white and pink noise are deterministic and seeded independently`() {
        fun pcm(wave: String, seed: Int): FloatArray {
            val recipe = parse(sound("a", """{"waveform":"$wave","duration_ms":50,"seed":17}"""), trigger, seed)
            val mix = VideoSfx.Mix.render(recipe, emptyMap(), 2400)
            return FloatArray(2400).also { mix.addTo(0, it, it.size) }
        }
        for (wave in listOf("white_noise", "pink_noise")) {
            val a = pcm(wave, 123)
            assertContentEquals(a, pcm(wave, 123))
            assertTrue(a.any { it != 0f })
            assertTrue(!a.contentEquals(pcm(wave, 456)))
        }
        assertTrue(!pcm("white_noise", 123).contentEquals(pcm("pink_noise", 123)))
    }

    @Test fun `sweep and ADSR occupy the requested sample span`() {
        fun pcm(endFrequency: Int): FloatArray {
            val recipe = parse(sound("a", """{"waveform":"sine","duration_ms":80,"frequency_hz":500,"end_frequency_hz":$endFrequency,"attack_ms":10,"decay_ms":10,"sustain":0.5,"release_ms":10,"gain_db":0}"""), trigger)
            val mix = VideoSfx.Mix.render(recipe, emptyMap(), 4000)
            assertEquals(3840L, mix.placements.single().end)
            return FloatArray(4000).also { mix.addTo(0, it, it.size) }
        }
        val swept = pcm(4000)
        val flat = pcm(500)
        assertEquals(0f, swept[0])
        assertTrue(swept.slice(500..900).maxOf { abs(it) } > 0.5f)
        assertTrue(swept.slice(1000..3300).maxOf { abs(it) } <= 0.5f)
        assertTrue(swept.slice(3800..3839).maxOf { abs(it) } < 0.05f)
        assertTrue(swept.drop(3839).all { it == 0f })
        assertTrue(!swept.contentEquals(flat))
    }

    @Test fun `sentence offsets align to PCM samples and effects clip at both edges`() {
        val triggers = """{"sound":"a","sentence":"s1","offset_ms":-2},
            {"sound":"a","sentence":"s1","offset_ms":1},{"sound":"a","at_ms":10}"""
        val recipe = parse(sound("a", """{"waveform":"square","duration_ms":3,"frequency_hz":1,"attack_ms":0,"decay_ms":0,"release_ms":0,"sustain":1,"gain_db":0}"""), triggers)
        // 770 microseconds is sample 37, not a whole millisecond. First start is -59; second is 85.
        val mix = VideoSfx.Mix.render(recipe, mapOf("s1" to 770), 110)
        assertEquals(listOf(VideoSfx.Placement("a", 0, 85, 1.0), VideoSfx.Placement("a", 85, 110, 1.0)), mix.placements)
        assertContentEquals(FloatArray(12) { if (it in 2..9) 1f else 0f }, FloatArray(12).also {
            // Start before both placements and stop before the destination's end.
            mix.addTo(-2, it, 10)
        })
        assertContentEquals(FloatArray(12) { if (it < 6) 1f else 0f }, FloatArray(12).also {
            mix.addTo(104, it, it.size)
        })
    }

    @Test fun `soft limiter preserves quiet samples and bounds overlapping peaks`() {
        assertEquals(0.9f, VideoSfx.softLimit(0.9f))
        assertEquals(-0.4f, VideoSfx.softLimit(-0.4f))
        val mild = VideoSfx.softLimit(1.1f)
        assertTrue(mild > 0.9f && mild < 1f)
        assertEquals(-mild, VideoSfx.softLimit(-1.1f))
        val mix = VideoSfx.Mix.render(parse(sound("a"), "$trigger,$trigger"), emptyMap(), 3000)
        val pcm = FloatArray(3000).also { mix.addTo(0, it, it.size) }
        assertTrue(pcm.any { abs(it) > 0.9f })
        assertTrue(pcm.all { abs(VideoSfx.softLimit(it)) <= 1f })
    }
}
