package io.customer.messaginginapp.reservedactions

import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

class ReservedActionJsonTest {

    @Test
    fun parseLiteralOrString_givenJsonLiterals_expectTypedValues() {
        ReservedActionJson.parseLiteralOrString("true") shouldBeEqualTo true
        ReservedActionJson.parseLiteralOrString("false") shouldBeEqualTo false
        ReservedActionJson.parseLiteralOrString("42") shouldBeEqualTo 42L
        ReservedActionJson.parseLiteralOrString("-7") shouldBeEqualTo -7L
        ReservedActionJson.parseLiteralOrString("4.5") shouldBeEqualTo 4.5
        ReservedActionJson.parseLiteralOrString("1e3") shouldBeEqualTo 1000.0
        ReservedActionJson.parseLiteralOrString("\"blocked@example.com\"") shouldBeEqualTo "blocked@example.com"
        ReservedActionJson.parseLiteralOrString("[1,\"a\"]") shouldBeEqualTo listOf(1L, "a")
        ReservedActionJson.parseLiteralOrString("{\"size\":10}") shouldBeEqualTo mapOf("size" to 10L)
    }

    @Test
    fun parseLiteralOrString_givenJsonNull_expectNull() {
        ReservedActionJson.parseLiteralOrString("null").shouldBeNull()
    }

    @Test
    fun parseLiteralOrString_givenInvalidJson_expectRawString() {
        ReservedActionJson.parseLiteralOrString("sneakers") shouldBeEqualTo "sneakers"
        ReservedActionJson.parseLiteralOrString("two words") shouldBeEqualTo "two words"
        ReservedActionJson.parseLiteralOrString("true story") shouldBeEqualTo "true story"
        ReservedActionJson.parseLiteralOrString("{broken") shouldBeEqualTo "{broken"
        // JSON literals are lowercase; Gson alone would read these as a boolean and null
        ReservedActionJson.parseLiteralOrString("TRUE") shouldBeEqualTo "TRUE"
        ReservedActionJson.parseLiteralOrString("Null") shouldBeEqualTo "Null"
        ReservedActionJson.parseObject("""{"sale":TRUE}""").shouldBeNull()
        ReservedActionJson.parseObject("""{"say \"TRUE\"":"NULL","n":1E2}""") shouldBeEqualTo mapOf("say \"TRUE\"" to "NULL", "n" to 100.0)
        ReservedActionJson.parseLiteralOrString("") shouldBeEqualTo ""
    }

    @Test
    fun parseObject_givenObject_expectMapWithTypedValues() {
        ReservedActionJson.parseObject("""{"category":"sneakers","count":2,"price":9.99,"sale":true,"tags":["a"],"meta":{"x":null}}""") shouldBeEqualTo
            mapOf("category" to "sneakers", "count" to 2L, "price" to 9.99, "sale" to true, "tags" to listOf("a"), "meta" to mapOf("x" to null))
    }

    @Test
    fun parseObject_givenNotAnObject_expectNull() {
        ReservedActionJson.parseObject("[1]").shouldBeNull()
        ReservedActionJson.parseObject("\"text\"").shouldBeNull()
        ReservedActionJson.parseObject("{\"a\":1} trailing").shouldBeNull()
        ReservedActionJson.parseObject("{a:1}").shouldBeNull()
        ReservedActionJson.parseObject("not json").shouldBeNull()
    }
}
