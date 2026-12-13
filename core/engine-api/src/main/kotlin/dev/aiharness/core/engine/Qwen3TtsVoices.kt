package dev.aiharness.core.engine

/** Named presets from the pinned Qwen3-TTS 0.6B CustomVoice configuration. */
data class Qwen3TtsVoice(val id:String,val label:String,val description:String,val speakerId:Int = -1,val chineseLanguageId:Int = 2055){
    val customVoice:Boolean get()=speakerId>=0
}
object Qwen3TtsVoices {
    val all=listOf(
        Qwen3TtsVoice("base","默认音色","兼容原 Base 模型"),
        Qwen3TtsVoice("vivian","Vivian","明亮女声 · 中文",3065),
        Qwen3TtsVoice("serena","Serena","温柔女声 · 中文",3066),
        Qwen3TtsVoice("uncle_fu","Uncle Fu","低沉男声 · 中文",3010),
        Qwen3TtsVoice("dylan","Dylan","青年男声 · 北京话",2878,2074),
        Qwen3TtsVoice("eric","Eric","活泼男声 · 四川话",2875,2062),
        Qwen3TtsVoice("ryan","Ryan","有力男声 · 英文",3061),
        Qwen3TtsVoice("aiden","Aiden","清晰男声 · 英文",2861),
        Qwen3TtsVoice("ono_anna","Ono Anna","轻快女声 · 日文",2873),
        Qwen3TtsVoice("sohee","Sohee","温暖女声 · 韩文",2864),
    )
    fun resolve(id:String?)=all.firstOrNull{it.id==id}?:all.first()
    /** Explicit target wins, including for Japanese written entirely in kanji. */
    fun languageFor(text:String,voiceId:String, languageTag:String? = null):Int = when(languageTag) {
        "zh" -> resolve(voiceId).chineseLanguageId
        "en" -> 2050
        "ja" -> 2058
        "ru" -> 2069 // codec_language_id.russian in the 0.6B CustomVoice configuration.
        else -> detectLanguage(text, voiceId)
    }

    private fun detectLanguage(text:String,voiceId:String):Int=when{
        text.any{it.code in 0x3040..0x30ff || it.code in 0x31f0..0x31ff}->2058
        text.any{it.code in 0xac00..0xd7af || it.code in 0x1100..0x11ff}->2064
        text.any{it.code in 0x3400..0x9fff}->resolve(voiceId).chineseLanguageId
        else->2050
    }
}
