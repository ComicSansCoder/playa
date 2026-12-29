package app.playa.tagger

/**
 * A small interpreter for MusicBrainz Picard's tagger script, enough for file naming:
 * %variables%, $functions(args), and \ escapes. As in Picard's file naming, newlines in the
 * script are ignored, "/" written in the script makes folders, and "/" inside tag values is
 * replaced with "_" so a value can't create folders by accident.
 */
object PicardScript {
    fun vars(t: TagSet): Map<String, String> = mapOf(
        "title" to t.title, "artist" to t.artist, "album" to t.album, "albumartist" to t.albumArtist,
        "date" to t.date, "originaldate" to t.date, "year" to t.date.take(4), "genre" to t.genre,
        "tracknumber" to (t.track?.toString() ?: ""), "totaltracks" to (t.trackTotal?.toString() ?: ""),
        "discnumber" to (t.disc?.toString() ?: ""), "totaldiscs" to (t.discTotal?.toString() ?: ""),
        "musicbrainz_recordingid" to (t.mbRecordingId ?: ""), "musicbrainz_albumid" to (t.mbReleaseId ?: ""),
        "musicbrainz_releasegroupid" to (t.mbReleaseGroupId ?: ""), "musicbrainz_artistid" to (t.mbArtistId ?: ""),
        "musicbrainz_albumartistid" to (t.mbAlbumArtistId ?: ""),
        "_multiartist" to if (t.multiArtist) "1" else "",
    )

