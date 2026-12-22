package com.lbw597.bilibilianalyzer

import java.math.BigDecimal

/** Small bounded JSON parser: rejects duplicate keys, non-JSON numbers, deep input and trailing data. */
internal class StrictJsonParser(private val source: String) {
    private var offset = 0
    private var nodeCount = 0

    fun parse(): Any? {
        whitespace()
        val result = value(0)
        whitespace()
        if (offset != source.length) invalid("trailing data")
        return result
    }

    private fun value(depth: Int): Any? {
        if (depth > MAX_DEPTH) invalid("nesting exceeds $MAX_DEPTH")
        nodeCount++
        if (nodeCount > MAX_NODES) invalid("JSON value count exceeds $MAX_NODES")
        whitespace()
        if (offset >= source.length) invalid("unexpected end")
        return when (val char = source[offset]) {
            '{' -> objectValue(depth + 1)
            '[' -> arrayValue(depth + 1)
            '"' -> stringValue()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            '-', in '0'..'9' -> numberValue()
            else -> invalid("unexpected token '$char'")
        }
    }

    private fun objectValue(depth: Int): Map<String, Any?> {
        if (depth > MAX_DEPTH) invalid("nesting exceeds $MAX_DEPTH")
        offset++
        whitespace()
        val result = linkedMapOf<String, Any?>()
        if (take('}')) return result
        while (true) {
            whitespace()
            if (offset >= source.length || source[offset] != '"') invalid("object key must be a string")
            val key = stringValue()
            if (result.containsKey(key)) invalid("duplicate key '$key'")
            whitespace()
            expect(':')
            result[key] = value(depth)
            whitespace()
            if (take('}')) return result
            expect(',')
        }
    }

    private fun arrayValue(depth: Int): List<Any?> {
        if (depth > MAX_DEPTH) invalid("nesting exceeds $MAX_DEPTH")
        offset++
        whitespace()
        val result = mutableListOf<Any?>()
        if (take(']')) return result
        while (true) {
            if (result.size >= MAX_ARRAY_ITEMS) invalid("array exceeds $MAX_ARRAY_ITEMS items")
            result.add(value(depth))
            whitespace()
            if (take(']')) return result
            expect(',')
        }
    }

    private fun stringValue(): String {
        expect('"')
        val result = StringBuilder()
        while (offset < source.length) {
            val char = source[offset++]
            when {
                char == '"' -> return result.toString()
                char.code == 92 -> {
                    if (offset >= source.length) invalid("unfinished escape")
                    when (val escaped = source[offset++]) {
                        '"', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (offset + 4 > source.length) invalid("unfinished Unicode escape")
                            val code = source.substring(offset, offset + 4).toIntOrNull(16)
                                ?: invalid("invalid Unicode escape")
                            result.append(code.toChar())
                            offset += 4
                        }
                        else -> if (escaped.code == 92) result.append(92.toChar()) else invalid("invalid string escape")
                    }
                }
                char.code < 0x20 -> invalid("unescaped control character")
                else -> result.append(char)
            }
        }
        invalid("unterminated string")
    }

    private fun numberValue(): BigDecimal {
        val start = offset
        take('-')
        if (take('0')) {
            if (offset < source.length && source[offset] in '0'..'9') invalid("leading zero")
        } else {
            if (offset >= source.length || source[offset] !in '1'..'9') invalid("invalid number")
            digits()
        }
        if (take('.')) {
            if (offset >= source.length || source[offset] !in '0'..'9') invalid("missing fraction digits")
            digits()
        }
        if (offset < source.length && (source[offset] == 'e' || source[offset] == 'E')) {
            offset++
            if (offset < source.length && (source[offset] == '+' || source[offset] == '-')) offset++
            if (offset >= source.length || source[offset] !in '0'..'9') invalid("missing exponent digits")
            digits()
        }
        return try {
            BigDecimal(source.substring(start, offset))
        } catch (_: NumberFormatException) {
            invalid("number is outside supported range")
        }
    }

    private fun digits() {
        while (offset < source.length && source[offset] in '0'..'9') offset++
    }

    private fun <T> literal(token: String, parsed: T): T {
        if (!source.startsWith(token, offset)) invalid("invalid literal")
        offset += token.length
        return parsed
    }

    private fun whitespace() {
        while (offset < source.length && source[offset] in charArrayOf(' ', '\n', '\r', '\t')) offset++
    }

    private fun take(char: Char): Boolean {
        if (offset < source.length && source[offset] == char) {
            offset++
            return true
        }
        return false
    }

    private fun expect(char: Char) {
        if (!take(char)) invalid("expected '$char'")
    }

    private fun invalid(message: String): Nothing =
        throw MobileReportFormatException("Invalid JSON at offset $offset: $message")

    private companion object {
        const val MAX_DEPTH = 32
        const val MAX_ARRAY_ITEMS = 2000
        const val MAX_NODES = 250_000
    }
}
