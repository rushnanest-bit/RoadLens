package com.roadlens.app.domain.util

/**
 * Strict RFC 8259 recursive-descent JSON parser for JVM unit tests
 * where `android.sdk`'s `org.json` is stubbed with default-value mocks.
 */
internal class TestJsonParser private constructor(private val input: String) {
    private var pos = 0

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun parseObject(json: String): Map<String, Any?> {
            val value = parse(json)
            require(value is Map<*, *>) { "Expected top-level JSON object, got ${value?.javaClass?.simpleName}" }
            return value as Map<String, Any?>
        }

        fun parse(json: String): Any? {
            val parser = TestJsonParser(json)
            parser.skipWhitespace()
            val value = parser.readValue()
            parser.skipWhitespace()
            require(parser.pos == parser.input.length) {
                "Unexpected trailing content at index ${parser.pos}: '${parser.input.substring(parser.pos)}'"
            }
            return value
        }
    }

    private fun readValue(): Any? {
        skipWhitespace()
        require(pos < input.length) { "Unexpected end of JSON input" }
        return when (val ch = input[pos]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> readLiteral("true", true)
            'f' -> readLiteral("false", false)
            'n' -> readLiteral("null", null)
            '-', in '0'..'9' -> readNumber()
            else -> error("Unexpected character '$ch' at index $pos")
        }
    }

    private fun readObject(): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val result = linkedMapOf<String, Any?>()
        if (peek() == '}') {
            pos++
            return result
        }
        while (true) {
            skipWhitespace()
            require(peek() == '"') { "Expected string key at index $pos" }
            val key = readString()
            skipWhitespace()
            expect(':')
            val value = readValue()
            result[key] = value
            skipWhitespace()
            when (val next = peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return result
                }
                else -> error("Expected ',' or '}' in object at index $pos, found '$next'")
            }
        }
    }

    private fun readArray(): List<Any?> {
        expect('[')
        skipWhitespace()
        val result = mutableListOf<Any?>()
        if (peek() == ']') {
            pos++
            return result
        }
        while (true) {
            result.add(readValue())
            skipWhitespace()
            when (val next = peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return result
                }
                else -> error("Expected ',' or ']' in array at index $pos, found '$next'")
            }
        }
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when {
                ch == '"' -> return sb.toString()
                ch == '\\' -> {
                    require(pos < input.length) { "Unterminated escape sequence" }
                    when (val esc = input[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            require(pos + 4 <= input.length) { "Incomplete unicode escape at index $pos" }
                            val hex = input.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> error("Invalid escape '\\$esc' at index ${pos - 1}")
                    }
                }
                ch.code < 0x20 -> error("Unescaped control character 0x${ch.code.toString(16)} at index ${pos - 1}")
                else -> sb.append(ch)
            }
        }
        error("Unterminated JSON string")
    }

    private fun readNumber(): Number {
        val start = pos
        if (peek() == '-') pos++
        require(pos < input.length) { "Invalid number at index $start" }
        if (input[pos] == '0') {
            pos++
        } else {
            require(input[pos] in '1'..'9') { "Invalid number digit '${input[pos]}' at index $pos" }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        var isFloating = false
        if (pos < input.length && input[pos] == '.') {
            isFloating = true
            pos++
            require(pos < input.length && input[pos] in '0'..'9') { "Expected fractional digit at index $pos" }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
            isFloating = true
            pos++
            if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
            require(pos < input.length && input[pos] in '0'..'9') { "Expected exponent digit at index $pos" }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        val raw = input.substring(start, pos)
        return if (isFloating) raw.toDouble() else raw.toLong()
    }

    private fun readLiteral(expected: String, result: Any?): Any? {
        require(input.startsWith(expected, pos)) { "Expected '$expected' at index $pos" }
        pos += expected.length
        return result
    }

    private fun expect(ch: Char) {
        require(pos < input.length && input[pos] == ch) {
            "Expected '$ch' at index $pos, found '${peek()}'"
        }
        pos++
    }

    private fun peek(): Char? = if (pos < input.length) input[pos] else null

    private fun skipWhitespace() {
        while (pos < input.length && input[pos] in charArrayOf(' ', '\t', '\n', '\r')) pos++
    }
}
