package org.matrix.vector.ui.store

import android.util.Log
import com.google.gson.JsonParser
import java.util.Locale
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A README being read in another language.
 *
 * It names the document and the language it is of, because both can change under it: the detail
 * record replaces the catalogue's entry, and the app's language is the reader's to switch. One
 * that is no longer about what is on screen is simply not shown.
 */
data class ReadmeTranslation(
    val source: String,
    val language: String,
    val step: Step = Step.Working,
) {
    sealed interface Step {
        data object Working : Step

        data object Failed : Step

        data class Done(val html: String) : Step
    }
}

/**
 * Google Translate, through the endpoint its own web clients use.
 *
 * It wants no key, which is why it is this one: a key shipped in an open-source app belongs to
 * everybody. The price is that nothing is promised about it, so every answer is checked to be the
 * one that was asked for and anything else is a failure the reader is told about.
 */
internal class GoogleTranslate(private val client: OkHttpClient, private val log: StoreLog) {

    /** The translation of each of [texts], or null when it could not be had. Blocking. */
    fun translate(texts: List<String>, language: String, html: Boolean): List<String>? {
        val url = "$ENDPOINT?client=gtx&sl=auto&format=${if (html) "html" else "text"}&tl=${code(language)}"
        val body = FormBody.Builder().apply { texts.forEach { add("q", it) } }.build()
        return try {
            client.newCall(Request.Builder().url(url).post(body).build()).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                // One [translation, detected language] for each text.
                val answers =
                    JsonParser.parseString(response.body.string()).asJsonArray.map {
                        it.asJsonArray[0].asString
                    }
                check(answers.size == texts.size) { "${answers.size} answers to ${texts.size}" }
                answers
            }
        } catch (e: Exception) {
            log.log(Log.WARN, "store: translation unavailable", e)
            null
        }
    }

    /** The service's name for a language, which keeps a region only where it tells two apart. */
    private fun code(tag: String): String {
        val locale = Locale.forLanguageTag(tag)
        // Not `language`, which on older platforms is still the superseded code for Hebrew and
        // Indonesian.
        val language = locale.toLanguageTag().substringBefore('-')
        return when {
            language == "zh" ->
                if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-TW"
                else "zh-CN"
            language == "pt" && locale.country == "PT" -> "pt-PT"
            else -> language
        }
    }

    private companion object {
        const val ENDPOINT = "https://translate.googleapis.com/translate_a/t"
    }
}
