package app.playa.online

import app.playa.data.Owned
import app.playa.data.Track
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.soundcloud.linkHandler.SoundcloudSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** Bridges NewPipeExtractor to OkHttp, through the NetGate. */
private object GateDownloader : Downloader() {
    override fun execute(request: Request): Response {
        NetGate.check()
        val body = request.dataToSend()?.toRequestBody()
        val b = okhttp3.Request.Builder().url(request.url()).method(request.httpMethod(), body)
            .header("User-Agent", NetGate.USER_AGENT)
        request.headers().forEach { (name, values) ->
            b.removeHeader(name); values.forEach { b.addHeader(name, it) }
        }
        NetGate.client.newCall(b.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("Rate limited, try again later", request.url())
            return Response(r.code, r.message, r.headers.toMultimap(), app.playa.data.Limits.text(r.body.byteStream(), app.playa.data.Limits.WEB_PAGE, "The site's page"), r.request.url.toString())
        }
    }
}

enum class Source(val label: String) { YT_MUSIC("YouTube Music"), YOUTUBE("YouTube"), SOUNDCLOUD("SoundCloud"), BANDCAMP("Bandcamp") }

/** An album or playlist found online; [count] is its number of tracks (-1 if unknown). */
data class OnlineAlbum(val name: String, val artist: String, val url: String, val count: Int, val art: String?)

/** A playable audio stream picked for a track. */
data class AudioPick(val url: String, val suffix: String, val mime: String, val progressive: Boolean)

sealed interface UrlResult {
    data class Single(val track: Track) : UrlResult
    data class List(val name: String, val tracks: kotlin.collections.List<Track>, val art: String? = null) : UrlResult
}

object Online {
    @Volatile private var ready = false
    fun init() { if (!ready) synchronized(this) { if (!ready) { NewPipe.init(GateDownloader); ready = true } } }

    private fun service(s: Source): StreamingService = when (s) {
        Source.YT_MUSIC, Source.YOUTUBE -> ServiceList.YouTube
        Source.SOUNDCLOUD -> ServiceList.SoundCloud
        Source.BANDCAMP -> ServiceList.Bandcamp
    }

