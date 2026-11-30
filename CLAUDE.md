# Seed Stream: notes for Claude

Android TorBox library and streaming app, with peer streaming as the fallback (Kotlin, plain platform `Activity`s, UI built in code, no Compose or
AndroidX UI). The owner can't build locally: **edit → commit → push → watch the GitHub Actions
build**. Work on a branch: every push runs the tests, and only `main` publishes. The APK is published at `releases/latest/download/Seed-Stream.apk`. It's signed with the
shared key in `Desktop\chat-notifier-signing\` (never regenerate it).

## Libraries
- `org.libtorrent4j:libtorrent4j` + `-android-arm64` 2.1.0-39 (libtorrent 2.0).
  - Reach raw settings with `settings_pack.int_types.X.swigValue()`.
  - Torrents are added synchronously with `SessionHandle(session.swig()).addTorrent(params, ec)`.
- `org.videolan.android:libvlc-all` 3.7.x.
  - Setters that return a value (`setTime`, `setSpuTrack`, `setSpuDelay`, `setAudioTrack`) aren't
    Kotlin properties, so call them as methods.
- Release packages only `arm64-v8a` (debug adds x86_64 for the emulator); `isMinifyEnabled = false` because of JNI.

## How streaming works
- `engine/TorrentEngine`:
  - one session tuned for speed (connections, request queues, timeouts, DHT/LSD/UPnP,
    announce to all trackers);
  - saves the DHT state (`session.state`) and resume data per torrent (`resume/<hash>.resume`,
    including the info dict);
  - torrents are added with `DEFAULT_DONT_DOWNLOAD` and without `AUTO_MANAGED`.
- Torrent lifetime:
  - screens call `hold(key)`/`release(key)`, and removal happens 20 s after the last release;
  - a torrent stays if a file is Kept and not yet complete, or if "keep sharing" is on and the
    torrent has finished;
  - `FilesActivity` holds the key **before** adding, because a torrent with every file at
    priority 0 fires TORRENT_FINISHED straight away.
- `engine/StreamController`:
  - file priorities, plus header (5 MB) and footer (2 MB) deadlines;
  - a sliding read-ahead window (`PieceMath.windowBytes`, roughly 60 s of video) with staggered
    `setPieceDeadline`, re-planned every `replanStep` pieces; on a jump it resets the old window's
    deadlines;
  - `pump()` blocks on `TorrentEngine.waitForPiece` (signalled by PIECE_FINISHED).
- `engine/StreamServer`: a Range-aware HTTP server on 127.0.0.1 with a random token per stream.
  VLC plays `http://127.0.0.1:<port>/<token>/<name>`. `peerGone()` notices dropped connections.
- `engine/EngineService`: a dataSync foreground service while any torrent is active. It shows the
  speed, has a "Stop all" action, and pauses the session on metered networks when Wi-Fi only is on.

## Cloud streaming (TorBox, added 2026-11-19)
- `cloud/TorBoxApi`:
  - `HttpURLConnection` + `org.json`; responses are `{success, error, detail, data}`;
  - branch on `error` (plan limits come back as HTTP 500) and show `detail` to the user;
  - retries HTTP 500 / `*_ERROR` codes 3× (2 s, 5 s, 15 s);
  - `createtorrent` is **multipart form**, not JSON.
- **Ready** means `download_finished && download_present` (never use `download_state`).
- `requestdl` takes the key as a `token` query param. Playback uses the temporary CDN link;
  DownloadManager Keep uses the `redirect=true` permalink. **Never log the key or links.**
- `ui/FilesActivity` saves to the account (`findByHash`, else `create`), tells `LibraryStore.added`, then
  opens the title's page. While fetching it offers peers. Links from outside the app are confirmed
  first in `MainActivity.openFromOutside` (any web page can send a magnet, and saving costs quota).
- `ui/PlayerActivity` cloud mode (`EXTRA_URL`): no engine. `loadCloudExtras()` fetches the file
  list once, for subtitle links (`addSlave` with https URLs) and Next.
- **History rows:**
  - one row per video; cloud-only rows use `HistoryDb.CLOUD_INDEX_BASE` (1,000,000) + TorBox
    file id;
  - `findByFile(path, size)` reuses a row made by either path;
  - peer playback calls `resolveEngineIndex` to move a cloud row to libtorrent's index;
  - the engine's kept-file logic uses `peerKeptUnfinished`: no cloud indices, and nothing the download
    manager is fetching (two writers on one file otherwise).
