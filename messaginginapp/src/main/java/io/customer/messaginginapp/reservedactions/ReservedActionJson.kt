package io.customer.messaginginapp.reservedactions

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal

/**
 * Parses the JSON values of the tap actions' URL parameters. Strict JSON: whole numbers stay whole
 * (`42` is a Long, not 42.0), `true` stays a boolean, and trailing text fails the parse.
 */
internal object ReservedActionJson {
    private val elementAdapter = Gson().getAdapter(JsonElement::class.java)
    private val quotedText = Regex(""""(\\.|[^"\\])*"""")
    private val word = Regex("[A-Za-z]+")
    private val jsonWords = setOf("true", "false", "null", "e", "E") // e and E are number exponents

    /** [json] as a value, or null when it is not valid JSON. JSON `null` returns [JsonNull]. */
    fun parseElement(json: String): JsonElement? = runCatching {
        val reader = JsonReader(StringReader(json))
        reader.isLenient = false
        val element = elementAdapter.read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) return null
        // Gson reads TRUE or Null as literals even when strict; JSON literals are lowercase
        if (word.findAll(json.replace(quotedText, "")).any { it.value !in jsonWords }) return null
        element
    }.getOrNull()

    /** [json] as a map when it is a JSON object, or null otherwise. */
    fun parseObject(json: String): Map<String, Any?>? {
        val element = parseElement(json) as? JsonObject ?: return null
        @Suppress("UNCHECKED_CAST")
        return toValue(element) as Map<String, Any?>
    }

    /**
     * An attribute value: the JSON literal [raw] when it parses (so `true` is a boolean and `42` a number),
     * otherwise [raw] itself as a string. Null when [raw] is JSON `null`.
     */
    fun parseLiteralOrString(raw: String): Any? {
        val element = parseElement(raw) ?: return raw
        return toValue(element)
    }

    private fun toValue(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonObject -> element.entrySet().associate { (key, value) -> key to toValue(value) }
        is JsonArray -> element.map { toValue(it) }
        is JsonPrimitive -> when {
            element.isBoolean -> element.asBoolean
            element.isNumber -> toNumber(element.asString)
            else -> element.asString
        }
        else -> null
    }

    private fun toNumber(text: String): Number {
        val decimal = BigDecimal(text)
        val isWhole = !text.contains('.') && !text.contains('e', ignoreCase = true)
        return if (isWhole) {
            runCatching { decimal.longValueExact() }.getOrElse { decimal.toDouble() }
        } else {
            decimal.toDouble()
        }
    }
}
