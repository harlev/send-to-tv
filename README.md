# Send to TV

Plays the video from a page in Chrome on an Android TV (or Google TV / Chromecast with Google TV) at
full quality. Chrome's "Cast tab" is a live screen recording, re-compressed on the computer, so it's
blurry and choppy. This sends the video stream itself:

```mermaid
flowchart LR
  page["Video page in Chrome"] -- "stream address,<br/>headers, captions" --> ext["Send to TV<br/>extension"]
  ext -- "POST /play<br/>(home network)" --> app["Send to TV app<br/>on the TV"]
  app -- "fetches the stream<br/>with the page's headers" --> server["Video server"]
  ext -. "remote: seek, pause,<br/>captions, stop" .-> app
```

- `extension/`, a Chrome extension. It watches the tab's requests for video streams (HLS `.m3u8`,
  DASH `.mpd`, whole video files) along with the headers the site sent (cookies, referer, user
  agent). Some sites disguise their playlist (no `.m3u8`, served as text, the video pieces as
  `.html` pages); the popup then checks what the playing frame fetched for one that starts like a
  playlist. The popup's **Send to TV** button hands the best stream to the TV, starting where the page
  was, and pauses the page. The popup then works as a remote: ±10/30 s, play/pause, stop.
- `app/`, the TV app `io.github.harlev.sendtotv`. A foreground service (started at boot and whenever the app
  opens) serves a small HTTP API on port 8765. Media3 ExoPlayer plays the stream with the page's
  headers.

Captions are on by default when there are any:

- Those inside an HLS / DASH stream, which ExoPlayer reads from the playlist.
- The page's `<track>` files, or caption files its player fetched (`.vtt`, `.srt`, TTML; the language
  is guessed from names like `eng-2.vtt`), fetched with their own headers.
- Lines a page's player added to the video itself (no file), which the popup sends as WebVTT text.

The track that was showing on the page is the one turned on. When the site draws captions itself, that
is the caption file it fetched last (a player fetches the one picked); else one in the browser's
language. Same-named tracks are numbered ("English 1", "English 2") in the TV's caption menu.

Doesn't work for DRM-protected services (Netflix, Disney+, ...): the stream is encrypted.

Some sites put an access token in the playlist's address (`?token=...`) that their player adds to every
later request; the TV adds the first address's parameters to requests to the same server too.

## Use it for what you may watch

Send to TV plays on your TV what your browser is already allowed to play: it doesn't unlock anything.
Use it with video you have the right to watch. It doesn't get around DRM or paywalls, and isn't meant
to download or redistribute video.

## TV remote

OK shows the controls. Left / right skip 10 s back / forward. Up turns captions on / off (the gear in
the controls picks the language). Play/pause pauses. BACK stops the video.
Leaving the player (Home) also stops it. A video sent during the screensaver ends it.

## API

- `POST /play {url, kind: hls|dash|file, headers, title, position, subtitles: [{url, headers | text, lang, label, selected}]}`
- `POST /control {action: toggle|seek|captions|stop, seconds}`
- `GET /status` returns `{active, title, playing, position, duration, hasCaptions, captions, captionLanguage, wantedLanguage, captionTracks, error}`

```sh
curl -X POST http://<TV address>:8765/play -d '{"url":"https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8","kind":"hls"}'
```

No authentication: anything on the home network can send the TV a video. Use it on a network you trust.

## Install

The quickest way is the latest [release](../../releases/latest): `send-to-tv.apk` for the TV and
`send-to-tv-extension.zip` for Chrome.

- TV: install the APK with `adb install -r send-to-tv.apk` (see below for connecting `adb`), then run
  the `appops` and `am start` lines below.
- Chrome: unzip the extension, then `chrome://extensions`, turn on Developer mode, **Load unpacked**,
  pick the unzipped folder.

### Build it yourself

Needs JDK 17, the Android SDK (set `sdk.dir` in `local.properties`, or `ANDROID_HOME`) and `adb`.

TV: turn on Developer options and USB / network debugging (on newer TVs, **Wireless debugging**: pair
once with `adb pair <TV address>:<pairing port> <code>`; `adb mdns services` lists the ports). Then:

```sh
./gradlew assembleDebug
adb connect <TV address>:<port>
adb install -r app/build/outputs/apk/debug/app-debug.apk   # or the release's send-to-tv.apk
# Lets a video sent from the computer open the player while another app is on screen:
adb shell appops set io.github.harlev.sendtotv SYSTEM_ALERT_WINDOW allow
adb shell am start -n io.github.harlev.sendtotv/.PlayerActivity
```

The app's screen on the TV shows its address.

Chrome: `chrome://extensions`, turn on Developer mode, **Load unpacked**, pick `extension/`. Enter
the TV's address at the bottom of the popup.

The popup's **Copy details** button copies what it found (stream address and the headers it would
send, including the site's cookies) to report a problem; check it before sharing it.

## License

MIT, see [LICENSE](LICENSE).
