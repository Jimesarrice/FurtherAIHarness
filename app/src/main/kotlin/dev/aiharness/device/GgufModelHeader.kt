package dev.aiharness.device

import java.io.EOFException
import java.io.File

/** Inspect a bounded GGUF header and tensor directory, without traversing the tensor payload. */
internal fun ggufArchitecture(file: File): String? = try {
    val length = file.length()
    val limit = minOf(length, 64L * 1024 * 1024)
    java.io.DataInputStream(file.inputStream().buffered(64 * 1024)).use { input ->
        var at = 0L
        fun take(n: Long) {
            if (n < 0 || n > limit - at) throw EOFException()
            at += n
        }
        fun rawInt(): Int { take(4); return input.readInt() }
        require(rawInt() == 0x47475546) // magic is always the ASCII bytes GGUF
        val version = rawInt()
        val little = Integer.reverseBytes(version) in 2..3
        require(little || version in 2..3)
        fun int() = rawInt().let { if (little) Integer.reverseBytes(it) else it }
        fun long(): Long {
            take(8)
            return input.readLong().let { if (little) java.lang.Long.reverseBytes(it) else it }
        }
        fun skip(n: Long) {
            take(n)
            var remaining = n
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else { input.readByte(); remaining-- }
            }
        }
        fun text(max: Int): String {
            val size = long()
            require(size in 1..max.toLong())
            take(size)
            return ByteArray(size.toInt()).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
        }
        fun width(type: Int) = when (type) {
            0, 1, 7 -> 1L
            2, 3 -> 2L
            4, 5, 6 -> 4L
            10, 11, 12 -> 8L
            else -> error("Invalid GGUF type")
        }
        val tensors = long()
        val count = long()
        require(tensors in 1..65536 && count in 1..65536)
        var arch: String? = null
        var alignment = 32L
        val keys = HashSet<String>()
        repeat(count.toInt()) {
            val key = text(4096)
            require(keys.add(key))
            val type = int()
            when (key) {
                "general.architecture" -> {
                    require(type == 8)
                    arch = text(256).also { require(it.matches(Regex("[A-Za-z0-9_.-]+"))) }
                }
                "general.alignment" -> {
                    require(type == 4)
                    alignment = int().toLong()
                    require(alignment in 8..65536 && alignment and (alignment - 1) == 0L)
                }
                else -> when (type) {
                    8 -> skip(long())
                    9 -> {
                        val element = int()
                        val n = long()
                        require(n in 0..4_000_000)
                        if (element == 8) repeat(n.toInt()) { skip(long()) } else skip(n * width(element))
                    }
                    else -> skip(width(type))
                }
            }
        }
        var lastOffset = 0L
        val tensorNames = HashSet<String>()
        repeat(tensors.toInt()) {
            require(tensorNames.add(text(4096)))
            val dimensions = int()
            require(dimensions in 1..4)
            repeat(dimensions) { require(long() > 0) }
            require(int() >= 0) // do not gate legitimate new quantization IDs
            val offset = long()
            require(offset >= 0 && offset % alignment == 0L)
            lastOffset = maxOf(lastOffset, offset)
        }
        val dataOffset = (at + alignment - 1) / alignment * alignment
        require(lastOffset < length - dataOffset)
        arch
    }
} catch (_: Exception) {
    null
}
