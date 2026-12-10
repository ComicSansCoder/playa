package app.playa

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
    /** Shared playlists: mirrored from Spotify, Apple Music or YouTube. */
    val shared by lazy { app.playa.importer.SharedSync(this, db.dao(), library, secrets, scope) }
    lateinit var musicBrainz: MusicBrainz; private set
    lateinit var tagWriter: TagWriter; private set
    lateinit var downloads: app.playa.download.Downloads; private set
    lateinit var network: app.playa.online.NetworkWatch; private set
    lateinit var extractor: app.playa.online.ExtractorCheck; private set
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

    /** A message for the screen, from work done in the background (shown once). */
    val notice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Streams in playlists that are now on the phone as files are replaced by the files. Returns how many. */
    private suspend fun replaceOwnedStreams(): Int {
        val dao = db.dao()
        val pairs = dao.playlistStreams().first().mapNotNull { s -> library.owned(s)?.let { s to it } }
        pairs.forEach { (s, f) -> dao.replaceStream(s.key, f) }
        return pairs.size
    }

    /** How many files the last automatic tagging wrote (shown once as a message). */
    val autoTagged = kotlinx.coroutines.flow.MutableStateFlow(0)

    val player: VlcPlayer by lazy {
        VlcPlayer(this, settings.replayGain.value).also {
            app.playa.playback.Memory(it, app.playa.playback.QueueStore(this), db.dao(), scope).start()
            app.playa.widget.PlayaWidget.follow(this, it)
            // Streams you already own play from the file.
            it.localFor = { t -> library.owned(t) }
            it.allowLocal = { u -> library.allowed(u) }
            app.playa.playback.Interruptions(this, it).start()
            settings.replayGain.onEach { m -> it.setReplayGain(m) }.launchIn(scope)
            settings.equalizer.onEach { e -> it.setEqualizer(e) }.launchIn(scope)
        }
    }
    val sleep by lazy { app.playa.playback.SleepTimer(player, scope) }

    /**
     * The library's songs: the files, and (if Settings say so, and not offline only) the streams
     * saved in playlists that aren't on the phone as files.
     */
    val songs: kotlinx.coroutines.flow.StateFlow<List<app.playa.data.Track>> by lazy {
        kotlinx.coroutines.flow.combine(library.library, db.dao().playlistStreams(), settings.libraryStreams, settings.offlineOnly) { lib, saved, on, off ->
            if (!on || off) lib.songs else lib.songs + saved.filter { library.owned(it) == null }.distinctBy { it.key }
        }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, library.library.value.songs)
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
        musicBrainz = MusicBrainz { settings.mbContact.value }
        tagWriter = TagWriter(this)
        network = app.playa.online.NetworkWatch(this)
        downloads = app.playa.download.Downloads(this, scope, settings, tagWriter, network) { library.refresh() }
        autoTagger = app.playa.tagger.AutoTagger(musicBrainz, tagWriter, db.dao(), { settings.namingScript.value }, { settings.libraryFolder.value })
        library.onFresh = { fresh ->
            // New files that are songs saved as streams take the streams' place in playlists.
            val n = replaceOwnedStreams()
            if (n > 0) notice.value = if (n == 1) "1 stream in your playlists is now the file" else "$n streams in your playlists are now the files"
            if (settings.autoTag.value && !settings.offlineOnly.value) {
                val log = autoTagger.run(fresh)
                settings.logAutoTag(log)
                val done = log.count { it.startsWith("✓") }
                if (done > 0) { autoTagged.value = done; library.refresh() }
            }
        }
        artists = app.playa.discover.Artists(this, musicBrainz, tagWriter, library)
        releases = app.playa.discover.Releases(this, scope, musicBrainz, artists, library, settings)
        releases.daily()
        // After the scan: count untagged files, and (once a day) look for new releases.
        extractor = app.playa.online.ExtractorCheck(this, scope)
        Online.newerExtractor = { extractor.newer.value }
        library.onScanned = { countUntagged(); releases.check(force = false); extractor.check() }
        // Every launch looks for new files (and tags them, if that's on).
        library.refresh()
        lyrics = app.playa.lyrics.LyricsFinder(this, tagWriter)
        // Stream waveforms cost a download each: with Wi-Fi only on, only on Wi-Fi.
        waveforms = app.playa.playback.Waveforms(this) { settings.streamWaveforms.value && (!settings.wifiOnly.value || network.unmetered.value) }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { NetGate.client }))
                add(app.playa.ui.AudioArtFetcher.Factory(this@PlayaApp))
            }
            .build()

    companion object { fun get(c: Context) = c.applicationContext as PlayaApp }
}
