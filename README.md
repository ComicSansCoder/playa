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
- **Offline only** (Settings) blocks every network request; the Search tab disappears.
- **Sharing to Playa**: share a Spotify, Apple Music or YouTube playlist link to Playa and choose
  **Sync** (kept as it is on the site, in the Sync tab on Home, checked when opened) or **Import**
  (a copy of your own). Other links can be imported as a playlist.
- **Quick settings** (the sliders button left of search): offline, Light / Dark / Night, streams in
  the library, and Import, Equaliser and Sleep timer. Night light draws everything in the warm
  light of a 1,000 K lamp (adjustable), always on, or on a routine (Settings → Look).
- **Autoplay**: tap the line at the end of the queue (○ off, ∞ on). Near the end of the queue
  Playa adds about eight more, grey until they play, chosen from the last few tracks with YouTube
  Music's radio and ListenBrainz's similar artists (and, with your keys in Settings → Online, your
  ListenBrainz token and a Last.fm API key). One song per artist per batch; Settings → Playback sets
  how much leans to artists new to you (Discover by default) and the order.
- **Equaliser** (Quick settings, or Settings → Playback): libVLC's ten bands as sliders
  (±12 dB, double-tap one for 0), Flat and your own saved presets.
- **Other apps playing**: with Settings → Playback → *Pause when other apps play* on (default),
  Playa pauses when another app starts music or video, and other players pause when Playa starts.
  Calls, alarms and unplugging always pause it.
- **Adding to playlists** (swipe a row right to left, or "Add to playlist") opens the PLAYLISTS
  row: ✓ marks playlists that already hold it; tap to add, tap a ✓ to take it out.
- **Android Auto**: Playlists, Starred, Most played, Albums and Sync can be browsed in the car.
  Debug builds: `adb shell am broadcast -a app.playa.DEBUG_AUTO` logs that tree (tag PlayaAuto).
- **Backup** (Settings → Backup): playlists, stars, Sync, history and settings in one file,
  optionally locked with a password (AES-256-GCM). Spotify/Apple keys are never included.
- **NewPipe import**: in NewPipe, Settings → Backup and restore → Export database; then Playlists →
  Import from NewPipe and pick the zip. Bookmarked remote playlists are fetched too (when online).
- **Downloads** go to `Music/Playa`, M4A where available so they can be tagged.
- **Artist pages**: tap an artist's name, or an artist in search. What you have by them, then the
  rest of their releases with covers, to stream or download, then similar artists. Releases come
  from ListenBrainz and MusicBrainz, covers from the Cover Art Archive. On Wi-Fi the artists in
  your library are looked up ahead of time, once a week, by name or MusicBrainz id.
- **Adding streams**: + → Add to library opens your playlists; put it in an online one, or download
  it with Playa or Seeker from there. A stream that's already in the library shows ◇ instead of +.
- **Track info**: tap the title in Now Playing: the file's format and size (or the stream's site),
  when you heard it, when it first came out, its genres, and its album's tracklist with ◆ on what you have.
- **Replace with stream**: on a downloaded song (+ in Now Playing, or ⋮ after selecting): Playa finds
  the same recording on YouTube Music, shows it, and on Replace deletes the file and keeps the stream
  in its place in playlists, stars and history.
- **Star an artist**: ☆ on their page. Starred artists lead the ★ view on Home, and autoplay leans to them.
- **Autoplay** prefers less-played songs, follows what you keep in your library, and never brings back
  a song it played that you didn't keep.
- **Tagger**: ⋮ on a song → Tag with MusicBrainz, or ⋮ on an album/folder/artist header for album mode.
  Android asks once per batch before files are changed. Naming pattern is in Settings.
  Tags: MP3, M4A, FLAC, OGG/Opus, WAV, AIFF, WMA. WebM can only be renamed.

## Licence
Playa is free software under the GNU General Public License v3.0 (see `LICENSE`), because it
includes NewPipeExtractor (GPL 3.0). It also uses libVLC (LGPL 2.1+) and jaudiotagger (LGPL); the
fonts are under the SIL Open Font License (`third_party/fonts`).
