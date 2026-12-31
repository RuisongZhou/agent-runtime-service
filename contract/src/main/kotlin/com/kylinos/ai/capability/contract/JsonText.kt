package com.kylinos.ai.capability.contract

/**
 * Checks JSON text without building anything from it: RFC 8259, UTF-8 and nesting. Half of a surrogate pair is
 * refused as well. The standard allows its escape, but many parsers do not.
 */
internal class JsonText(private val bytes: ByteArray, private val maxDepth: Int) {
    private var at = 0
    private var depth = 0

    fun isValid(): Boolean {
        space()
        if (!value()) return false
        space()
        return at == bytes.size
    }

    /** The end reads as a zero, which is not allowed anywhere. Bytes from 0x80 are negative. */
    private fun peek(offset: Int = 0): Int = if (at + offset < bytes.size) bytes[at + offset].toInt() else 0

    private fun take(char: Char): Boolean = (peek() == char.code).also { if (it) at++ }

    private fun space() {
        while (true) {
            when (peek()) {
                ' '.code, '\n'.code, '\r'.code, '\t'.code -> at++
                else -> return
            }
        }
    }

    private fun value(): Boolean = when (peek()) {
        '{'.code -> container('}')
        '['.code -> container(']')
        '"'.code -> string()
        't'.code -> word("true")
        'f'.code -> word("false")
        'n'.code -> word("null")
        else -> number()
    }

    private fun container(end: Char): Boolean {
        if (++depth > maxDepth) return false
        at++
        space()
        if (!take(end)) {
            do {
                space()
                if (end == '}' && !name()) return false
                if (!value()) return false
                space()
            } while (take(','))
            if (!take(end)) return false
        }
        depth--
        return true
    }

    private fun name(): Boolean {
        if (!string()) return false
        space()
        if (!take(':')) return false
        space()
        return true
    }

    private fun word(word: String): Boolean = word.all(::take)

    private fun number(): Boolean {
        take('-')
        if (!take('0') && !digits()) return false
        if (take('.') && !digits()) return false
        if (!take('e') && !take('E')) return true
        if (!take('+')) take('-')
        return digits()
    }

    private fun digits(): Boolean {
        val start = at
        while (peek() in '0'.code..'9'.code) at++
        return at > start
    }

    private fun string(): Boolean {
        if (!take('"')) return false
        while (true) {
            val byte = peek()
            when {
                byte == '"'.code -> return take('"')
                byte == '\\'.code -> if (!escape()) return false
                byte >= ' '.code -> at++
                byte >= 0 -> return false
                else -> if (!character()) return false
            }
        }
    }

    private fun escape(): Boolean {
        at++
        if (peek() != 'u'.code) return (peek().toChar() in "\"\\/bfnrt").also { at++ }
        val unit = unit()
        if (unit < 0 || unit in LOW_SURROGATES) return false
        return unit !in HIGH_SURROGATES || take('\\') && unit() in LOW_SURROGATES
    }

    /** The code of `uXXXX`, or -1. */
    private fun unit(): Int {
        if (!take('u')) return -1
        var unit = 0
        repeat(4) {
            val digit = Character.digit(peek(), 16)
            if (digit < 0) return -1
            unit = unit * 16 + digit
            at++
        }
        return unit
    }

    /** One character of two to four bytes, in its shortest form. */
    private fun character(): Boolean {
        val first = peek() and 0xFF
        val second = peek(1) and 0xFF
        val length = when (first) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> return false
        }
        val overlong = first == 0xE0 && second < 0xA0 || first == 0xF0 && second < 0x90
        val outside = first == 0xED && second > 0x9F || first == 0xF4 && second > 0x8F
        if (overlong || outside) return false
        for (i in 1 until length) if (peek(i) and 0xC0 != 0x80) return false
        at += length
        return true
    }

    private companion object {
        val HIGH_SURROGATES = 0xD800..0xDBFF
        val LOW_SURROGATES = 0xDC00..0xDFFF
    }
}
