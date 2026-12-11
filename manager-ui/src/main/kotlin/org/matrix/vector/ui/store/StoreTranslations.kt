package org.matrix.vector.ui.store

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.matrix.vector.ui.locale.currentLocale

/**
 * The catalogue's own words, in the reader's language.
 *
 * Asked for a text at a time, by the rows that are on screen, and fetched many at a time: the
 * catalogue is thousands of texts of which a reader sees a few dozen. What was fetched is kept on
 * disk, because the same rows are at the top of the list every time it is opened.
 */
class StoreTranslations
internal constructor(
    private val scope: CoroutineScope,
    /** Where to keep what was fetched, or null to keep it only as long as the process lives. */
    private val file: File?,
    private val log: StoreLog,
    private val translate: (texts: List<String>, language: String) -> List<String>?,
) {
    private data class Text(val text: String, val language: String)

    private val _known = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())

    /** By language, then by the original text. */
    val known: StateFlow<Map<String, Map<String, String>>> = _known.asStateFlow()

    /** What was asked for and not fetched yet, oldest first. Also the lock on [working]. */
    private val wanted = LinkedHashSet<Text>()
    private var working = false
    private var loaded = false

    fun want(text: String, language: String) {
        if (isKnown(Text(text, language))) return
        synchronized(wanted) {
            // Put last even when it is there already: the row asking is the one on screen.
            wanted.remove(Text(text, language))
            wanted.add(Text(text, language))
            if (working) return
            working = true
        }
        scope.launch(Dispatchers.IO) { work() }
    }

    private fun isKnown(text: Text) = _known.value[text.language]?.containsKey(text.text) == true

    private suspend fun work() {
        if (!loaded) load()
        loaded = true
        while (true) {
            delay(GATHER_MS)
            val batch = synchronized(wanted) { nextBatch().also { working = it.isNotEmpty() } }
            if (batch.isEmpty()) return
            val language = batch.first().language
            val answers = translate(batch.map { it.text }, language)
            if (answers == null) {
                // Dropped rather than tried again here: a row that is still wanted says so the
                // next time it is on screen, by which time there may be a network.
                synchronized(wanted) {
                    wanted.clear()
                    working = false
                }
                return
            }
            val fetched =
                batch.zip(answers).associate { (asked, answer) ->
                    asked.text to answer.ifBlank { asked.text }
                }
            _known.value += language to (_known.value[language].orEmpty() + fetched)
            save()
        }
    }

    /** The newest requests that fit in one, all in one language; empty when there are none. */
    private fun nextBatch(): List<Text> {
        wanted.removeAll { isKnown(it) }
        val batch = ArrayList<Text>()
        var length = 0
        for (text in wanted.toList().asReversed()) {
            if (batch.size == BATCH_TEXTS) break
            if (batch.isNotEmpty() && text.language != batch.first().language) continue
            if (batch.isNotEmpty() && length + text.text.length > BATCH_CHARS) break
            length += text.text.length
            batch += text
        }
        wanted.removeAll(batch.toSet())
        return batch
    }

    private fun load() {
        val file = file?.takeIf { it.exists() } ?: return
        runCatching {
                _known.value =
                    JsonParser.parseString(file.readText()).asJsonObject.entrySet().associate {
                        (language, texts) ->
                        language to
                            texts.asJsonObject.entrySet().associate { (text, translation) ->
                                text to translation.asString
                            }
                    }
            }
            .onFailure { log.log(Log.WARN, "store: saved translations unreadable", it) }
    }

    private fun save() {
        val file = file ?: return
        runCatching {
                val json = JsonObject()
                for ((language, texts) in _known.value) {
                    val entries = JsonObject()
                    // The oldest go first; a summary that was edited is never asked for again.
                    val surplus = (texts.size - MAX_SAVED).coerceAtLeast(0)
                    for ((text, translation) in texts.entries.drop(surplus)) {
                        entries.addProperty(text, translation)
                    }
                    json.add(language, entries)
                }
                val next = File(file.path + ".new")
                next.writeText(json.toString())
                check(next.renameTo(file)) { "could not replace ${file.name}" }
            }
            .onFailure { log.log(Log.WARN, "store: translations not saved", it) }
    }

    private companion object {
        /** Long enough for one screen's rows to ask together. */
        const val GATHER_MS = 150L
        const val BATCH_TEXTS = 100
        const val BATCH_CHARS = 4000
        const val MAX_SAVED = 5000
    }
}

/** [text] in the app's language, or as it is until that arrives; null translations leave it be. */
@Composable
internal fun StoreTranslations?.of(text: String): String {
    if (this == null || text.none { it.isLetter() }) return text
    val language = currentLocale().toLanguageTag()
    val known by known.collectAsState()
    LaunchedEffect(text, language) { want(text, language) }
    return known[language]?.get(text) ?: text
}

/**
 * The same for a module's title, unless it is a name.
 *
 * The field holds either, and nothing says which. A few words in the Latin alphabet are taken to
 * be a name: translated, it is one the reader has never seen and could not look up.
 */
@Composable
internal fun StoreTranslations?.ofTitle(title: String): String {
    val name =
        title.trim().split(' ').size <= NAME_WORDS &&
            title.all {
                !it.isLetter() ||
                    Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN
            }
    return if (name) title else of(title)
}

private const val NAME_WORDS = 3
