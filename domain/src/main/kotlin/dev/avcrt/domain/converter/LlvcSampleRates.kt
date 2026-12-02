package dev.avcrt.domain.converter

object LlvcSampleRates {
    const val DEFAULT = 16_000
    val supported = listOf(DEFAULT, 32_000, 48_000)
}
