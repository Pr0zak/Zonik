package com.zonik.app.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What a request like "chill eighties stuff for cooking" means in terms of the library.
 * The model only fills this in; the songs are chosen by [MixPicker], so it can't invent any.
 */
data class MixRequest(
    val name: String = "",
    val artists: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    /** A theme to look for in titles, albums and genres, such as "christmas". */
    val words: List<String> = emptyList(),
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val favoritesOnly: Boolean = false,
    val newest: Boolean = false,
) {
    /** Nothing to go on: the server may understand the request better. */
    val isEmpty: Boolean
        get() = artists.isEmpty() && genres.isEmpty() && words.isEmpty() &&
            yearFrom == null && yearTo == null && !favoritesOnly && !newest

    companion object {
        /** [genres] are the library's own names, commonest first, so the answer uses them. */
        fun prompt(request: String, genres: List<String>): String = """
            |You turn a spoken music request into search filters for a personal music library.
            |Reply with one JSON object and nothing else.
            |
            |Fields:
            |"name": a short title for the mix, 2 to 4 words
            |"artists": artists named in the request. If it asks for music like an artist, add up to 8 similar artists. Otherwise []
            |"genres": up to 6 genres from the list below that suit the genre, mood or activity. [] if the request only names an artist
            |"words": up to 4 single words to find in song or album titles, only for a theme such as christmas or halloween. Otherwise []
            |"year_from", "year_to": years if a decade or period is named, otherwise null
            |"favorites": true only if the request asks for favorite or liked songs
            |"newest": true only if the request asks for new or recently added songs
            |
            |Genres in the library: ${genres.joinToString(", ")}
            |
            |Request: play nineties hip hop
            |{"name":"90s Hip Hop","artists":[],"genres":["hip hop","rap"],"words":[],"year_from":1990,"year_to":1999,"favorites":false,"newest":false}
            |Request: something calm for reading
            |{"name":"Calm Reading","artists":[],"genres":["ambient","classical","jazz"],"words":[],"year_from":null,"year_to":null,"favorites":false,"newest":false}
            |Request: ${request.replace('\n', ' ').take(300)}
            |""".trimMargin()

        private val mixWords = setOf(
            "something", "anything", "stuff", "music", "songs", "tunes", "tracks", "mix", "playlist", "vibes",
            "chill", "calm", "mellow", "relaxing", "upbeat", "energetic", "happy", "sad",
        )
        private val decade = Regex("""\b(?:(?:19|20)?\d0'?s|(?:twent|thirt|fort|fift|sixt|sevent|eight|ninet)ies)\b""")

        /** Asks for a kind of music ("something calm", "eighties rock") rather than one song or album. */
        fun wantsMix(query: String): Boolean {
            val q = query.lowercase()
            return decade.containsMatchIn(q) || q.split(Regex("[^\\p{L}\\p{N}]+")).any { it in mixWords }
        }

        private val json = Json { isLenient = true; ignoreUnknownKeys = true }

        /** Reads the model's reply, with or without text or a code fence round the JSON. */
        fun parse(reply: String): MixRequest? {
            val start = reply.indexOf('{')
            val end = reply.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val o = try {
                json.parseToJsonElement(reply.substring(start, end + 1)) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null
            return MixRequest(
                name = o["name"].text().orEmpty().take(60),
                artists = o["artists"].list(8),
                genres = o["genres"].list(6),
                words = o["words"].list(4),
                yearFrom = o["year_from"].year(),
                yearTo = o["year_to"].year(),
                favoritesOnly = o["favorites"].text() == "true",
                newest = o["newest"].text() == "true",
            ).let { r ->
                val (a, b) = r.yearFrom to r.yearTo
                if (a != null && b != null && a > b) r.copy(yearFrom = b, yearTo = a) else r
            }
        }

        private fun JsonElement?.text(): String? =
            (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

        private fun JsonElement?.list(max: Int): List<String> = when (this) {
            is JsonArray -> mapNotNull { it.text() }
            else -> listOfNotNull(text())
        }.distinct().take(max)

        private fun JsonElement?.year(): Int? =
            text()?.toDoubleOrNull()?.toInt()?.takeIf { it in 1900..2100 }
    }
}
