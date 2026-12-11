package org.matrix.vector.ui.store

/**
 * Translates the prose of an HTML document and nothing else of it.
 *
 * The document is cut at every tag that is not inline, which leaves runs of prose: a paragraph, a
 * list item, a table cell. Each is sent whole, because a sentence cut at its links translates as
 * fragments. Its inline tags go along as numbered markers, so the translation says where each one
 * ended up, and what is put back there is the original tag: no attribute ever leaves the device,
 * and none is taken from the answer. Code is sent as something to leave alone.
 *
 * A marker that comes back missing, doubled or crossed costs that run its sentences rather than
 * its links: it is sent again a text node at a time.
 */
internal class HtmlTranslator(
    /** The translation of each text, in order, or null when the service could not be had. */
    private val send: suspend (List<String>) -> List<String>?
) {

    /** [html] with its prose translated, or null when the service could not be had. */
    suspend fun translate(html: String): String? {
        val pieces = pieces(html)
        val runs = pieces.filterIsInstance<Run>().filter { it.hasWords }

        val whole = runs.filter { it.marked != null }
        val answers = sendAll(whole.map { it.marked.orEmpty() }) ?: return null
        whole.zip(answers).forEach { (run, answer) -> run.translated = run.restore(answer) }

        val texts =
            runs
                .filter { it.translated == null }
                .flatMap { it.tokens.filterIsInstance<Text>() }
                .filter { hasWords(it.raw) }
        val textAnswers = sendAll(texts.map { it.raw.collapsed() }) ?: return null
        texts.zip(textAnswers).forEach { (text, answer) ->
            if (answer.isNotBlank() && '<' !in answer) text.translated = text.raw.withCore(answer.trim())
        }

        return pieces.joinToString("") { it.html }
    }

    private suspend fun sendAll(texts: List<String>): List<String>? {
        val answers = ArrayList<String>(texts.size)
        var from = 0
        while (from < texts.size) {
            var to = from
            var length = 0
            while (
                to < texts.size &&
                    to - from < BATCH_TEXTS &&
                    (to == from || length + texts[to].length <= BATCH_CHARS)
            ) {
                length += texts[to].length
                to++
            }
            answers += send(texts.subList(from, to)) ?: return null
            from = to
        }
        return answers
    }

    private sealed interface Piece {
        val html: String
    }

    private class Literal(override val html: String) : Piece

    private sealed interface Token {
        val raw: String
    }

    private class Text(override val raw: String) : Token {
        var translated: String? = null
    }

    private class Tag(override val raw: String, val name: String, val closes: Boolean) : Token

    private class Code(override val raw: String) : Token

    private class Run(val tokens: List<Token>) : Piece {
        var translated: String? = null

        override val html: String
            get() =
                translated
                    ?: tokens.joinToString("") { (it as? Text)?.translated ?: it.raw }

        private val raw = tokens.joinToString("") { it.raw }

        val hasWords = tokens.any { it is Text && hasWords(it.raw) }

        /** What each marker stands for: the code itself, or a pair of tags. */
        private val markers = ArrayList<Marker>()

        /** The run as it is sent, or null when its tags do not pair up within it. */
        val marked: String? = mark()

        private fun mark(): String? {
            val open = ArrayDeque<Marker>()
            val out = StringBuilder()
            for (token in tokens) {
                when {
                    token is Text -> out.append(token.raw.collapsed())
                    token is Code -> {
                        out.append("<b i=${markers.size} class=\"notranslate\">")
                        out.append(token.raw.replace(ANY_TAG, "")).append("</b>")
                        markers += Marker(token.raw, null)
                    }
                    token is Tag && !token.closes -> {
                        val marker = Marker(token.raw, "</${token.name}>")
                        out.append("<b i=${markers.size}>")
                        markers += marker
                        open.addLast(marker)
                    }
                    token is Tag -> {
                        val marker = open.removeLastOrNull() ?: return null
                        if (marker.close != "</${token.name}>") return null
                        out.append("</b>")
                    }
                }
            }
            return if (open.isEmpty()) out.toString().trim() else null
        }

        /** [received] with the original tags back in place of the markers, or null if it lost any. */
        fun restore(received: String): String? {
            // The service leaves a space between a tag and the punctuation after it.
            val answer = received.replace(SPACED_PUNCTUATION, "</b>")
            val out = StringBuilder()
            val open = ArrayDeque<Marker>()
            val seen = HashSet<Int>()
            var at = 0

            fun text(end: Int): Boolean {
                val text = answer.substring(at, end)
                if ('<' in text) return false
                // Inside code the original stands, whatever came back for it.
                if (open.none { it.close == null }) out.append(text)
                return true
            }

            for (match in MARKER.findAll(answer)) {
                if (!text(match.range.first)) return null
                at = match.range.last + 1
                if (match.value.startsWith("</")) {
                    val marker = open.removeLastOrNull() ?: return null
                    marker.close?.let(out::append)
                } else {
                    val index = match.groupValues[1].toIntOrNull() ?: return null
                    val marker = markers.getOrNull(index) ?: return null
                    if (!seen.add(index)) return null
                    out.append(marker.open)
                    open.addLast(marker)
                }
            }
            if (!text(answer.length)) return null
            if (answer.isBlank() || open.isNotEmpty() || seen.size != markers.size) return null
            return raw.withCore(out.toString().trim())
        }
    }

    private class Marker(val open: String, val close: String?)

    private companion object {
        const val BATCH_TEXTS = 100
        const val BATCH_CHARS = 4000

        /** Tags a sentence runs through. Every other tag ends one. */
        val INLINE =
            setOf(
                "a", "abbr", "b", "cite", "del", "em", "font", "i", "ins", "mark", "q", "s",
                "small", "span", "strong", "sub", "sup", "u",
            )

        /** Elements a sentence runs through with nothing in them to translate. */
        val CODE = setOf("code", "kbd", "samp", "tt", "g-emoji")

        /** A comment, an element whose contents are not prose, or any other tag. */
        val MARKUP =
            Regex(
                "<!--[\\s\\S]*?-->" +
                    "|<(pre|script|style|svg|textarea|code|kbd|samp|tt|g-emoji)\\b[^>]*>" +
                    "[\\s\\S]*?</\\1\\s*>" +
                    "|<(/?)([a-zA-Z][a-zA-Z0-9-]*)(?:\"[^\"]*\"|'[^']*'|[^'\">])*+>",
                RegexOption.IGNORE_CASE,
            )

        val ANY_TAG = Regex("<[^>]*>")
        val MARKER = Regex("<b\\s+i=\"?(\\d+)\"?[^>]*>|</b>")
        val SPACED_PUNCTUATION = Regex("</b>\\s+(?=[.,;:!?)])")
        val SPACES = Regex("\\s+")
        val NOT_WORDS = Regex("https?://\\S+|&#?\\w+;")

        fun hasWords(text: String) = text.replace(NOT_WORDS, "").any { it.isLetter() }

        fun String.collapsed() = replace(SPACES, " ")

        /** [core] between the whitespace this begins and ends with. */
        fun String.withCore(core: String) =
            takeWhile { it.isWhitespace() } + core + takeLastWhile { it.isWhitespace() }

        fun pieces(html: String): List<Piece> {
            val pieces = ArrayList<Piece>()
            val run = ArrayList<Token>()
            var at = 0

            fun text(end: Int) {
                if (end > at) run += Text(html.substring(at, end))
            }
            fun endRun() {
                if (run.isNotEmpty()) pieces += Run(run.toList())
                run.clear()
            }

            for (match in MARKUP.findAll(html)) {
                text(match.range.first)
                at = match.range.last + 1
                val element = match.groupValues[1].lowercase()
                val tag = match.groupValues[3].lowercase()
                when {
                    element in CODE -> run += Code(match.value)
                    tag in INLINE ->
                        run += Tag(match.value, tag, closes = match.groupValues[2].isNotEmpty())
                    else -> {
                        endRun()
                        pieces += Literal(match.value)
                    }
                }
            }
            text(html.length)
            endRun()
            return pieces
        }
    }
}