    /** Evaluates [script] into "folders/name" (no extension), cleaned for use as a path. */
    fun render(script: String, t: TagSet): String {
        val v = vars(t).mapValues { it.value.replace('/', '_') }
        val out = Parser(script.take(MAX_SCRIPT).replace("\r", "").replace("\n", ""), v, 0).run()
        return out.split('/').map(::cleanSegment).filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun cleanSegment(s: String) =
        fit(s.replace(Regex("[\\\\:*?\"<>|\\p{Cntrl}]"), "_").trim())

    private const val MAX_SCRIPT = 20_000
    /** Functions inside functions: far past any real script, well short of running out of stack. */
    private const val MAX_DEPTH = 60
    /** Storage takes names of up to 255 bytes; this leaves room for the extension and "playa-" (see TagWriter). */
    private const val MAX_BYTES = 200

    /**
     * [name] as a file or folder may be called: at most 150 characters and [MAX_BYTES] bytes (Japanese
     * takes 3 a character, an emoji 4), never cut through a character, and not starting with a dot:
     * those are hidden, and the library skips them. Can be empty.
     */
    fun fit(name: String): String {
        val n = if (name.startsWith(".") && name.any { it != '.' }) "_" + name.drop(1) else name
        var bytes = 0; var i = 0
        while (i < n.length && i < 150) {
            val cp = n.codePointAt(i); val len = Character.charCount(cp)
            bytes += when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
            if (bytes > MAX_BYTES || i + len > 150) break
            i += len
        }
        return n.take(i).filterIndexed { k, c -> !c.isSurrogate() || (c.isHighSurrogate() && n.getOrNull(k + 1)?.isLowSurrogate() == true) || (c.isLowSurrogate() && k > 0 && n[k - 1].isHighSurrogate()) }
            .trimEnd('.', ' ')
    }

    private class Parser(val s: String, val vars: Map<String, String>, val depth: Int) {
        var i = 0

        fun run(): String = seq(stopAt = emptySet())

        /** Reads text until one of [stopAt] (at this nesting level) or the end. */
        fun seq(stopAt: Set<Char>): String {
            val b = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                when {
                    c in stopAt -> return b.toString()
                    c == '\\' && i + 1 < s.length -> { b.append(when (s[i + 1]) { 'n' -> '\n'; 't' -> '\t'; else -> s[i + 1] }); i += 2 }
                    c == '%' -> {
                        val end = s.indexOf('%', i + 1)
                        if (end < 0) { b.append(c); i++ } else { b.append(vars[s.substring(i + 1, end).lowercase()] ?: ""); i = end + 1 }
                    }
                    c == '$' -> b.append(call())
                    else -> { b.append(c); i++ }
                }
            }
            return b.toString()
        }

        /** Parses `$name(` and returns the function's result; args are evaluated lazily like Picard's. */
        fun call(): String {
            val open = s.indexOf('(', i)
            if (open < 0) { i++; return "$" }
            val name = s.substring(i + 1, open)
            if (!name.all { it.isLetterOrDigit() || it == '_' }) { i++; return "$" }
            i = open + 1
            val raw = mutableListOf<IntRange>()
            // Record each argument's text span; evaluate later so $if only runs the branch it needs.
            while (i <= s.length) {
                val start = i
                skipArg()
                raw += start until i
                if (i >= s.length) break
                if (s[i] == ',') { i++; continue }
                if (s[i] == ')') { i++; break }
            }
            if (depth >= MAX_DEPTH) return ""
            // Each worked out once at most, however often the function looks at it.
            val args = raw.map { r -> val text = lazy(LazyThreadSafetyMode.NONE) { Parser(s.substring(r.first, r.last + 1), vars, depth + 1).run() }; { text.value } }
            return fn(name.lowercase(), args)
        }

        /** Advances past one argument, respecting nested $f(...) and escapes. */
        fun skipArg() {
            var depth = 0
            while (i < s.length) {
                when (s[i]) {
                    '\\' -> { i = minOf(i + 2, s.length); continue }   // a trailing \ ends the script
                    '(' -> depth++
                    ')' -> if (depth == 0) return else depth--
                    ',' -> if (depth == 0) return
                }
                i++
            }
        }

        fun fn(name: String, a: List<() -> String>): String {
            fun arg(n: Int) = a.getOrNull(n)?.invoke() ?: ""
            fun num(n: Int) = arg(n).trim().toDoubleOrNull()
            fun bool(b: Boolean) = if (b) "1" else ""
            return when (name) {
                "if" -> if (arg(0).isNotEmpty()) arg(1) else arg(2)
                "if2" -> a.asSequence().map { it() }.firstOrNull { it.isNotEmpty() } ?: ""
                "noop" -> ""
                "left" -> arg(0).take((num(1)?.toInt() ?: 0).coerceAtLeast(0))
                "right" -> arg(0).takeLast((num(1)?.toInt() ?: 0).coerceAtLeast(0))
                "num" -> arg(0).trim().toIntOrNull()?.toString()?.padStart((num(1)?.toInt() ?: 0).coerceIn(0, 20), '0') ?: arg(0)
                "gt" -> bool((num(0) ?: return "") > (num(1) ?: return ""))
                "gte" -> bool((num(0) ?: return "") >= (num(1) ?: return ""))
                "lt" -> bool((num(0) ?: return "") < (num(1) ?: return ""))
                "lte" -> bool((num(0) ?: return "") <= (num(1) ?: return ""))
                "eq" -> bool(arg(0) == arg(1))
                "ne" -> bool(arg(0) != arg(1))
                "and" -> bool(a.all { it().isNotEmpty() })
                "or" -> bool(a.any { it().isNotEmpty() })
                "not" -> bool(arg(0).isEmpty())
                "lower" -> arg(0).lowercase()
                "upper" -> arg(0).uppercase()
                "trim" -> arg(0).trim()
                "len" -> arg(0).length.toString()
                "replace" -> arg(0).replace(arg(1), arg(2))
                "firstalphachar" -> arg(0).firstOrNull()?.takeIf { it.isLetter() }?.uppercase() ?: arg(1).ifEmpty { "#" }
                "initials" -> arg(0).split(' ').mapNotNull { it.firstOrNull()?.toString() }.joinToString("")
                "add" -> ((num(0) ?: 0.0) + (num(1) ?: 0.0)).toLong().toString()
                "sub" -> ((num(0) ?: 0.0) - (num(1) ?: 0.0)).toLong().toString()
                else -> ""
            }
        }
    }
}