- `cloud/CloudDownloads`:
  - Keep goes to `getExternalFilesDir()/Torrents/<hash>/<row filePath>` (the same place as peer
    downloads), so local playback just works;
  - download ids live in the `cloud_downloads` table (DB v2);
  - `reconcile()` runs every 10 s while Home or a title page is showing;
  - use `setDestinationUri` (the `InExternalFilesDir` setter breaks on # ? %).
- User choice: TorBox only (not Real-Debrid/AllDebrid/Premiumize). The user pastes their own key
  in Settings.

## Library (added 2026-11-22)
- `library/EpisodeParser` + `LibraryModel` (pure, unit-tested): account items become titles (series,
  film or collection), seasons, episodes and watch order (`upNext`, `after` work across torrents).
- `library/LibraryStore`: the account is the source of truth, cached in `filesDir/library`.
  - `mylist` is cached 10 min by TorBox, so it always sends `bypass_cache`, throttled to every
    2 min (25 s while fetching);
  - AirLock = `PUT /torrents/edittorrent {torrent_id, airlocked:true}`. Only for torrents added
    through the app (setting) or on "Save permanently". **Never delete or un-AirLock.**
  - "finished but not present" with `active` = moving into storage, not expired.
- `library/TvMaze`: exact-name matches only (wrong artwork is worse than none), manual fix on the
  title page, credit link required (CC BY-SA). Films have no automatic artwork.
- **Android's ICU regex rejects bare `}` and `]`**, which the JVM unit tests accept: escape them.
- UI: `MainActivity` + `HomePages` (tabs), `TitleActivity`, `Playback` (the one way to play or keep
  library videos). It has Seed Stream's own name and blue; don't copy Netflix's branding.

## Testing
- `e2e/run_e2e.py` drives a debug build (`-PtestServer=...`, see `Endpoints`) on API 30, 35 and 36
  against `e2e/fake_services.py`; API 30 also tests updating the published APK. `publish` needs all.
- If an emulator "freezes", look for `EMULATOR EXITED with 139` first: that's the emulator's GPU
  crashing (swiftshader on 35/36), not the app. Keep 35 and 36 on `swangle_indirect`.
- Screen text and content descriptions are the test's handles: update the test when changing them.

## Seed Stream Server (added 2026-11-30): the library on the owner's own PC
- `server/` (Go 1.27, anacrolix/torrent v1.64): one exe for Windows (tray, installer), headless for Linux.
- **Its API copies the parts of TorBox's the app uses** (`mylist`, `createtorrent`, `requestdl`,
  `checkcached`, `edittorrent` = no-op), so the app uses `TorBoxApi` for both via `cloud/Account`.
  Extra: `controltorrent delete` (PC only; the app never deletes from TorBox), `streamable` (the
  file list is known, so it can play while downloading: `TbItem.playable`).
- Pairing: `POST /v1/api/pair {code}` with the 6-digit code on the PC (5 wrong = locked 5 min and a new
  code), then a bearer token (only its hash is stored). Discovery: UDP broadcast on port 8711
  (`cloud/PcLink.find`); the app re-finds the PC by id if its address changes.
- `/` and `/local/*` answer this PC only: loopback address, Host localhost, and an `X-Seed-Stream`
  header for POSTs (stops other web sites and DNS rebinding).
- Storage: part files (unfinished files end in `.part`; finished ones count as complete from their names
  at start-up, so nothing is re-hashed). `Seed=false`. Keeps the PC awake (`SetThreadExecutionState`)
  only while downloading or streaming, unless the owner turns on "always".
- Windows: installs to `%USERPROFILE%\SeedStreamServer` (not AppData) with a Task Scheduler sign-in task
  and shortcuts, like MT5 PC Alarm. `--install --quiet`, `--uninstall --quiet`, `--headless`.
- Tests: `go test` runs a real torrent between two clients; `windows-server` job installs, runs, updates,
  removes on Windows; `e2e/run_e2e.py pc` drives the app against the real server binary.
- The app allows plain http (base-config) because the PC's address is only known at run time.

## Data
- `data/HistoryDb` (SQLite):
  - `history(hash, file_index, …, position_ms, duration_ms, watched_ms, finished, kept, complete)`;
  - `watch_days(day, ms)` for the today / 7-day / all-time stats.
  - The finished rule is in `util/WatchRules`.
- Files live in `getExternalFilesDir()/Torrents/<hash>/`. `data/Storage.trim` deletes the
  least-recently-watched torrents that aren't kept or active, measuring with `st_blocks` because
  the files are sparse.
- A video counts as "on phone" (played locally, no engine) when `complete=1`, the file exists and
  its length matches.

## Decisions (user)
- 2026-11-30: the user asked for their own server instead of TorBox; on this PC first (Oracle's free tier
  was discussed: account bans, idle reclaim, 200 GB). The server runs on Linux too, for later.
- 2026-11-22: the app is the user's own TorBox library (poster rows, series pages, saved in AirLock).
- Android phone only. Extras chosen: subtitles and keep for offline (not casting, not PiP).
- No built-in search of torrent sites: it plays links the user provides.

## Not yet verified on a phone
The emulator test uses stand-in services. A real TorBox account (real response fields, AirLock,
plan limits), a Xiaomi phone (MIUI downloads and battery limits), hardware decoding of HEVC/4K
and peer streaming are untested.
