package com.zonik.app.ai

import com.zonik.app.data.db.TrackEntity
import java.text.Normalizer
import kotlin.random.Random

/** Chooses the songs for a [MixRequest] from the phone's copy of the library. */
object MixPicker {
    /** Enough matches for a mix that keeps strictly to the named artists or the theme. */
    private const val ENOUGH = 12

    fun pick(
        tracks: List<TrackEntity>,
        request: MixRequest,
        size: Int,
        random: Random = Random.Default,
    ): List<TrackEntity> {
        if (request.isEmpty) return emptyList()
        val artists = request.artists.map(::plain).filter { it.isNotBlank() }
        val genres = request.genres.map(::plain).filter { it.isNotBlank() }
        val words = request.words.map(::plain).filter { it.isNotBlank() }
        val byContent = artists.isNotEmpty() || genres.isNotEmpty() || words.isNotEmpty()

        class Hit(val track: TrackEntity, val artist: Boolean, val word: Boolean, val score: Double)

        var hits = tracks.mapNotNull { t ->
            if (t.markedForDeletion || (request.favoritesOnly && !t.starred)) return@mapNotNull null
            if (request.yearFrom != null || request.yearTo != null) {
                val y = t.year ?: return@mapNotNull null
                if (y < (request.yearFrom ?: 0) || y > (request.yearTo ?: 9999)) return@mapNotNull null
            }
            val artist = artists.isNotEmpty() && plain(t.artist).let { a -> artists.any { it in a } }
            val genre = if (genres.isEmpty()) "" else plain(t.genre.orEmpty())
            val genreHits = genres.count { it in genre }
            val word = words.isNotEmpty() &&
                (plain(t.title) + plain(t.album) + plain(t.genre.orEmpty())).let { s -> words.any { it in s } }
            if (byContent && !artist && !word && genreHits == 0) return@mapNotNull null
            val score = (if (artist) 6.0 else 0.0) + (if (word) 4.0 else 0.0) +
                minOf(genreHits, 2) * 1.5 + (if (t.starred) 1.0 else 0.0) + random.nextDouble() * 3
            Hit(t, artist, word, score)
        }
        // "Play Beck" is Beck, and "Christmas jazz" is Christmas, when there is enough of it.
        if (hits.count { it.word } >= ENOUGH) hits = hits.filter { it.word }
        else if (hits.count { it.artist } >= ENOUGH) hits = hits.filter { it.artist }

        val ranked = if (request.newest) hits.sortedByDescending { it.track.created.orEmpty() }
        else hits.sortedByDescending { it.score }
        val perArtist = if (artists.isNotEmpty()) size else maxOf(3, size / 10)
        return apart(take(ranked.map { it.track }, size, perArtist))
    }

    /** The first [size], at most [perArtist] by one artist unless there is nothing else; one copy of each song. */
    private fun take(ranked: List<TrackEntity>, size: Int, perArtist: Int): List<TrackEntity> {
        val songs = HashSet<String>()
        val counts = HashMap<String, Int>()
        val (chosen, spare) = ranked.filter { songs.add(plain(it.artist) + plain(it.title)) }.partition {
            val n = (counts[it.artist] ?: 0) + 1
            counts[it.artist] = n
            n <= perArtist
        }
        return (chosen + spare).take(size)
    }

    /** Same songs, with one artist's songs kept from following each other where possible. */
    private fun apart(tracks: List<TrackEntity>): List<TrackEntity> {
        val left = tracks.toMutableList()
        val out = ArrayList<TrackEntity>(tracks.size)
        while (left.isNotEmpty()) {
            val last = out.lastOrNull()?.artist
            val i = left.indexOfFirst { it.artist != last }.coerceAtLeast(0)
            out += left.removeAt(i)
        }
        return out
    }

    /** The library's genre names, commonest first ("Hip-Hop; Rap" counts for both). */
    fun commonGenres(tracks: List<TrackEntity>, max: Int = 60): List<String> {
        val counts = HashMap<String, Int>()
        for (t in tracks) for (g in t.genre.orEmpty().split(';', ',', '/')) {
            val name = g.trim().lowercase()
            if (name.length in 2..30) counts[name] = (counts[name] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }.take(max).map { it.key }
    }

    private val marks = Regex("\\p{Mn}+")
    private val breaks = Regex("[^\\p{L}\\p{N}]+")

    /** Lower case, no accents or punctuation, with a space at both ends so "rap" isn't in "trap". */
    internal fun plain(s: String): String {
        val t = breaks.replace(marks.replace(Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD), ""), " ").trim()
        return if (t.isEmpty()) "" else " $t "
    }
}
