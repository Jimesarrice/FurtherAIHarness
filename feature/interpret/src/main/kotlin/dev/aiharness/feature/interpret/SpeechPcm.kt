package dev.aiharness.feature.interpret

class SpeechPcm(val sampleRateHz: Int, val samples: ShortArray) {
    init { require(sampleRateHz in 8_000..48_000 && samples.isNotEmpty()) }
}
