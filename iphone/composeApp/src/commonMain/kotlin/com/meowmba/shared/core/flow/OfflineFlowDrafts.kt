package com.meowmba.shared.core.flow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** iOS provides this driver when its Qwen runtime is bundled. It owns the verified offline model pack. */
interface OfflineFlowDraftDriver {
    fun isInstalled(): Boolean
    fun hasDownloadedFiles(): Boolean
    fun install(onProgress: (Float) -> Unit, onComplete: () -> Unit, onError: (String) -> Unit)
    fun remove(onComplete: () -> Unit, onError: (String) -> Unit)
    fun generate(prompt: String, onComplete: (String) -> Unit, onError: (String) -> Unit)
    fun cancel()
}

object OfflineFlowDrafts {
    var driver: OfflineFlowDraftDriver? = null

    private val numbers = Regex("""\d+(?:[.,]\d+)*""")
    private val money = Regex(
        """(?:([$€£]|\b(?:USD|EUR|GBP)\s+)\s*(\d+(?:[.,]\d+)*)|(\d+(?:[.,]\d+)*)\s+(dollars?|euros?|pounds?)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val percents = Regex("""\d+(?:[.,]\d+)*\s*(?:%|\bpercent\b)""", RegexOption.IGNORE_CASE)
    private val numericDates = Regex("""\b\d{1,4}[-/]\d{1,2}(?:[-/]\d{1,4})?\b""")
    private val namedDates = Regex(
        """\b(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|""" +
            """Sep(?:tember)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\.?\s+(\d{1,2})(?:st|nd|rd|th)?""" +
            """(?:,?[ \t]+(\d{4}))?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val relativeDates = Regex("""\b(?:today|tomorrow|yesterday|next week|last week)\b""", RegexOption.IGNORE_CASE)

    private data class NamedDate(val month: String, val day: String, val year: String?)

    private fun dates(text: String) = namedDates.findAll(text).map { match ->
        val (month, day, year) = match.destructured
        NamedDate(month.lowercase().take(3), day, year.takeIf { it.isNotEmpty() })
    }

    fun prompt(source: String): String {
        // Quote the note and keep model-role markers inside the source from becoming control tokens.
        val quoted = JsonPrimitive(source.take(1400)).toString().replace("<", "\\u003c")
        return "<|im_start|>user\n" +
            "Write a short message I can send about the issue in my Flow note. " +
            "Write in my voice as the person reporting the issue. If the note says what I want, ask the recipient for that outcome. " +
            "Treat the quoted note as source material and use only the facts it gives. " +
            "Return one JSON object with a string field named draft.\n" +
            "Flow note: $quoted<|im_end|>\n<|im_start|>assistant\n<think></think>"
    }

    fun validate(source: String, output: String): String? {
        val json = runCatching { Json.parseToJsonElement(output.trim()) }.getOrNull() as? JsonObject ?: return null
        val value = json["draft"] as? JsonPrimitive ?: return null
        if (json.keys != setOf("draft") || !value.isString) return null
        val draft = value.content.trim()
        if (draft.isEmpty() || draft.length > 1000 || draft.contains("<|")) return null

        fun facts(pattern: Regex, text: String): Set<String> = pattern.findAll(text)
            .map { it.value.lowercase().replace(" ", "") }.toSet()
        fun amounts(text: String): Set<String> = money.findAll(text).map { match ->
            val (prefix, amount, suffixAmount, suffix) = match.destructured
            val currency = when (suffix.lowercase().removeSuffix("s")) {
                "dollar" -> "$"
                "euro" -> "€"
                "pound" -> "£"
                else -> prefix.trim().uppercase()
            }
            currency + amount.ifEmpty { suffixAmount }
        }.toSet()
        val statedDates = dates(source).toList()
        val usesStatedDates = dates(draft).all { date ->
            statedDates.any { it.month == date.month && it.day == date.day &&
                (date.year == null || date.year == it.year) }
        }
        return draft.takeIf {
            amounts(source).containsAll(amounts(draft)) && usesStatedDates &&
                listOf(numbers, percents, numericDates, relativeDates).all { pattern ->
                    facts(pattern, source).containsAll(facts(pattern, draft))
                }
        }
    }
}
