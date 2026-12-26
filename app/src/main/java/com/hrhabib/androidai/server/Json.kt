package com.hrhabib.androidai.server

/**
 * Minimal, dependency-free JSON value model + parser + writer.
 *
 * Why hand-rolled: the app must stay lightweight (zero runtime deps) and
 * the gateway must be unit-testable on a plain JVM. This covers exactly
 * what OpenAI-style requests/responses need: objects, arrays, strings
 * (with escapes incl. \uXXXX surrogate pairs), numbers, booleans, null.
 */
sealed interface JsonValue

class JsonObject(val map: LinkedHashMap<String, JsonValue>) : JsonValue {
    operator fun get(key: String): JsonValue? = map[key]

    fun string(key: String): String? = (map[key] as? JsonString)?.value

    fun int(key: String): Int? = (map[key] as? JsonNumber)?.asInt

    fun booleanOrDefault(key: String, default: Boolean): Boolean =
        (map[key] as? JsonBool)?.value ?: default

    fun array(key: String): List<JsonValue>? = (map[key] as? JsonArray)?.items
}

data class JsonArray(val items: List<JsonValue>) : JsonValue

data class JsonString(val value: String) : JsonValue

data class JsonNumber(val raw: String) : JsonValue {
    val asDouble: Double get() = raw.toDoubleOrNull() ?: 0.0
    val asInt: Int get() = raw.toDoubleOrNull()?.toInt() ?: 0
    val asFloat: Float get() = raw.toFloatOrNull() ?: 0f
}

data class JsonBool(val value: Boolean) : JsonValue

object JsonNull : JsonValue

class JsonParseException(message: String) : Exception(message)

object JsonParser {

    fun parse(text: String): JsonValue {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(depth = 0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw JsonParseException("Trailing characters at offset ${parser.pos}")
        return value
    }

    private class Parser(private val text: String) {
        var pos: Int = 0
            private set

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length) {
                val c = text[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }

        private fun peek(): Char =
            if (pos < text.length) text[pos] else throw JsonParseException("Unexpected end of input")

        private fun expect(c: Char) {
            if (atEnd() || text[pos] != c) throw JsonParseException("Expected '$c' at offset $pos")
            pos++
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > 100) throw JsonParseException("JSON nesting too deep")
            return when (peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonString(parseString())
                't' -> parseLiteral("true", JsonBool(true))
                'f' -> parseLiteral("false", JsonBool(false))
                'n' -> parseLiteral("null", JsonNull)
                else -> parseNumber()
            }
        }

        private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
            if (!text.regionMatches(pos, literal, 0, literal.length)) {
                throw JsonParseException("Invalid literal at offset $pos")
            }
            pos += literal.length
            return value
        }

        private fun parseObject(depth: Int): JsonObject {
            expect('{')
            val map = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return JsonObject(map)
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                map[key] = parseValue(depth + 1)
                skipWhitespace()
                if (atEnd()) throw JsonParseException("Unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObject(map)
                    }

                    else -> throw JsonParseException("Expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun parseArray(depth: Int): JsonArray {
            expect('[')
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return JsonArray(items)
            }
            while (true) {
                skipWhitespace()
                items.add(parseValue(depth + 1))
                skipWhitespace()
                if (atEnd()) throw JsonParseException("Unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonArray(items)
                    }

                    else -> throw JsonParseException("Expected ',' or ']' at offset $pos")
                }
            }
        }

        fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonParseException("Unterminated string")
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) throw JsonParseException("Unterminated escape")
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw JsonParseException("Bad \\u escape")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonParseException("Bad \\u escape '$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }

                            else -> throw JsonParseException("Invalid escape '\\$e'")
                        }
                    }

                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): JsonNumber {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            while (!atEnd() && text[pos].isDigit()) pos++
            if (!atEnd() && text[pos] == '.') {
                pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            if (raw.isEmpty() || raw == "-" || raw.toDoubleOrNull() == null) {
                throw JsonParseException("Invalid number at offset $start")
            }
            return JsonNumber(raw)
        }
    }
}

object JsonWriter {

    /** Returns the JSON string literal (including quotes) for [value]. */
    fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        val hex = c.code.toString(16)
                        repeat(4 - hex.length) { sb.append('0') }
                        sb.append(hex)
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
