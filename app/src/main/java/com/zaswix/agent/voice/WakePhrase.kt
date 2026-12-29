package com.zaswix.agent.voice

import android.content.Context
import java.util.Locale

/** English unigram pieces and scores extracted from the pinned GigaSpeech keyword model's bpe.model. */
object WakePhrase {
    const val DEFAULT = "Hey Jarvis"
    private val valid = Regex("[A-Za-z]+(?: [A-Za-z]+)*")

    fun normalize(text: String) = text.trim().replace(Regex("\\s+"), " ")
    fun isValid(text: String) = text.length in 1..40 && valid.matches(text)

    /** Highest-scoring segmentation, as used by the model's SentencePiece unigram tokenizer. */
    fun keyword(context: Context, phrase: String): String = keywordLines(context, phrase).first()

    /**
     * Builds up to 4 newline-safe keyword entries for `jarvis_keywords.txt`, adding simple English
     * phonetic respellings (e.g. `Hey Yuta` -> `Hey You Ta`) and preferring variants without a bare
     * `▁` token so the small English GigaSpeech spotter reliably wakes on custom names.
     */
    fun keywordLines(context: Context, phrase: String): List<String> {
        require(isValid(phrase))
        val scores = context.assets.open("wake-pieces.txt").bufferedReader().useLines { lines ->
            lines.associate { it.substringBefore(' ') to it.substringAfter(' ').toFloat() }
        }
        return keywordLines(scores, phrase)
    }

    internal fun phoneticVariants(phrase: String): List<String> {
        val clean = normalize(phrase).uppercase(Locale.ROOT)
        val out = LinkedHashSet<String>()
        out += clean
        val words = clean.split(' ')
        // Common non-English name sounds mapped to cleaner GigaSpeech English spellings.
        val splitYu = words.flatMap { w ->
            if (w.startsWith("YU") && w.length > 2) listOf("YOU", w.removePrefix("YU")) else listOf(w)
        }.joinToString(" ")
        val joinedYu = words.joinToString(" ") { w ->
            if (w.startsWith("YU") && w.length > 2) "YOU" + w.removePrefix("YU") else w
        }
        val simplified = words.joinToString(" ") { w ->
            w.replace("OO", "U").replace("EE", "I").replace("AA", "A")
        }
        out += splitYu
        out += joinedYu
        out += simplified
        return out.filter { it.isNotBlank() && isValid(it) }.take(4)
    }

    internal fun keywordLines(scores: Map<String, Float>, phrase: String): List<String> {
        require(isValid(phrase))
        val tokenized = LinkedHashSet<List<String>>()
        for (variant in phoneticVariants(phrase)) {
            tokenize(scores, variant)?.let { tokenized += it }
        }
        check(tokenized.isNotEmpty())
        val ordered = tokenized.sortedBy { tokens -> if (tokens.any { it == "▁" }) 1 else 0 }
        return ordered.take(4).map { pieces ->
            val tuning = if (pieces.size >= 3) ":2.6 #0.05" else ":2.2 #0.12"
            pieces.joinToString(" ") + " $tuning @CUSTOM"
        }
    }

    internal fun tokenize(scores: Map<String, Float>, phrase: String): List<String>? {
        val result = mutableListOf<String>()
        for (word in normalize(phrase).uppercase(Locale.ROOT).split(' ')) {
            val input = "▁$word"
            val best = FloatArray(input.length + 1) { Float.NEGATIVE_INFINITY }
            val previous = IntArray(input.length + 1)
            best[0] = 0f
            for (end in 1..input.length) {
                for (start in 0 until end) {
                    val score = scores[input.substring(start, end)] ?: continue
                    if (best[start] + score > best[end]) {
                        best[end] = best[start] + score
                        previous[end] = start
                    }
                }
            }
            if (!best.last().isFinite()) return null
            val tokens = mutableListOf<String>()
            var end = input.length
            while (end > 0) {
                val start = previous[end]
                tokens += input.substring(start, end)
                end = start
            }
            result += tokens.asReversed()
        }
        return result
    }
}
