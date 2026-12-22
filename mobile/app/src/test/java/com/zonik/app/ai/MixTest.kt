package com.zonik.app.ai

import com.zonik.app.data.db.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MixTest {
    private var n = 0
    private fun track(
        artist: String, title: String = "Song ${++n}", genre: String? = null, year: Int? = null,
        album: String = "", starred: Boolean = false, created: String? = null,
    ) = TrackEntity(id = "t${++n}", title = title, artist = artist, genre = genre, year = year,
        album = album, starred = starred, created = created)

    private fun pick(tracks: List<TrackEntity>, r: MixRequest, size: Int = 50) =
        MixPicker.pick(tracks, r, size, Random(1))

    @Test fun `reads a reply with a code fence and text round it`() {
        val r = MixRequest.parse(
            "Here you go:\n```json\n{\"name\":\"90s Hip Hop\",\"artists\":[],\"genres\":[\"hip hop\",\"rap\"]," +
                "\"words\":[],\"year_from\":1990,\"year_to\":\"1999\",\"favorites\":false,\"newest\":false}\n```")!!
        assertEquals(listOf("hip hop", "rap"), r.genres)
        assertEquals(1990, r.yearFrom)
        assertEquals(1999, r.yearTo)
        assertFalse(r.favoritesOnly)
    }

    @Test fun `odd replies`() {
        assertNull(MixRequest.parse("I can't help with that."))
        assertNull(MixRequest.parse("{\"name\": [}"))
        assertTrue(MixRequest.parse("{\"name\":\"Mix\",\"genres\":null,\"year_from\":0}")!!.isEmpty)
        assertEquals(listOf("jazz"), MixRequest.parse("{\"genres\":\"jazz\"}")!!.genres)
        val swapped = MixRequest.parse("{\"year_from\":1989,\"year_to\":1980}")!!
        assertEquals(1980 to 1989, swapped.yearFrom to swapped.yearTo)
    }

    @Test fun `a request with nothing to go on is left to the server`() {
        assertTrue(pick(List(20) { track("A$it", genre = "Rock") }, MixRequest(name = "Mix")).isEmpty())
    }

    @Test fun `genres match whole words in any spelling`() {
        val hipHop = track("A", genre = "Hip-Hop; Pop")
        val rap = track("B", genre = "Pop Rap")
        val trap = track("C", genre = "Trap")
        val got = pick(listOf(hipHop, rap, trap), MixRequest(genres = listOf("hip hop", "rap")))
        assertEquals(setOf(hipHop.id, rap.id), got.map { it.id }.toSet())
    }

    @Test fun `a named artist is the whole mix when there is enough`() {
        val beck = List(15) { track("Beck", genre = "Rock") }
        val got = pick(beck + List(40) { track("Other $it", genre = "Rock") },
            MixRequest(artists = listOf("Beck"), genres = listOf("rock")))
        assertEquals(15, got.size)
        assertTrue(got.all { it.artist == "Beck" })
    }

    @Test fun `accents and case do not matter for artists`() {
        assertEquals(1, pick(listOf(track("Beyoncé"), track("Mahalia")), MixRequest(artists = listOf("beyonce"))).size)
    }

    @Test fun `a misheard artist is still found`() {
        val charli = List(14) { track("Charli xcx", genre = "Pop") }
        val tracks = charli + List(40) { track("Other $it", genre = "Pop") } + track("Slowdive", genre = "Pop")
        for (said in listOf("Charlie XCX", "Charli X C X", "Charly xcx")) {
            val got = pick(tracks, MixRequest(artists = listOf(said), genres = listOf("pop")))
            assertEquals(said, charli.map { it.id }.toSet(), got.map { it.id }.toSet())
        }
        // Short names are too easy to mistake for one another.
        assertTrue(pick(listOf(track("Muse")), MixRequest(artists = listOf("Muso"))).isEmpty())
    }

    @Test fun `someone who is not in the library is left to the server`() {
        val pop = List(30) { track("Pop $it", genre = "Pop") }
        val r = MixRequest(artists = listOf("Saturday Night Live"), genres = listOf("pop"))
        assertTrue(MixPicker.pick(pop, r, 20, Random(1), "play Saturday Night Live songs").isEmpty())
        // Artists the model added itself don't stop a mix by genre.
        assertEquals(20, MixPicker.pick(pop, r, 20, Random(1), "play cheerful pop").size)
    }

    @Test fun `a theme keeps to the theme`() {
        val xmas = List(14) { track("X$it", title = "Christmas $it", genre = "Jazz") }
        val got = pick(xmas + List(50) { track("J$it", genre = "Jazz") },
            MixRequest(genres = listOf("jazz"), words = listOf("christmas")))
        assertEquals(xmas.map { it.id }.toSet(), got.map { it.id }.toSet())
    }

    @Test fun `years and favorites are strict`() {
        val a = track("A", year = 1985, starred = true)
        val tracks = listOf(a, track("B", year = 1985), track("C", year = 1995, starred = true), track("D", starred = true))
        assertEquals(listOf(a.id), pick(tracks, MixRequest(yearFrom = 1980, yearTo = 1989, favoritesOnly = true)).map { it.id })
    }

    @Test fun `one artist does not fill a genre mix, repeat or play back to back`() {
        val big = List(60) { track("Big", genre = "Rock", starred = true) } + track("Big", title = "Twice", genre = "Rock") +
            track("Big", title = "TWICE", genre = "Rock")
        val got = pick(big + List(60) { track("Band $it", genre = "Rock") }, MixRequest(genres = listOf("rock")))
        assertEquals(50, got.size)
        assertEquals(5, got.count { it.artist == "Big" })
        assertTrue(got.zipWithNext().none { (x, y) -> x.artist == y.artist })
    }

    @Test fun `newest goes by the date added`() {
        val tracks = List(80) { track("A$it", created = "2026-%02d-%02d".format(it / 28 + 1, it % 28 + 1)) }
        assertEquals(tracks.takeLast(10).map { it.id }.toSet(), pick(tracks, MixRequest(newest = true), 10).map { it.id }.toSet())
    }

    @Test fun `a kind of music is a mix, a song or artist is not`() {
        for (q in listOf("something calm for reading", "Eighties rock", "90s hip hop", "1980's hits", "road trip music"))
            assertTrue(q, MixRequest.wantsMix(q))
        for (q in listOf("Espresso by Sabrina Carpenter", "Metallica", "Fleetwood Mac Rumours", "1999 by Prince"))
            assertFalse(q, MixRequest.wantsMix(q))
    }

    @Test fun `common genres are split and counted`() {
        val got = MixPicker.commonGenres(listOf(track("A", genre = "Pop; Rock"), track("B", genre = "rock"), track("C")))
        assertEquals(listOf("rock", "pop"), got)
        assertTrue("rock, pop" in MixRequest.prompt("play something", got))
    }
}
