package io.github.devngho.seoah.actor

private val FILLERS = setOf(
    "응", "음", "어", "아", "네", "예", "오", "와", "흠", "엥", "헐", "ㅇㅇ", "ㅇㅋ", "ㅇㅎ",
    "그래", "그렇구나", "아하", "아항", "맞아", "오케이", "알겠어", "그렇지", "진짜",
    "uh", "um", "hmm", "mhm", "yeah", "yes", "ok", "okay", "oh", "wow",
)

/** Laughter such as "ㅋㅋㅋ" or "ㅎㅎ". */
private val LAUGHTER = Regex("[ㅋㅎ]+")

/**
 * Whether [text] is only a sign that the listener is following ("응", "음", "아하"), which is no reason for
 * the speaker to stop. Repeats like "응응" count too; punctuation and spacing are ignored.
 */
internal fun isFiller(text: String): Boolean {
    val word = text.lowercase().filter { it.isLetterOrDigit() }

    if (word.isEmpty() || LAUGHTER.matches(word)) return true

    // "응응" is "응" said twice
    for (size in 1..word.length / 2) {
        if (word.length % size == 0 && word.chunked(size).all { it == word.take(size) } && word.take(size) in FILLERS) return true
    }

    return word in FILLERS
}
