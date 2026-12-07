# Playa

A personal, non-commercial music player for Android: libVLC playback, YouTube / YouTube Music /
SoundCloud / Bandcamp via NewPipeExtractor, NewPipe playlist import, and a MusicBrainz tagger in the
spirit of Picard. Colours follow the playing track's cover art.

## Build and install (from this folder)
Uses the SDK and JDK in `~/android-dev` (see `local.properties` and `gradle.properties`).

    ./gradlew :app:assembleRelease
    ~/android-dev/sdk/platform-tools/adb install -r app/build/outputs/apk/release/app-release.apk

Tests: `./gradlew :app:testDebugUnitTest` (add `-Dplaya.online=true` to also hit the live services).

## Using it
- **Offline only** (Settings) blocks every network request; the Search tab disappears.
- **NewPipe import**: in NewPipe, Settings → Backup and restore → Export database; then Playlists →
  Import from NewPipe and pick the zip. Bookmarked remote playlists are fetched too (when online).
- **Downloads** go to `Music/Playa`, M4A where available so they can be tagged.
- **Tagger**: ⋮ on a song → Tag with MusicBrainz, or ⋮ on an album/folder/artist header for album mode.
  Android asks once per batch before files are changed. Naming pattern is in Settings.
  Tags: MP3, M4A, FLAC, OGG/Opus, WAV, AIFF, WMA. WebM can only be renamed.

## Licences
libVLC (LGPL 2.1+), NewPipeExtractor (GPL 3.0), jaudiotagger (LGPL). Because of the GPL part, if you
ever give the APK to someone, they're entitled to this source. Fine for personal use as-is.
