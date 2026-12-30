# Playa

A personal, non-commercial music player for Android: libVLC playback, YouTube / YouTube Music /
SoundCloud / Bandcamp via NewPipeExtractor, NewPipe playlist import, and a MusicBrainz tagger in the
spirit of Picard. Colours follow the playing track's cover art.

## Install on your phone
1. On the phone, open the latest release under **Releases** on this page and download `playa-<version>.apk`.
2. Open it. Android asks to allow installs from your browser or file app the first time: allow it, then **Install**.
3. Open Playa, choose your music folder, and that's it. Updates install over the old version the same way.

Needs Android 14 or newer. Playa isn't on the Play Store, so Android Auto may only list it after
you turn on *Unknown sources* in Android Auto's developer settings.

## Build and install (from this folder)
Uses the Android SDK named in `local.properties` and the JDK in `JAVA_HOME` (here both are in `~/android-dev`:
`export JAVA_HOME=~/android-dev/jdk`).

    ./gradlew :app:assembleDebug
    ~/android-dev/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk

Debug builds are what goes on the phone (quick to build, and their files can be inspected with
`adb shell run-as app.playa`). `assembleRelease` makes a smaller, optimised build the same way.

### Signing
Both builds are signed by the `signDebug` / `signRelease` tasks with the release key in
`~/android-dev/playa-signing` (outside the repo, owner-only): `release.jks`, its password in
`store.pass`, and `lineage.bin`, the record that the release key replaces the old debug key
(`~/.android/debug.keystore`, also needed). The phone now only accepts updates signed this way.
**Keep a copy of those files off this laptop**: without them, future updates need an uninstall.
Restore a backup with `tar xzf playa-signing-backup-*.tar.gz -C ~`.
Another location: `./gradlew assembleDebug -Pplaya.signing=/path/to/keystore.properties`.

Tests: `./gradlew :app:testDebugUnitTest` (add `-Dplaya.online=true` to also hit the live services).

Debugging playback: `adb shell run-as app.playa touch files/vlc-verbose`, restart Playa, and libVLC
logs in detail to logcat (tag `VLC`; debug builds only). Delete the file to stop.

## How streams play
libVLC never fetches streams itself. YouTube answers libVLC's own requests only after about 30
seconds, so `StreamRelay` serves each stream to libVLC from the phone's loopback address, fetching
it with OkHttp through NetGate a few megabytes at a time. Each stream gets an unguessable address;
nothing else is served. HLS streams (rare) still go to libVLC directly.

## Using it
- **Offline mode** (the gear, or Settings → Streaming) blocks every network request; the Search tab disappears. Cached
  streams still show and play.
- **Links from other apps**: YouTube, YouTube Music, SoundCloud and Bandcamp links to a track, album
  or playlist open in Playa to play now, queue, star or add to a playlist. Share the link to Playa,
  or (Settings → Streaming → *Open links*) have them open there by themselves.
- **Sharing playlists to Playa**: a Spotify, Apple Music or YouTube playlist link can be kept as it
  is on the site (**Sync**, in the Sync tab on Home, checked when opened) or copied as your own.