    private fun filters(s: Source) = when (s) {
        Source.YT_MUSIC -> listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS)
        Source.YOUTUBE -> listOf(YoutubeSearchQueryHandlerFactory.VIDEOS)
        Source.SOUNDCLOUD -> listOf(SoundcloudSearchQueryHandlerFactory.TRACKS)
        Source.BANDCAMP -> emptyList()
    }

    fun bestImage(images: kotlin.collections.List<Image>): String? = images.maxByOrNull { it.height.coerceAtLeast(it.width) }?.url

    fun toTrack(i: StreamInfoItem, album: String? = null) =
        Track.web(i.url, i.name, i.uploaderName ?: "", i.duration.coerceAtLeast(0) * 1000, bestImage(i.thumbnails), album)
            .also { t -> if (i.viewCount > 0) { if (views.size > 5000) views.clear(); views[t.key] = i.viewCount } }

    /** Play counts the sites showed beside tracks found this session (by track key), for autoplay's taste for the less known. */
    val views = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Bandcamp has one search for everything (tracks, albums, artists, slow to answer): its last
     * answer is kept for a minute, so the album search that follows a track search costs nothing.
     */
    private class Kept(val query: String, val info: SearchInfo, val at: Long)
    @Volatile private var bandcamp: Kept? = null
    private fun bandcampSearch(query: String): SearchInfo {
        bandcamp?.takeIf { it.query == query && System.currentTimeMillis() - it.at < 60_000 }?.let { return it.info }
        val svc = ServiceList.Bandcamp
        return SearchInfo.getInfo(svc, svc.searchQHFactory.fromQuery(query, emptyList(), "")).also { bandcamp = Kept(query, it, System.currentTimeMillis()) }
    }

    /** Blocking; call off the main thread. */
    fun search(query: String, source: Source): kotlin.collections.List<Track> {
        init()
        if (source == Source.BANDCAMP) return bandcampSearch(query).relatedItems.filterIsInstance<StreamInfoItem>().map { toTrack(it) }
        val svc = service(source)
        val handler = svc.searchQHFactory.fromQuery(query, filters(source), "")
        return SearchInfo.getInfo(svc, handler).relatedItems.filterIsInstance<StreamInfoItem>().map { toTrack(it) }
    }

    /** Albums (or playlists, where the site has no albums) for [query]. Blocking. */
    fun searchAlbums(query: String, source: Source): kotlin.collections.List<OnlineAlbum> {
        init()
        val svc = service(source)
        val f = when (source) {
            Source.YT_MUSIC -> listOf(YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS)
            Source.YOUTUBE -> listOf(YoutubeSearchQueryHandlerFactory.PLAYLISTS)
            Source.SOUNDCLOUD -> listOf(SoundcloudSearchQueryHandlerFactory.PLAYLISTS)
            Source.BANDCAMP -> emptyList()
        }
        val info = if (source == Source.BANDCAMP) bandcampSearch(query) else SearchInfo.getInfo(svc, svc.searchQHFactory.fromQuery(query, f, ""))
        val found = info.relatedItems.filterIsInstance<org.schabi.newpipe.extractor.playlist.PlaylistInfoItem>()
            .map { OnlineAlbum(it.name, it.uploaderName ?: "", it.url, it.streamCount.toInt(), bestImage(it.thumbnails)) }
        if (found.isEmpty()) android.util.Log.w("Playa", "album search for $source: ${info.relatedItems.size} items (${info.relatedItems.map { it.javaClass.simpleName }.distinct()}), errors ${info.errors.map { it.toString().take(200) }}")
        if (found.isNotEmpty() || source != Source.YT_MUSIC) return found
        // YouTube Music answers some networks with a page the extractor can't read for albums; YouTube's
        // own search finds the same albums as "Album - Name" playlists made by the artist's Topic channel.
        val yt = svc.searchQHFactory.fromQuery("$query album", listOf(YoutubeSearchQueryHandlerFactory.PLAYLISTS), "")
        return SearchInfo.getInfo(svc, yt).relatedItems.filterIsInstance<org.schabi.newpipe.extractor.playlist.PlaylistInfoItem>()
            .filter { it.streamCount in 2..60 }.take(8)
            .map {
                // "Artist - Album (Full Album)" → artist and album.
                val n = it.name.removePrefix("Album - ").replace(Regex("""(?i)\s*[(\[]?\s*(full album|album version|full ep)\s*[)\]]?"""), "").trim()
                val parts = n.split(" - ", " – ", " • ", limit = 2)
                val (artist, title) = if (parts.size == 2) parts[0].trim() to parts[1].trim() else (it.uploaderName ?: "").removeSuffix(" - Topic") to n
                OnlineAlbum(title.ifBlank { n }, artist, it.url, it.streamCount.toInt(), bestImage(it.thumbnails))
            }
    }

    /** Resolves a pasted link: a single track, or a whole playlist/album. */
    fun openUrl(url0: String, maxItems: Int = 1000): UrlResult {
        init()
        val url = expand(url0)
        val svc = NewPipe.getServiceByUrl(url)
        return when (svc.getLinkTypeByUrl(url)) {
            StreamingService.LinkType.STREAM -> {
                val s = StreamInfo.getInfo(svc, url)
                UrlResult.Single(Track.web(s.url, s.name, s.uploaderName ?: "", s.duration * 1000, bestImage(s.thumbnails)))
            }
            StreamingService.LinkType.PLAYLIST -> playlist(url, maxItems)
            else -> throw IllegalArgumentException("That link is not a track or playlist")
        }
    }

    /** SoundCloud's share links (on.soundcloud.com/…) only point to the track's page: this is where they lead. */
    private fun expand(url: String): String {
        if (runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() != "on.soundcloud.com") return url
        NetGate.client.newCall(okhttp3.Request.Builder().url(url).header("User-Agent", NetGate.USER_AGENT).build()).execute().use { r ->
            val to = r.request.url
            return if (to.host == "soundcloud.com" || to.host.endsWith(".soundcloud.com")) "https://soundcloud.com" + to.encodedPath else url
        }
    }

    fun playlist(url: String, maxItems: Int = 1000): UrlResult.List {
        init()
        val svc = NewPipe.getServiceByUrl(url)
        val info = PlaylistInfo.getInfo(svc, url)
        val items = info.relatedItems.toMutableList()
        var next: Page? = info.nextPage
        var empty = 0
        // A site that keeps saying "more" and gives nothing isn't asked for ever.
        while (Page.isValid(next) && items.size < maxItems && empty < 3) {
            val page = PlaylistInfo.getMoreItems(svc, url, next)
            if (page.items.isEmpty()) empty++ else empty = 0
            items += page.items
            next = page.nextPage
        }
        return UrlResult.List(info.name, items.take(maxItems).map { toTrack(it) }, runCatching { bestImage(info.thumbnails) }.getOrNull())
    }

    /**
     * A mix starting from [t]: YouTube Music's radio for it (a file on the phone is first looked up
     * on YouTube Music), or for SoundCloud and Bandcamp the stream's related tracks. Blocking.
     */
    fun mix(t: Track, max: Int = 50): kotlin.collections.List<Track> {
        init()
        // A file: find the same song on YouTube Music (same title and artist), not just the first result.
        val seed = if (t.isOnline) t.uri
            else search(listOf(t.artist.takeUnless { it == "Unknown artist" }, t.title).filterNotNull().joinToString(" "), Source.YT_MUSIC)
                .firstOrNull { Owned.match(it, Owned.index(listOf(t))) != null }?.uri
                ?: throw IllegalStateException("Couldn't find this song on YouTube Music to start a mix")
        val svc = NewPipe.getServiceByUrl(seed)
        fun id(u: String) = runCatching { svc.streamLHFactory.getId(u) }.getOrDefault(u)
        val seedId = id(seed)
        // Leave out the song the mix starts from (it's already playing).
        fun clean(l: kotlin.collections.List<Track>) = l.filterNot { id(it.uri) == seedId || it.uri == t.uri ||
            (Owned.norm(it.title) == Owned.norm(t.title) && it.artist.contains(t.artist.take(20), true)) }.distinctBy { id(it.uri) }.take(max)
        if (svc.serviceId == ServiceList.YouTube.serviceId) {
            val id = seedId
            // YouTube Music's radio first, then YouTube's own mix.
            for (list in listOf("RDAMVM$id", "RD$id")) {
                val got = runCatching { clean(playlist("https://www.youtube.com/watch?v=$id&list=$list", max + 1).tracks) }.getOrNull()
                if (!got.isNullOrEmpty()) return got
            }
        }
        // Related tracks come from the page itself, so this works even for tracks that can't be streamed.
        val ex = svc.getStreamExtractor(seed).apply { fetchPage() }
        return clean(ex.relatedItems?.items.orEmpty().filterIsInstance<StreamInfoItem>().map { toTrack(it) })
    }

    /**
     * Says what went wrong online in plain words. YouTube changes its pages from time to time and
     * the extractor built into this version of Playa stops understanding them; that's worth saying
     * clearly, since only an update fixes it.
     */
    fun explain(e: Throwable): String = explain(e, 0)
    private fun explain(e: Throwable, depth: Int): String {
        return when (e) {
            is OfflineException -> "Playa is in offline mode, so nothing online can load."
            is ReCaptchaException -> "The site wants a captcha or is limiting requests. Wait a while and try again."
            is org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException -> "YouTube is asking to confirm you're not a bot and is blocking playback for now. Try again later, or on another network."
            is org.schabi.newpipe.extractor.exceptions.UnsupportedContentInCountryException -> "This isn't available in your country."
            is OtherCopy.None -> e.message!!
            is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException -> "This is age-restricted and can't be played without signing in."
            is org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException -> "This isn't available in your country."
            is org.schabi.newpipe.extractor.exceptions.PaidContentException,
            is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException,
            is org.schabi.newpipe.extractor.exceptions.SoundCloudGoPlusContentException -> "This needs a paid subscription on the site."
            is org.schabi.newpipe.extractor.exceptions.PrivateContentException -> "This is private."
            is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException if OtherCopy.isAge(e) -> "This is age-restricted and can't be played without signing in."
            is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException -> "This isn't available any more" + (e.message?.let { ": $it" } ?: ".")
            is StreamInfo.StreamExtractException -> "No playable stream for this track. It may be paid-only or removed."
            is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "No internet connection."
            // A page where an answer should be: Google turning requests away, not a new design.
            is org.schabi.newpipe.extractor.exceptions.ParsingException if e.message?.contains("Got HTML document") == true ->
                "The site is limiting requests from this connection. Wait a while and try again."
            is org.schabi.newpipe.extractor.exceptions.ParsingException,
            is org.schabi.newpipe.extractor.exceptions.ExtractionException ->
                "The site changed its pages. Playa's extractor ($EXTRACTOR) is out of date" +
                    (newerExtractor()?.let { "; $it is out" } ?: "") + "."
            else -> e.cause?.takeIf { it !== e && depth < 8 }?.let { explain(it, depth + 1) } ?: (e.message ?: e.javaClass.simpleName)
        }
    }

    const val EXTRACTOR = "v0.27.1"
    /** The newer extractor release, if one is known (set by the app). */
    @Volatile var newerExtractor: () -> String? = { null }

    /** The audio of [t], from [OtherCopy] if YouTube keeps its own for adults; with [whole], only what can be saved as a file. */
    fun resolveAudio(t: Track, preferTaggable: Boolean = false, whole: Boolean = false): AudioPick = OtherCopy.of(t) { url ->
        resolveAudio(url, preferTaggable).also { if (whole && !it.progressive) error("This track only streams in small pieces (HLS), so it can't be saved") }
    }

    /**
     * Picks the stream to play or save. Progressive http beats HLS/DASH (works with libVLC and
     * plain downloads). [preferTaggable] favours m4a over webm/opus so the tagger can write it.
     * The audio at one address, and only there.
     */
    fun resolveAudio(pageUrl: String, preferTaggable: Boolean = false): AudioPick {
        init()
        val svc = NewPipe.getServiceByUrl(pageUrl)
        // Bandcamp: only the track's page is needed. The full info also reads the album and
        // related pages, about twice as long before the music starts.
        val (audio, hls) = if (svc.serviceId == ServiceList.Bandcamp.serviceId)
            svc.getStreamExtractor(pageUrl).apply { fetchPage() }.let { it.audioStreams to runCatching { it.hlsUrl }.getOrNull() }
            else StreamInfo.getInfo(svc, pageUrl).let { it.audioStreams to it.hlsUrl }
        val usable = audio.filter { it.isUrl }
        val prog = usable.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
        fun score(a: AudioStream): Int {
            val taggable = a.format?.suffix in setOf("m4a", "mp3", "ogg", "flac")
            return a.averageBitrate.coerceAtLeast(a.bitrate / 1000) + if (preferTaggable && taggable) 10_000 else 0
        }
        val pick = (prog.ifEmpty { usable }).maxByOrNull(::score)
        if (pick != null) {
            return AudioPick(pick.content, pick.format?.suffix ?: "m4a", pick.format?.mimeType ?: "audio/mp4",
                pick.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP)
        }
        hls?.takeIf { it.isNotBlank() }?.let { return AudioPick(it, "m3u8", "application/x-mpegURL", false) }
        throw IllegalStateException("No playable audio found for this track")
    }
}
