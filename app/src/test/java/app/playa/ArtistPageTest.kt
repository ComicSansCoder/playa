package app.playa

import app.playa.discover.Artists
import app.playa.discover.Release
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ListenBrainz's answer for an artist, and putting MusicBrainz's list together with it. */
class ArtistPageTest {
    @Test fun page() {
        val o = JSONObject("""{"releaseGroups":[
            {"mbid":"a","name":"Untrue","type":"Album","date":"2007-11-05","caa_id":1001004518,"caa_release_mbid":"e08c3db9-fc33-4d4e-b8b7-818d34228bef"},
            {"mbid":"b","name":"Remixes","type":"Album","secondary_types":["Remix"],"date":"2010"},
            {"mbid":"c","name":"Newer","type":"EP","date":"2022-01-06","caa_id":null,"caa_release_mbid":null},
            {"mbid":"d","name":"No date","type":"Single","date":null},
            {"mbid":"e","name":"On air","type":"Broadcast","date":"2012"}],
            "similarArtists":{"artists":[{"name":"Boards of Canada"},{"name":""}]}}""")
        val i = Artists.parsePage(o, "id", "Burial")
        assertEquals(listOf("Newer", "Untrue", "No date"), i.discography.map { it.title })
        assertEquals("https://archive.org/download/mbid-e08c3db9-fc33-4d4e-b8b7-818d34228bef/mbid-e08c3db9-fc33-4d4e-b8b7-818d34228bef-1001004518_thumb250.jpg", i.discography[1].art)
        assertNull(i.discography[0].art)
        assertEquals("", i.discography[2].date)
        // This list puts the musicians on their records first; who's similar is asked for on its own.
        assertEquals(emptyList<String>(), i.similar)
        // An answer with nothing in it isn't an error.
        assertEquals(0, Artists.parsePage(JSONObject("{}"), "id", "x").discography.size)
    }

    @Test fun merged() {
        fun r(id: String, date: String, art: String? = null) = Release(id, id, "x", "Album", date, null, art)
        val m = Artists.merge(listOf(r("a", "2001", "cover"), r("only-here", "1999")), listOf(r("b", "2020", "caa-b"), r("a", "2001-05", "caa-a")))
        assertEquals(listOf("b", "a", "only-here"), m.map { it.id })
        assertEquals("cover", m[1].art)
        assertEquals("2001-05", m[1].date)
    }
}
