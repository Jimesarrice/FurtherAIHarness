package dev.aiharness.core.engine

import kotlin.test.*

class Qwen3TtsVoicesTest {
    @Test fun `catalog uses nine distinct real speaker IDs and keeps legacy default`() {
        assertEquals(10,Qwen3TtsVoices.all.size)
        assertFalse(Qwen3TtsVoices.resolve("base").customVoice)
        val voices=Qwen3TtsVoices.all.filter{it.customVoice}
        assertEquals(9,voices.map{it.speakerId}.toSet().size)
        assertEquals(3065,Qwen3TtsVoices.resolve("vivian").speakerId)
        assertEquals(3010,Qwen3TtsVoices.resolve("uncle_fu").speakerId)
        assertEquals(2062,Qwen3TtsVoices.resolve("eric").chineseLanguageId)
        assertEquals(2074,Qwen3TtsVoices.resolve("dylan").chineseLanguageId)
        assertEquals("base",Qwen3TtsVoices.resolve("unknown-future-voice").id)
        assertEquals(2058,Qwen3TtsVoices.languageFor("今日はこんにちは","ono_anna"))
        assertEquals(2064,Qwen3TtsVoices.languageFor("안녕하세요","sohee"))
        assertEquals(2062,Qwen3TtsVoices.languageFor("你好","eric"))
        assertEquals(2058, Qwen3TtsVoices.languageFor("東京", "ono_anna", "ja"))
        assertEquals(2069, Qwen3TtsVoices.languageFor("Привет", "vivian", "ru"))
        assertEquals(2050, Qwen3TtsVoices.languageFor("東京", "aiden", "en"))
    }
}
