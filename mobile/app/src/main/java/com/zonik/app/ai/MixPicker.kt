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
        query: String = "",
    ): List<TrackEntity> {
        if (request.isEmpty) return emptyList()
        val asked = request.artists.map(::plain).filter { it.isNotBlank() }
        val artists = inLibrary(asked, tracks)
        // Someone asked for by name who isn't here: genre picks would be a random mix under
        // their name, so leave it to the server.
        if (artists.isEmpty() && asked.any { it in plain(query) }) return emptyList()
        val genres = request.genres.map(::plain).filter { it.isNotBlank() }
        val words = request.words.map(::plain).filter { it.isNotBlank() }
        // Nothing else to go on, and without this the whole library would fit.
        if (asked.isNotEmpty() && artists.isEmpty() && genres.isEmpty() && words.isEmpty()) return emptyList()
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

    /**
     * The [asked] names as the library writes them. Speech and the model misspell names
     * ("Charlie XCX" for Charli xcx), so a name that isn't there takes the closest one.
     */
    private fun inLibrary(asked: List<String>, tracks: List<TrackEntity>): List<String> {
        if (asked.isEmpty()) return emptyList()
        val known = tracks.mapTo(HashSet()) { plain(it.artist) }
        return asked.mapNotNull { name ->
            if (known.any { name in it }) return@mapNotNull name
            val letters = name.replace(" ", "")
            val allowed = when {
                letters.length >= 9 -> 2
                letters.length >= 5 -> 1
                else -> 0 // too short to tell a slip from another name
            }
            known.filter { it.isNotBlank() }
                .map { it to distance(letters, it.replace(" ", ""), allowed) }
                .filter { it.second <= allowed }
                .minByOrNull { it.second }?.first
        }.distinct()
    }

    /** Letters to change, add or drop to get from [a] to [b]; more than [max] is just "more". */
    private fun distance(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        var row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.length + 1)
            next[0] = i + 1
            for (j in b.indices) {
                next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
            }
            row = next
        }
        return row[b.length]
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
