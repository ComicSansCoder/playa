package app.playa

import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import android.app.Application
import android.content.Context
import androidx.media3.common.util.UnstableApi
import app.playa.data.LocalLibrary
import app.playa.data.MusicDb
import app.playa.data.Settings
import app.playa.importer.NewPipeImport
import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.playback.VlcPlayer
import app.playa.tagger.MusicBrainz
import app.playa.tagger.TagWriter
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flatMapLatest

@UnstableApi
class PlayaApp : Application(), SingletonImageLoader.Factory {
    // A background job that fails is logged; it doesn't take the app (and the music) down with it.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e("Playa", "background job failed", e) })
    lateinit var settings: Settings; private set
    lateinit var db: MusicDb; private set
    lateinit var library: LocalLibrary; private set
    lateinit var newPipeImport: NewPipeImport; private set
    lateinit var appleImport: app.playa.importer.AppleMusicImport; private set
    /** The user's own Spotify / Apple Music keys, encrypted. */
    val secrets by lazy { app.playa.data.Secrets(this) }
    /** Deleted playlists, for Undo in History. */
    val trash by lazy { app.playa.data.PlaylistTrash(filesDir) }
    /** Shared playlists: mirrored from Spotify, Apple Music or YouTube. */
    val shared by lazy { app.playa.importer.SharedSync(this, db.dao(), library, secrets, scope) }
    lateinit var musicBrainz: MusicBrainz; private set
    lateinit var tagWriter: TagWriter; private set
    lateinit var downloads: app.playa.download.Downloads; private set
    lateinit var network: app.playa.online.NetworkWatch; private set
    lateinit var extractor: app.playa.online.ExtractorCheck; private set
    /** Whether a newer Playa is out, looked up once a day. */
    lateinit var updates: app.playa.online.UpdateCheck; private set
    lateinit var waveforms: app.playa.playback.Waveforms; private set
    lateinit var lyrics: app.playa.lyrics.LyricsFinder; private set
    lateinit var autoTagger: app.playa.tagger.AutoTagger; private set
    lateinit var artists: app.playa.discover.Artists; private set
    lateinit var releases: app.playa.discover.Releases; private set
    /** Files in the library without MusicBrainz tags (null until counted), for the library's status line. */
    val untaggedCount = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)
    /** uri + modified time → whether the file has a MusicBrainz ID, so unchanged files aren't read again. */
    private val tagged = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private suspend fun countUntagged() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val songs = library.library.value.songs
        // Files Playa has just tagged changed inside; read them again.
        tagged.keys.removeIf { it.substringBeforeLast('@') in tagWriter.written }
        val todo = songs.filter { !tagged.containsKey("${it.uri}@${it.addedAt}") }
        autoTagger.untaggedKeys(todo).let { missing -> todo.forEach { tagged["${it.uri}@${it.addedAt}"] = it.key !in missing } }
        untaggedCount.value = songs.count { tagged["${it.uri}@${it.addedAt}"] == false }
    }

    /** Streams kept on the phone (see Settings → Online). */
    val cache by lazy { app.playa.playback.StreamCache(this, scope) }

    /** Songs and files other apps ask Playa to play. */
    val requests by lazy { Requests(this) }

    /** A message for the screen, from work done in the background (shown once). */
    val notice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Streams in playlists that are now on the phone as files are replaced by the files. Returns how many. */
    private suspend fun replaceOwnedStreams(): Int {
        val dao = db.dao()
        val pairs = dao.libraryStreams().first().mapNotNull { s -> library.owned(s)?.let { s to it } }
        pairs.forEach { (s, f) -> dao.replaceStream(s.key, f) }
        return pairs.size
    }

    private val changes = mutableListOf<Pair<String, String>>()
    private var changeJob: kotlinx.coroutines.Job? = null
    /**
     * Playa wrote tags to a file ([old] address, [new] one if it moved): the library reads just that
     * file again. Files written one after another are taken together.
     */
    fun fileChanged(old: String, new: String) {
        synchronized(changes) { changes += old to new }
        scope.launch {
            if (old != new) player.readdress(old, new)
            changeJob?.cancel()
            changeJob = launch {
                kotlinx.coroutines.delay(150)
                val all = synchronized(changes) { changes.toList().also { changes.clear() } }
                // Its own job: a later change must not stop this one half way.
                scope.launch { library.touched(all) }
            }
        }
    }

    /** How many files the last automatic tagging wrote (shown once as a message). */
    val autoTagged = kotlinx.coroutines.flow.MutableStateFlow(0)

    val player: VlcPlayer by lazy {
        VlcPlayer(this, settings.replayGain.value).also {
            val resume = app.playa.playback.Resume(this, { settings.resumeLong.value }, { settings.resumeMinutes.value * 60_000L })
            it.resumeAt = { t -> resume.at(t.key, t.durationMs) }
            app.playa.playback.Memory(it, app.playa.playback.QueueStore(this), db.dao(), scope, resume).start()
            app.playa.widget.PlayaWidget.follow(this, it)
            // Streams you already own play from the file.
            it.localFor = { t -> library.owned(t) }
            it.cache = cache
            it.addListener(object : androidx.media3.common.Player.Listener {
                override fun onEvents(player: androidx.media3.common.Player, events: androidx.media3.common.Player.Events) {
                    if (events.containsAny(androidx.media3.common.Player.EVENT_TIMELINE_CHANGED, androidx.media3.common.Player.EVENT_MEDIA_ITEM_TRANSITION)) cache.queueChanged()
                }
            })
            app.playa.playback.Awake(this, it)
            it.allowLocal = { u -> library.allowed(u) || requests.allowed(u) }
            val interruptions = app.playa.playback.Interruptions(this, it).also { i -> i.start() }
            settings.pauseForOthers.onEach { on -> interruptions.setFocus(on) }.launchIn(scope)
            settings.replayGain.onEach { m -> it.setReplayGain(m) }.launchIn(scope)
            // The old preset choice becomes slider values, once.
            settings.equalizer.value.takeIf { e -> e != "Off" }?.let { name ->
                it.presetBands(name)?.let { b -> settings.setEqBands(b); settings.setEqOn(true) }
                settings.setEqualizer("Off")
            }
            kotlinx.coroutines.flow.combine(settings.eqOn, settings.eqBands) { on, b -> if (on) app.playa.data.Settings.EqText.bands(b, it.equalizerBands.size) else null }
                .onEach { b -> it.setEqualizer(b) }.launchIn(scope)
        }
    }
    val sleep by lazy { app.playa.playback.SleepTimer(player, scope) }
    /** Adds more when the queue runs out (see the ∞ line under the queue). */
    val autoplay by lazy { app.playa.discover.Autoplay(this).also { it.start() } }

    /** With Offline only on, what's in the cache (it can still play); null while it's off. */
    private val cachedOnly by lazy {
        kotlinx.coroutines.flow.combine(settings.offlineOnly, cache.state) { off, c -> if (off) c.names else null }
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, if (settings.offlineOnly.value) emptySet() else null)
    }

    /**
     * The library's songs: the files, and (if Settings say so, and not offline only) the streams
     * saved in playlists or starred that aren't on the phone as files; offline only, just the cached ones.
     */
    val songs: kotlinx.coroutines.flow.StateFlow<List<app.playa.data.Track>> by lazy {
        kotlinx.coroutines.flow.combine(library.library, db.dao().libraryStreams(), settings.libraryStreams, cachedOnly) { lib, saved, on, only ->
            if (!on) lib.songs else lib.songs + saved.filter { library.owned(it) == null && (only == null || cache.has(it)) }.distinctBy { it.key }
        }.flowOn(Dispatchers.Default)   // matching streams with files takes a while the first time
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())
    }

    /** When each track was last heard, for the library's "Played" order (null until read). */
    val lastHeard: kotlinx.coroutines.flow.StateFlow<List<app.playa.data.Heard>?> by lazy {
        db.dao().lastHeard().stateIn(scope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(60_000), null)
    }

    /** Starred tracks: the files, and every starred stream (offline only, the cached ones), whether or not streams are listed in the library. */
    val starred: kotlinx.coroutines.flow.StateFlow<List<app.playa.data.Track>> by lazy {
        kotlinx.coroutines.flow.combine(library.library, db.dao().starredStreams(), db.dao().starKeys(), cachedOnly) { lib, streams, keys, only ->
            val stars = keys.toHashSet()
            // A stream that's on the phone too shows once, as the file, if that's starred as well.
            lib.songs.filter { "t:${it.key}" in stars } + streams.filter { s -> (only == null || cache.has(s)) && library.owned(s)?.let { "t:${it.key}" in stars } != true }
        }.flowOn(Dispatchers.Default)   // matching streams with files takes a while the first time
            .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())
    }

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this, scope)
        NetGate.offline = settings.offlineOnly.value
        settings.offlineOnly.onEach { off ->
            val was = NetGate.offline
            NetGate.offline = off
            if (off && !was) player.offlineNow()
        }.launchIn(scope)
        db = MusicDb.open(this)
        library = LocalLibrary(this, scope) { settings.musicFolders.value }
        library.oldTracks = { db.dao().oldLocalTracks() }
        library.onRekey = { pairs -> pairs.forEach { (old, new) -> library.find(new)?.let { db.dao().rekey(old, it) } } }
        newPipeImport = NewPipeImport(this, db.dao())
        appleImport = app.playa.importer.AppleMusicImport(db.dao(), library)
        newPipeImport.named = settings::prefixed; appleImport.named = settings::prefixed
        musicBrainz = MusicBrainz(java.io.File(cacheDir, "musicbrainz")) { settings.mbContact.value }
        tagWriter = TagWriter(this)
        network = app.playa.online.NetworkWatch(this)
        downloads = app.playa.download.Downloads(this, scope, settings, tagWriter, network) { library.refresh() }
        autoTagger = app.playa.tagger.AutoTagger(musicBrainz, tagWriter, db.dao(), { settings.namingScript.value }, { settings.libraryFolder.value }, ::fileChanged) { notice.value = it }
        library.onFresh = { fresh ->
            // New files that are songs saved as streams take the streams' place in playlists.
            val n = replaceOwnedStreams()
            if (n > 0) notice.value = if (n == 1) "1 stream in your playlists is now the file" else "$n streams in your playlists are now the files"
            if (settings.autoTag.value && !settings.offlineOnly.value) {
                val log = autoTagger.run(fresh)
                settings.logAutoTag(log)
                val done = log.count { it.startsWith("✓") }
                if (done > 0) autoTagged.value = done
            }
        }
        artists = app.playa.discover.Artists(this, scope, musicBrainz, tagWriter, library, { network.unmetered.value }) { urls ->
            urls.forEach { u -> SingletonImageLoader.get(this).enqueue(coil3.request.ImageRequest.Builder(this).data(u)
                .memoryCachePolicy(coil3.request.CachePolicy.DISABLED).size(64).build()) }
        }
        releases = app.playa.discover.Releases(this, scope, musicBrainz, artists, library, settings)
        releases.daily()
        // After the scan: count untagged files, and (once a day) look for new releases.
        extractor = app.playa.online.ExtractorCheck(this, scope)
        updates = app.playa.online.UpdateCheck(filesDir, BuildConfig.VERSION_NAME).also { it.start(scope, settings.offlineOnly) }
        app.playa.online.OtherCopy.onFound = { t, site -> notice.value = "${app.playa.data.Names.shown(t).second} is age-restricted on YouTube: playing another copy (${site.label})" }
        Online.newerExtractor = { extractor.newer.value }
        library.onScanned = {
            countUntagged(); releases.check(force = false); extractor.check()
            // Album artists first, then everyone else in the library, saved streams included.
            val topic = Regex("(?i)\\s*-\\s*topic$")
            artists.warm((library.library.value.albums.map { it.artist } + songs.value.map { it.artist.replace(topic, "").trim() })
                .filter { it.length > 1 && !it.equals("Unknown artist", true) }.distinctBy { it.lowercase() })
        }
        autoDownloads()
        cache.start()
        scope.launch { autoplay }
        if (BuildConfig.DEBUG) { debugAutoBrowse(); debugStalls() }
        app.playa.widget.ListsWidget.follow(this)
        starred   // read from the start: Android Auto and the widget may ask for it before any screen does
        // Every launch looks for new files (and tags them, if that's on).
        library.refresh()
        // Saves cut short last time are finished first thing; the library then reads those files again.
        scope.launch(Dispatchers.IO) { if (tagWriter.recover() > 0) library.refresh() }
        lyrics = app.playa.lyrics.LyricsFinder(this, tagWriter)
        // Stream waveforms cost a download each: with Wi-Fi only on, only on Wi-Fi.
        waveforms = app.playa.playback.Waveforms(this, cache::open) { settings.streamWaveforms.value && (!settings.wifiOnly.value || network.unmetered.value) }
    }

    /**
     * Playlists set to "Download new tracks": every stream in them that isn't on the phone yet is
     * downloaded with Playa (Wi-Fi only if that's set), once; a download that failed isn't retried
     * by itself. Seeker can't be driven this way: it only takes one search at a time, by hand.
     */
    private fun autoDownloads() {
        val dao = db.dao()
        kotlinx.coroutines.flow.combine(settings.autoDownload, settings.offlineOnly, library.library) { keys, off, _ -> if (off) emptySet() else keys }
            .flatMapLatestCompat { keys ->
                val flows = keys.mapNotNull { k ->
                    when {
                        k.startsWith("pl:") -> k.removePrefix("pl:").toLongOrNull()?.let { dao.playlistTracks(it) }
                        k.startsWith("sh:") -> k.removePrefix("sh:").toLongOrNull()?.let { dao.sharedTracks(it) }
                        else -> null
                    }
                }
                if (flows.isEmpty()) kotlinx.coroutines.flow.flowOf(emptyList()) else kotlinx.coroutines.flow.combine(flows) { it.toList().flatten() }
            }
            .onEach { tracks ->
                val tried = downloads.list.value.map { it.track.key }.toSet()
                val want = tracks.filter { it.isOnline && library.owned(it) == null && it.key !in tried }.distinctBy { it.key }
                if (want.isNotEmpty()) downloads.add(want)
            }.launchIn(scope)
    }

    /** Debug builds only: whenever the main thread is held up for over 150 ms, logs for how long and by what (tag PlayaStall). */
    private fun debugStalls() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        kotlin.concurrent.thread(isDaemon = true, name = "stalls") {
            while (true) {
                val seen = java.util.concurrent.CountDownLatch(1)
                val t = System.nanoTime()
                main.post { seen.countDown() }
                if (!seen.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    val at = android.os.Looper.getMainLooper().thread.stackTrace.take(40).joinToString("\n    ")
                    seen.await()
                    android.util.Log.w("PlayaStall", "held up ${(System.nanoTime() - t) / 1_000_000} ms by\n    $at")
                }
                Thread.sleep(50)
            }
        }
    }

    /**
     * Debug builds only: `adb shell am broadcast -a app.playa.DEBUG_AUTO` walks the tree Android
     * Auto sees (through the real session, as a browser) and logs it under the tag PlayaAuto.
     */
    private fun debugAutoBrowse() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val token = androidx.media3.session.SessionToken(c, android.content.ComponentName(c, app.playa.playback.PlaybackService::class.java))
                scope.launch {
                    val b = androidx.media3.session.MediaBrowser.Builder(c, token).buildAsync().await()
                    suspend fun kids(id: String) = b.getChildren(id, 0, 8, null).await().value.orEmpty()
                    val rr = b.getLibraryRoot(null).await(); android.util.Log.i("PlayaAuto", "root result ${rr.resultCode}"); val root = rr.value
                    android.util.Log.i("PlayaAuto", "root ${root?.mediaId} ${root?.mediaMetadata?.title}")
                    kids(root?.mediaId ?: "root").forEach { top ->
                        val under = kids(top.mediaId)
                        android.util.Log.i("PlayaAuto", "${top.mediaMetadata.title} (${top.mediaId}): ${under.size}+ · " + under.take(3).joinToString(" | ") { it.mediaMetadata.title.toString() })
                        under.firstOrNull { it.mediaMetadata.isBrowsable == true }?.let { l ->
                            android.util.Log.i("PlayaAuto", "  ${l.mediaMetadata.title}: " + kids(l.mediaId).take(3).joinToString(" | ") { "${it.mediaMetadata.title} [${it.mediaId.take(40)}]" })
                        }
                    }
                    // With --ez play true: plays the second track of the first album, as the car would.
                    if (i.getBooleanExtra("play", false)) {
                        val album = kids("albums").first()
                        val track = kids(album.mediaId)[1]
                        b.setMediaItem(track); b.prepare(); b.play()
                        kotlinx.coroutines.delay(3000)
                        android.util.Log.i("PlayaAuto", "playing ${b.currentMediaItem?.mediaMetadata?.title} (${b.currentMediaItemIndex + 1} of ${b.mediaItemCount}), state ${b.playbackState}, ${b.isPlaying}")
                    }
                    b.release()
                }
            }
        }
        registerReceiver(r, android.content.IntentFilter("app.playa.DEBUG_AUTO"), RECEIVER_EXPORTED)
        // `am broadcast -a app.playa.DEBUG_SKIP --ei n 20 --ei ms 2500`: queues a mix of files and saved
        // streams and goes through them, logging (PlayaSkip) how long each took to play, or its error.
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val n = i.getIntExtra("n", 20); val ms = i.getIntExtra("ms", 2500).toLong()
                scope.launch {
                    val (on, off) = songs.value.shuffled().partition { it.isOnline }
                    val list = off.take(n - n / 2).zip(on.take(n / 2)).flatMap { listOf(it.first, it.second) }
                    player.playTracks(list)
                    for (k in list.indices) {
                        if (k > 0) player.seekTo(k, 0)
                        val t = System.currentTimeMillis()
                        while (player.currentMediaItemIndex == k && !(player.playbackState == 3 && player.currentPosition > 300) && player.playerError == null && System.currentTimeMillis() - t < 20_000) kotlinx.coroutines.delay(20)
                        android.util.Log.i("PlayaSkip", "$k ${if (list[k].isOnline) "stream" else "file"} ${System.currentTimeMillis() - t} ms ${player.playerError?.message ?: ""} ${list[k].title.take(30)}")
                        kotlinx.coroutines.delay(ms)
                    }
                    player.pause(); android.util.Log.i("PlayaSkip", "done")
                }
            }
        }, android.content.IntentFilter("app.playa.DEBUG_SKIP"), RECEIVER_EXPORTED)
        // `am broadcast -a app.playa.DEBUG_FOCUS --es as gain|transient|duck|release`: asks for audio
        // focus as a separate requester, the way another app would, to test pausing for other media.
        var other: android.media.AudioFocusRequest? = null
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val am = getSystemService(android.media.AudioManager::class.java)
                other?.let { am.abandonAudioFocusRequest(it) }; other = null
                val kind = when (i.getStringExtra("as")) {
                    "gain" -> android.media.AudioManager.AUDIOFOCUS_GAIN
                    "transient" -> android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                    "duck" -> android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                    else -> { android.util.Log.i("PlayaFocus", "released"); return }
                }
                val req = android.media.AudioFocusRequest.Builder(kind).setOnAudioFocusChangeListener { }.build()
                android.util.Log.i("PlayaFocus", "${i.getStringExtra("as")}: ${am.requestAudioFocus(req)}")
                other = req
            }
        }, android.content.IntentFilter("app.playa.DEBUG_FOCUS"), RECEIVER_EXPORTED)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T, R> kotlinx.coroutines.flow.Flow<T>.flatMapLatestCompat(f: (T) -> kotlinx.coroutines.flow.Flow<R>) = flatMapLatest(f)

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { NetGate.client }))
                add(app.playa.ui.AudioArtFetcher.Factory(this@PlayaApp))
            }
            .build()

    companion object { fun get(c: Context) = c.applicationContext as PlayaApp }
}
