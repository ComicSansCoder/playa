package app.playa.data

import java.lang.Character.UnicodeScript
import java.text.Normalizer

/** Names in any writing system, made comparable. */
object Script {
    /** Brackets of every kind, with what's in them: ( ) [ ] { } and, after folding, 「 」『 』【 】〈 〉《 》〔 〕. */
    val BRACKETS = Regex("""\s*[(\[{「『【〈《〔〖«][^)\]}」』】〉》〕〗»]*[)\]}」』】〉》〕〗»]""")
    private val JOINED = setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL, UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER, UnicodeScript.MYANMAR)
    private val LETTERS = mapOf('ß' to "ss", 'ø' to "o", 'đ' to "d", 'ł' to "l", 'æ' to "ae", 'œ' to "oe", 'ı' to "i", 'ð' to "d", 'þ' to "th", 'ħ' to "h",
        'ё' to "е", 'ς' to "σ", 'أ' to "ا", 'إ' to "ا", 'آ' to "ا", 'ٱ' to "ا", 'ى' to "ي", 'ی' to "ي", 'ک' to "ك", 'ة' to "ه", 'ـ' to "")

    private fun plain(s: String) = s.all { it.code < 128 }

    /**
     * Lower case, one form for each letter: full-width Ａ and half-width ｱ as usual, accents dropped where
     * they're often left out (Latin, Greek, Arabic, Hebrew) and kept where they make another sound
     * (か / が, की / का).
     */
    fun fold(s: String): String {
        if (plain(s)) return s.lowercase()
        val b = StringBuilder(s.length)
        var on: UnicodeScript? = null
        for (c in Normalizer.normalize(Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT), Normalizer.Form.NFD)) {
            val kind = Character.getType(c).toByte()
            if (kind == Character.NON_SPACING_MARK) { if (on != UnicodeScript.LATIN && on != UnicodeScript.GREEK && on != UnicodeScript.ARABIC && on != UnicodeScript.HEBREW) b.append(c); continue }
            if (Character.isLetter(c)) on = UnicodeScript.of(c.code)
            b.append(c)
        }
        val whole = Normalizer.normalize(b, Normalizer.Form.NFC)
        return buildString(whole.length) { for (c in whole) LETTERS[c]?.let(::append) ?: append(c) }
    }

    /** Without the spaces between letters of writing that has none, or where they come and go (Korean): "夜に 駆ける" is "夜に駆ける". */
    fun close(s: String): String {
        if (plain(s) || ' ' !in s) return s
        return buildString(s.length) {
            for (i in s.indices) if (s[i] != ' ' || i == 0 || i == s.length - 1 || !joined(s[i - 1]) || !joined(s[i + 1])) append(s[i])
        }
    }
    private fun joined(c: Char) = UnicodeScript.of(c.code) in JOINED || (Character.getType(c).toByte() == Character.NON_SPACING_MARK && c.code in 0x0E00..0x17FF)

    fun of(s: String): Set<UnicodeScript> {
        if (plain(s)) return if (s.any { it.isLetter() }) setOf(UnicodeScript.LATIN) else emptySet()
        val out = HashSet<UnicodeScript>()
        s.codePoints().forEach { if (Character.isLetter(it)) UnicodeScript.of(it).let { u -> if (u != UnicodeScript.COMMON && u != UnicodeScript.INHERITED) out += u } }
        // Japanese is written in all three at once.
        if (UnicodeScript.HIRAGANA in out || UnicodeScript.KATAKANA in out) out += UnicodeScript.HAN
        return out
    }
    /** Whether two names share a writing system, so that differing means something. */
    fun comparable(a: String, b: String): Boolean { val x = of(a); val y = of(b); return x.isEmpty() || y.isEmpty() || x.any { it in y } }
    fun latin(s: String) = of(s).let { it.isEmpty() || it == setOf(UnicodeScript.LATIN) }
    /** A name this short still says who it is: 王菲, but not "U2" inside another name. */
    fun telling(s: String) = s.length >= if (s.any { UnicodeScript.of(it.code) in JOINED }) 2 else 3

    /** Written in Latin letters, by Android's own tables; null where there are none (tests on a computer). */
    @Volatile internal var romanise: (String) -> String? = { s ->
        runCatching { synchronized(this) { android.icu.text.Transliterator.getInstance("Any-Latin; Latin-ASCII; Lower")?.transliterate(s) } }.getOrNull()
    }
    private val sounds = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** How [s] sounds in Latin letters, without spaces: "Кино" and "Kino" are both "kino". */
    fun sound(s: String): String {
        if (plain(s)) return s.filter { it.isLetterOrDigit() }
        if (sounds.size > 20_000) sounds.clear()
        return sounds.getOrPut(s) { (romanise(s) ?: s).filter { it.isLetterOrDigit() } }
    }
}
