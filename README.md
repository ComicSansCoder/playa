# Playa

A personal, non-commercial music player for Android: libVLC playback, YouTube / YouTube Music /
SoundCloud / Bandcamp via NewPipeExtractor, NewPipe playlist import, and a MusicBrainz tagger in the
spirit of Picard. Colours follow the playing track's cover art.

## Build and install (from this folder)
Uses the SDK and JDK in `~/android-dev` (see `local.properties` and `gradle.properties`).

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
- **Adding to playlists** (swipe a row right to left, or "Add to playlist") opens the PLAYLISTS
  row: ✓ marks playlists that already hold it; tap to add, tap a ✓ to take it out.
- **Android Auto**: Playlists, Starred, Most played, Albums and Sync can be browsed in the car.
  Debug builds: `adb shell am broadcast -a app.playa.DEBUG_AUTO` logs that tree (tag PlayaAuto).
- **Backup** (Settings → Backup): playlists, stars, Sync, history and settings in one file,
  optionally locked with a password (AES-256-GCM). Spotify/Apple keys are never included.
- **NewPipe import**: in NewPipe, Settings → Backup and restore → Export database; then Playlists →
  Import from NewPipe and pick the zip. Bookmarked remote playlists are fetched too (when online).
- **Downloads** go to `Music/Playa`, M4A where available so they can be tagged.
- **Tagger**: ⋮ on a song → Tag with MusicBrainz, or ⋮ on an album/folder/artist header for album mode.
  Android asks once per batch before files are changed. Naming pattern is in Settings.
  Tags: MP3, M4A, FLAC, OGG/Opus, WAV, AIFF, WMA. WebM can only be renamed.

## Licences
libVLC (LGPL 2.1+), NewPipeExtractor (GPL 3.0), jaudiotagger (LGPL). Because of the GPL part, if you
ever give the APK to someone, they're entitled to this source. Fine for personal use as-is.
