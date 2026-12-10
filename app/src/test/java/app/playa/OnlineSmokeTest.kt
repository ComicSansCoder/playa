package app.playa

import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.online.Source
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Hits the real services. Run with -Dplaya.online=true. */
class OnlineSmokeTest {
    @Test fun searchAndResolve() {
        assumeTrue(System.getProperty("playa.online") == "true")
        for (src in Source.entries) {
            val res = runCatching { Online.search("miles davis so what", src) }
            println("[$src] search: " + res.fold({ "${it.size} results; first=${it.firstOrNull()?.let { t -> "${t.title} / ${t.artist} / ${t.uri}" }}" }, { "FAIL ${it.javaClass.simpleName}: ${it.message}" }))
            val first = res.getOrNull()?.firstOrNull() ?: continue
            val pick = runCatching { Online.resolveAudio(first.uri, preferTaggable = true) }
            println("[$src] resolve: " + pick.fold({ "${it.suffix} progressive=${it.progressive}" }, { "FAIL ${it.javaClass.simpleName}: ${it.message}" }))
            pick.getOrNull()?.let { p ->
                val r = NetGate.client.newCall(Request.Builder().url(p.url).header("User-Agent", NetGate.USER_AGENT).header("Range", "bytes=0-65535").build()).execute()
                println("[$src] fetch: HTTP ${r.code}, ${r.body.bytes().size} bytes"); r.close()
            }
        }
    }
}

class MixSmokeTest {
    @Test fun mixes() {
        assumeTrue(System.getProperty("playa.online") == "true")
        for (src in listOf(Source.YT_MUSIC, Source.SOUNDCLOUD)) {
            val first = runCatching { Online.search("miles davis so what", src).first() }.getOrElse { println("[$src] search FAIL ${it.message}"); continue }
            val mix = runCatching { Online.mix(first) }
            println("[$src] mix: " + mix.fold({ "${it.size} tracks; " + it.take(4).joinToString(" | ") { t -> "${t.title} / ${t.artist}" } }, { "FAIL ${it.javaClass.simpleName}: ${Online.explain(it)}" }))
        }
        val local = app.playa.data.Track("local:x", "content://x", "So What", "Miles Davis", durationMs = 562_000)
        println("[local] mix: " + runCatching { Online.mix(local) }.fold({ "${it.size} tracks; " + it.take(3).joinToString(" | ") { t -> t.title } }, { "FAIL ${Online.explain(it)}" }))
    }
}

class SharedSitesSmokeTest {
    @Test fun readsPublicPlaylists() {
        assumeTrue(System.getProperty("playa.online") == "true")
        val sites = app.playa.importer.SharedSites { null }
        for ((svc, url) in listOf(
            "spotify" to "https://open.spotify.com/playlist/37i9dQZF1DX5Ejj0EkURtP",
            "apple" to "https://music.apple.com/us/playlist/todays-hits/pl.f4d106fed2bd41149aaacabb233eb5eb",
            "youtube" to "https://music.youtube.com/playlist?list=PL4fGSI1pDJn6puJdseH2Rt9sMvt9E2M4i",
        )) {
            val r = runCatching { sites.read(svc, url) }
            println("[$svc] " + r.fold({ "name=${it.name} total=${it.total} songs=${it.songs?.size} tracks=${it.tracks?.size} art=${it.art?.take(60)} first=${(it.songs?.firstOrNull() ?: it.tracks?.firstOrNull())}" },
                { "FAIL ${it.javaClass.simpleName}: ${it.message}" }))
        }
    }
}

/** How long each step takes per site: search, finding the stream, its first bytes. */
class TimingSmokeTest {
    @Test fun timings() {
        assumeTrue(System.getProperty("playa.online") == "true")
        Online.search("warm up", Source.YT_MUSIC)
        for (src in listOf(Source.YT_MUSIC, Source.BANDCAMP)) repeat(2) {
            val t0 = System.currentTimeMillis()
            val first = Online.search("burial archangel", src).first()
            val t1 = System.currentTimeMillis()
            val albums = runCatching { Online.searchAlbums("burial archangel", src).size }.getOrDefault(-1)
            val t2 = System.currentTimeMillis()
            val pick = Online.resolveAudio(first.uri)
            val t3 = System.currentTimeMillis()
            NetGate.client.newCall(Request.Builder().url(pick.url).header("User-Agent", NetGate.USER_AGENT).header("Range", "bytes=0-65535").build()).execute().use { it.body.bytes() }
            val t4 = System.currentTimeMillis()
            println("[$src] search ${t1 - t0} ms, albums($albums) ${t2 - t1} ms, resolve ${t3 - t2} ms, first bytes ${t4 - t3} ms  ${first.uri}")
        }
    }
}

