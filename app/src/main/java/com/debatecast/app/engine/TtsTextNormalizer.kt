package com.debatecast.app.engine

/**
 * Normalizes English debate script text into clean spoken words so lexicon-based
 * on-device TTS engines (ZipVoice with lexicon-en-us.txt) never skip numbers,
 * years, percentages, currencies, ordinals, or common abbreviations.
 */
object TtsTextNormalizer {

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen"
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
    )
    private val ORDINAL_ONES = mapOf(
        1 to "first", 2 to "second", 3 to "third", 4 to "fourth", 5 to "fifth",
        6 to "sixth", 7 to "seventh", 8 to "eighth", 9 to "ninth", 10 to "tenth",
        11 to "eleventh", 12 to "twelfth", 13 to "thirteenth", 14 to "fourteenth",
        15 to "fifteenth", 16 to "sixteenth", 17 to "seventeenth", 18 to "eighteenth",
        19 to "nineteenth"
    )
    private val ORDINAL_TENS = mapOf(
        20 to "twentieth", 30 to "thirtieth", 40 to "fortieth", 50 to "fiftieth",
        60 to "sixtieth", 70 to "seventieth", 80 to "eightieth", 90 to "ninetieth"
    )

    private val ABBREVIATIONS = listOf(
        Regex("\\bU\\.S\\.A\\.") to "United States",
        Regex("\\bU\\.S\\.") to "United States",
        Regex("\\bU\\.K\\.") to "United Kingdom",
        Regex("\\bU\\.N\\.") to "United Nations",
        Regex("\\bE\\.U\\.") to "European Union",
        Regex("\\bDr\\.") to "Doctor",
        Regex("\\bMr\\.") to "Mister",
        Regex("\\bMrs\\.") to "Missus",
        Regex("\\bMs\\.") to "Miz",
        Regex("\\bProf\\.") to "Professor",
        Regex("\\bSen\\.") to "Senator",
        Regex("\\bRep\\.") to "Representative",
        Regex("\\bGov\\.") to "Governor",
        Regex("\\bPres\\.") to "President",
        Regex("\\bGen\\.") to "General",
        Regex("\\bSt\\.") to "Saint",
        Regex("\\bJr\\.") to "Junior",
        Regex("\\bSr\\.") to "Senior",
        Regex("\\bvs\\.", RegexOption.IGNORE_CASE) to "versus",
        Regex("\\betc\\.", RegexOption.IGNORE_CASE) to "et cetera",
        Regex("\\be\\.g\\.", RegexOption.IGNORE_CASE) to "for example",
        Regex("\\bi\\.e\\.", RegexOption.IGNORE_CASE) to "that is"
    )

    fun normalizeForSpeech(input: String): String {
        var s = input
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace("\u2014", ", ")
            .replace("\u2013", ", ")
            .replace("...", ", ")
            .replace('\u2026', ',')
            .replace("&", " and ")
            .replace("+", " plus ")

        // Expand common dotted abbreviations before sentence-punctuation processing
        for ((pattern, replacement) in ABBREVIATIONS) {
            s = pattern.replace(s, replacement)
        }

        // Currency with scale word: "$4.5 billion" -> "four point five billion dollars"
        s = Regex("\\$([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*(thousand|million|billion|trillion)\\b", RegexOption.IGNORE_CASE)
            .replace(s) { m ->
                "${numberTokenToWords(m.groupValues[1])} ${m.groupValues[2].lowercase()} dollars"
            }

        // Plain currency: "$250" -> "two hundred fifty dollars"
        s = Regex("\\$([0-9][0-9,]*(?:\\.[0-9]+)?)")
            .replace(s) { m ->
                "${numberTokenToWords(m.groupValues[1])} dollars"
            }

        // Percentages: "50%" -> "fifty percent"
        s = Regex("([0-9][0-9,]*(?:\\.[0-9]+)?)%")
            .replace(s) { m ->
                "${numberTokenToWords(m.groupValues[1])} percent"
            }

        // Ordinals: "44th" -> "forty fourth", "21st" -> "twenty first"
        s = Regex("\\b([0-9]{1,3})(st|nd|rd|th)\\b", RegexOption.IGNORE_CASE)
            .replace(s) { m ->
                val n = m.groupValues[1].toIntOrNull()
                if (n != null && n in 1..999) ordinalToWords(n) else m.value
            }

        // Standalone 4-digit years (1100..2099): "2026" -> "twenty twenty six", "1963" -> "nineteen sixty three"
        s = Regex("\\b(1[1-9][0-9]{2}|20[0-9]{2})\\b")
            .replace(s) { m ->
                yearToWords(m.groupValues[1].toInt())
            }

        // Remaining numbers (integers with optional commas and decimals)
        s = Regex("\\b([0-9][0-9,]*(?:\\.[0-9]+)?)\\b")
            .replace(s) { m ->
                numberTokenToWords(m.groupValues[1])
            }

        // Clean stray brackets/quotes/extra whitespace
        s = s
            .replace(Regex("[\\[\\]{}()\"*_~`#]"), " ")
            .replace(Regex("\\s+([,.;:!?])"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()

        return s
    }

    internal fun yearToWords(year: Int): String {
        if (year in 2000..2009) {
            return if (year == 2000) "two thousand" else "two thousand ${ONES[year - 2000]}"
        }
        val hi = year / 100
        val lo = year % 100
        val hiWords = intToWords(hi.toLong())
        return when {
            lo == 0 -> "$hiWords hundred"
            lo < 10 -> "$hiWords oh ${ONES[lo]}"
            else -> "$hiWords ${intToWords(lo.toLong())}"
        }
    }

    internal fun ordinalToWords(n: Int): String {
        ORDINAL_ONES[n]?.let { return it }
        ORDINAL_TENS[n]?.let { return it }
        if (n < 100) {
            val t = (n / 10) * 10
            val o = n % 10
            return "${TENS[t / 10]} ${ORDINAL_ONES[o] ?: "${ONES[o]}th"}"
        }
        val h = n / 100
        val rem = n % 100
        return if (rem == 0) {
            "${ONES[h]} hundredth"
        } else {
            "${ONES[h]} hundred ${ordinalToWords(rem)}"
        }
    }

    internal fun numberTokenToWords(raw: String): String {
        val clean = raw.replace(",", "")
        val parts = clean.split('.')
        val intPart = parts[0].toLongOrNull() ?: return raw
        val base = intToWords(intPart)
        if (parts.size == 1) return base
        val decDigits = parts[1].mapNotNull { ch ->
            if (ch in '0'..'9') ONES[ch - '0'] else null
        }.joinToString(" ")
        return if (decDigits.isNotEmpty()) "$base point $decDigits" else base
    }

    internal fun intToWords(value: Long): String {
        if (value == 0L) return "zero"
        if (value < 0L) return "minus ${intToWords(-value)}"
        if (value >= 1_000_000_000_000L) {
            val t = value / 1_000_000_000_000L
            val r = value % 1_000_000_000_000L
            return if (r == 0L) "${intToWords(t)} trillion" else "${intToWords(t)} trillion ${intToWords(r)}"
        }
        if (value >= 1_000_000_000L) {
            val b = value / 1_000_000_000L
            val r = value % 1_000_000_000L
            return if (r == 0L) "${intToWords(b)} billion" else "${intToWords(b)} billion ${intToWords(r)}"
        }
        if (value >= 1_000_000L) {
            val m = value / 1_000_000L
            val r = value % 1_000_000L
            return if (r == 0L) "${intToWords(m)} million" else "${intToWords(m)} million ${intToWords(r)}"
        }
        if (value >= 1_000L) {
            val th = value / 1_000L
            val r = value % 1_000L
            return if (r == 0L) "${intToWords(th)} thousand" else "${intToWords(th)} thousand ${intToWords(r)}"
        }
        val n = value.toInt()
        if (n < 20) return ONES[n]
        if (n < 100) {
            val t = TENS[n / 10]
            val o = n % 10
            return if (o == 0) t else "$t ${ONES[o]}"
        }
        val h = ONES[n / 100]
        val r = n % 100
        return if (r == 0) "$h hundred" else "$h hundred ${intToWords(r.toLong())}"
    }
}
