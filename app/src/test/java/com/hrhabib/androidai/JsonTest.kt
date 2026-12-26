package com.hrhabib.androidai

import com.hrhabib.androidai.server.JsonArray
import com.hrhabib.androidai.server.JsonNumber
import com.hrhabib.androidai.server.JsonObject
import com.hrhabib.androidai.server.JsonParseException
import com.hrhabib.androidai.server.JsonParser
import com.hrhabib.androidai.server.JsonString
import com.hrhabib.androidai.server.JsonWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonTest {

    @Test
    fun parsesNestedValues() {
        val root = JsonParser.parse("""{"a":[1,true,null,"x"],"b":{"c":-1.5e2}}""") as JsonObject
        assertEquals(4, root.array("a")!!.size)
        val c = (root["b"] as JsonObject)["c"] as JsonNumber
        assertEquals(-150.0, c.asDouble, 0.001)
        assertNull(root.string("b"))
    }

    @Test
    fun parsesStringEscapes() {
        val value = JsonParser.parse("\"a\\nb\\u0041\\\"\"") as JsonString
        assertEquals("a\nbA\"", value.value)
    }

    @Test
    fun writerEscapesQuotesAndBackslashes() {
        assertEquals("\"a\\\"b\\\\c\\nd\"", JsonWriter.quote("a\"b\\c\nd"))
    }

    @Test
    fun rejectsGarbage() {
        assertThrows(JsonParseException::class.java) { JsonParser.parse("{bad") }
        assertThrows(JsonParseException::class.java) { JsonParser.parse("") }
        assertThrows(JsonParseException::class.java) { JsonParser.parse("{\"a\":}") }
    }

    @Test
    fun roundTripPreservesUnicodeText() {
        val original = """{"messages":[{"role":"user","content":"héllo → world"}]}"""
        val parsed = JsonParser.parse(original) as JsonObject
        val msg = parsed.array("messages")!![0] as JsonObject
        assertEquals("héllo → world", msg.string("content"))
        // Writer output must itself be parseable JSON.
        val reparsed = JsonParser.parse(JsonWriter.quote(msg.string("content")!!)) as JsonString
        assertEquals("héllo → world", reparsed.value)
    }

    @Test
    fun numbersExposeIntAndFloat() {
        val n = JsonParser.parse("42") as JsonNumber
        assertEquals(42, n.asInt)
        assertEquals(42f, n.asFloat)
        assertTrue(JsonParser.parse("-0.5") is JsonNumber)
    }

    @Test
    fun emptyContainersParse() {
        assertTrue((JsonParser.parse("{}") as JsonObject).map.isEmpty())
        assertTrue((JsonParser.parse("[]") as JsonArray).items.isEmpty())
    }
}