- **Music player for the phone**: apps that ask Android to play a song by name can use Playa: it
  plays from your library if it's there, else from YouTube Music. Audio files opened in a file
  manager play in it too. (Pixel's Now Playing only connects to a fixed list of services.)
- **Stream cache** (Settings → Streaming): keeps the streams you play, up to the size you choose
  (1 GB unless changed). On Wi-Fi it also fetches the next 15 in the queue, the 10 latest played, 25
  latest starred, 25 most played and 25 latest added. Cached songs need no connection.
- **Widgets**: what's playing (its buttons work with Playa closed too), and your playlists with the
  PLAYLISTS and SYNC tabs (tap a list to open it, ▶ to play it).
- **Lists**: tap a song to play the list from there; shuffle is the icon beside ⋮. Everything else,
  Edit included, is under ⋮. Search opened from a list looks in it first.
- **Getting around**: swipe back for the page before; the house at the top left goes straight home.
- **Now Playing**: swipe the cover for the next or previous song, or down to close. The waveform slides past
  a line in its middle: drag it to seek, flick it to go far, or tap a place to go there. A minute and a half is in sight, whatever
  the song's length. Dragging sounds like a record moved by hand, for files and cached streams
  (Settings → Playback → *Scratch sound*).
- **Order**: the library sorts A–Z, by release year, or by the artists you played last.
- **Quick settings** (the gear left of search; hold it for all of Settings): offline, night mode, streams in
  the library, and Import, Equaliser and Sleep timer. Night mode draws everything in the warm
  light of a 1,000 K lamp (adjustable), always on, or on a routine (Settings → Look).
- **Autoplay**: tap the line at the end of the queue (○ off, ∞ on). As the last song ends Playa adds
  three more, grey until they play. A round that's been added isn't changed; what you skip, star, save, hear
  out or queue by hand while it plays decides the next three. Settings → Playback sets where it looks:
  *Familiar* in your library first (what you've played least) and at who those artists have worked with;
  *Balanced* half and half; *Discover* at little-played songs in the same genres and the ones next to them, by
  artists new to you. It asks YouTube Music's radio, MusicBrainz's credits and ListenBrainz (and Last.fm, with your
  key in Settings → Accounts). Skips fade and are forgotten after 14 days. *Block* in an artist's ⋮ keeps them out for good.
- **The queue** (≡▸ in Now Playing) says where it's from, and *+ autoplay* once autoplay has added to it. Tap
  that to go there. Clear and Save stay at its top.
- **Albums with songs missing** say how many: tap *8 missing* to download them. They're numbered, tagged and filed
  beside the rest.
- **Playlist pictures** are drawn from the playlist's name. *Picture* under ⋮ puts one of your own there instead; offline
  it's shown in dots, like the covers.
- **Report a problem**, at the end of Settings, writes an email for you to finish and send. It holds the version, the
  phone's model and, after a crash, where in the code it was; no songs, playlists or files.
- **The star beside the order** on Home shows only what's starred: all of it, or artists, albums, playlists or songs.
- **Selecting several songs** (hold one, then tap or slide over others) brings your playlists up in the player's place:
  tap one to put the songs in, again to take them out.
- **Equaliser** (Quick settings, or Settings → Playback): libVLC's ten bands as sliders
  (±12 dB, double-tap one for 0), Flat and your own saved presets.
- **Other apps playing**: with Settings → Playback → *Pause for other apps* on (default),
  Playa pauses when another app starts music or video, and other players pause when Playa starts.
  Calls, alarms and unplugging always pause it.
- **Adding to playlists** (swipe a row right to left, or "+ Playlist") opens the PLAYLISTS
  row: ✓ marks playlists that already hold it; tap to add, tap a ✓ to take it out.
- **Android Auto**: Playlists, Starred, Most played, Albums and Sync can be browsed in the car.
  Debug builds: `adb shell am broadcast -a app.playa.DEBUG_AUTO` logs that tree (tag PlayaAuto).
- **Backup** (Settings → Backup): playlists, stars, Sync, history and settings in one file,
  optionally locked with a password (AES-256-GCM). Spotify/Apple keys are never included.
- **NewPipe import**: in NewPipe, Settings → Backup and restore → Export database; then in Playa
  the gear → Import → NewPipe, and pick the zip. Bookmarked remote playlists are fetched too (when online).
- **Downloads** go to `Music/Playa downloads`, M4A where available so they can be tagged. When the site says there
  were too many, Playa rests five seconds and tries the same song again before going on.
- **Artist pages**: tap an artist's name, or an artist in search. What you play most, your albums and other
  songs, then the albums, EPs and singles you don't have (tap one for its songs; nothing plays until
  you ask), then similar artists. Releases come
  from ListenBrainz and MusicBrainz, covers from the Cover Art Archive. On Wi-Fi the artists in
  your library are looked up ahead of time, once a week, by name or MusicBrainz id.
- **Adding streams**: + → + Library opens your playlists; put it in an online one, or download
  it with Playa or Seeker from there. A stream that's already in the library shows ◇ instead of +.
- **Track info**: tap the title in Now Playing: the file's format and size (or the stream's site),
  when you heard it, and its album. For a file that all comes from the file itself; MusicBrainz is asked only
  on *More*, and for streams. An album with songs missing shows them pale, in their places, to download.
- **One menu**: + in Now Playing and on the playing bar, ⋮ on lists and albums. Along the bottom, always the
  same four: next, queue, download and star. Touch anywhere else to close it.
- **Downloaded**: when all of a song, album or playlist is on the phone its download icon is a tick. Add a
  stream to that playlist and the icon is back, for that song alone. Tapping the tick turns files into streams: Playa finds
  the same recording online, shows it, and on Replace deletes the file and keeps the stream
  in its place in playlists, stars and history.
- **Star any song**, in search results too: a stream needn't be in a playlist first. It shows in Starred tracks.
- **Star an artist**: under ⋮ on their page. Starred artists lead the ★ view on Home, and autoplay leans to them.
- **Descriptions and chapters**: for a YouTube stream of ten minutes or more, ⓘ in Now Playing shows the
  video's description; tap a chapter, or any time in the text, to go there.
- **Age-restricted songs**: when YouTube only plays a song to people signed in and over 18, Playa plays or
  downloads another copy of the same recording (another upload, SoundCloud or Bandcamp), and says so.
- **Any script**: import and Sync match songs whether a site writes them in their own script or in Latin
  letters, with or without accents.
- **Updates**: once a day Playa asks GitHub whether a newer version is out and offers it (Update, Later or Skip).
  Nothing is downloaded by itself, and with offline mode on it doesn't look.
- **Tagger**: ⋮ on a song → Tag, or ⋮ on an album/folder/artist header for album mode.
  Android asks once per batch before files are changed. Naming pattern is in Settings.
  Tags: MP3, M4A, FLAC, OGG/Opus, WAV, AIFF, WMA. WebM can only be renamed.

## Licence
Playa is free software under the GNU General Public License v3.0 (see `LICENSE`), because it
includes NewPipeExtractor (GPL 3.0). It also uses libVLC (LGPL 2.1+) and jaudiotagger (LGPL); the
fonts are under the SIL Open Font License (`third_party/fonts`).
