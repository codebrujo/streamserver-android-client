# Streamclient

Streamclient: native Android client (Kotlin, Media3/ExoPlayer) for [streamserver](https://github.com/codebrujo/streamserver):
the home video and music library on mediaserver.

## Features

- **Library tree.** Video and music folders with files; the folders you open stay open. The library is cached on
  the phone (with the music folders already opened), so the app starts with it at once, also offline. It is
  read from the server again only with the rescan button, which also makes the server re-read its disk
  (`?refresh=1`). The status line shows when it was last updated; the playlist list is refreshed quietly.
- **Video thumbnails.** Server videos show a frame from the video in the tree and in *Recently played*
  (`/api/thumb/:id`, streamserver 1.7+); they are kept on the phone for a week.
- **Search** by file name across video and music.
- **Two addresses and a password** in Settings: the local one (http, LAN) and the domain one (https).
- **Connection switching.** On Wi-Fi the local address is tried first. When a request to it fails, the
  app moves to the domain address at once, including streams that are already playing. While on Wi-Fi the
  local address is re-checked every 15 s. The status line shows *Local connection* or *Global connection*.
- **Recently played.** The last 5 started videos and the last 5 tracks, with the position where playback stopped,
  in two subfolders, *Video* and *Audio*. Tap one to resume; ✕ empties the list. The section and both subfolders
  fold like library folders (the state is remembered). Tracks played from a playlist are not added to it.
- **Continuous playback.** Video and music go on file after file and folder after folder, in the order of the
  fully expanded tree. Music keeps playing in the background, with notification and lock-screen controls.
- **Playback info.** File name, type and bitrate. For video, also the codecs, resolution and whether the phone
  plays the original file or the server converts it. For music, the quality label, the decoder bitrate and how
  the track is delivered (original or converted).
- **Album covers** on the music screen, in the mini player and in the notification.

- **Playlists**, shared with the web UI (`/api/playlists`): a *Playlists* folder at the top level next to Video
  and Music. *New playlist* creates one; tap a playlist to see its tracks, tap a track to play the playlist
  from it, long-press the playlist to play it from the start. The ✎ icon opens the editor:
  - *Contents*: the music tree with a check box at every track (and *All tracks* per folder);
  - *Order*: the chosen tracks; drag a row by its handle (or long-press it) to move it, ✕ removes it; *Sort* reorders the
    whole list: *Random*, *Name A→Z*, *Name Z→A*.

  *Save* stores the changes on the server; the trash icon deletes the playlist (the files stay on the drive).
  Tracks whose files are gone are shown greyed and skipped when playing.
  When the connection breaks on a server track of a playlist, the player fades in the next local file of the
  list (from the start again when it loops); a playlist without local files stops.

- **Playlists on the phone**: *New playlist* asks where to keep it. *On the server* is shared with the web and
  holds server tracks. *On this phone* is stored in the app and can mix server tracks with files from the local
  Audiobooks and Music folders; it also works offline with its local files. In the editor, the *Contents* tab
  shows *Music on the server* next to *Audiobooks / Music on this phone*. Every playlist has a
  **Play order**: *Linear* stops after the last track, *Loop* starts over from the first. For server playlists
  it is stored on the server (streamserver v1.4+, shared with the web), for phone playlists in the app. Their tracks show
  where the file is: phone icon = local file, cloud icon = server.
- **Playback history.** Every opened video or track is coloured in the library tree: blue while started,
  with the share played (*45% · stopped at 21:30*) and a progress bar, muted green with *✓ watched / ✓ played*
  after 95%. Starting a file again clears its mark: the share played counts from where it starts. Folders show how many of their files were opened (*3/10*), so with series the next episode is easy
  to find, and any of them resumes where it stopped. Settings → *Clear playback history* resets the marks,
  positions and *Recently played*.
- **Links to a file at a time.** Server videos and tracks have a share button at the end of their row and in the video
  and music players: it copies
  `strclient://<id>:<seconds>` with the current position (or where playback stopped) to the clipboard. Opening
  such a link (the time may also be `h:mm:ss`) starts the app, opens the folders down to the file, marks its row
  and plays it from that time. A link pasted into the search field shows a *Go to* row; tapping it, or the keyboard's search
  key, does the same. Messengers may not make custom-scheme links clickable; the link can be pasted
  into a browser or a note instead.
- **Local media**: folders on the phone for audiobooks, music and films. Set them in Settings → *Local media*
  with the system folder picker (Storage Access Framework, so no "all files" permission; access survives
  restarts). A scan (*Scan local folders* in Settings, or the rescan button) walks them and shows the files in
  the top-level *Local media* folder: Audiobooks / Music / Films with their subfolders. They play without the
  server, continuously (file after file, folder after folder), and are included in search and *Recently
  played* (handy for audiobooks). Covers come from the pictures embedded in the files.

Long-press a music folder to play it from the first track.

## How video is played

1. **Original file on the phone.** `/api/stream/:id` with HTTP Range. The phone's decoders handle MKV, HEVC
   and 10-bit, so nothing is converted on the Pi.
2. **Server stream.** If the phone can't decode a track (often AC3/DTS audio) or can't open the file, the
   player switches to `/api/transcode/:id`. Seeking restarts the stream at the new position through
   `/api/seekpoint`, and a broken stream continues from the same place.

Music is streamed as the original file at home and as AAC (`q=eco`) over the domain address, like the
web UI.

## Build

GitHub Actions (`.github/workflows/build.yml`):
- for a pull request, the APK goes to the run's artifacts;
- for a push to `main`, the APK is published as a GitHub Release (Releases → latest → `streamclient-N.apk`).
- the release is also announced in the XMPP group: "Выпущена новая версия 1.0.N:" with the notes,
  then the APK (secrets `XMPP_JID`, `XMPP_PASSWORD`, `XMPP_ROOM`; same scripts as in ConversationsA), only when
  the secret `XMPP_ENABLE_NOTIFICATIONS` is `true`; otherwise the release is published without an announcement. The notes
  come from the `### Для группы` section of the merged pull request's description; they are also the
  release notes on GitHub.

Signing uses two repository secrets: `KEYSTORE_BASE64` (the keystore in base64, alias `cinema`) and
`KEYSTORE_PASSWORD`. Without them the APK is signed with a throwaway debug key, and every update has to be
installed from scratch.

Local build: `./gradlew assembleRelease` (needs the Android SDK and JDK 17).
