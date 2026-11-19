# Seed Stream: notes for Claude

Android torrent-streaming app (Kotlin, plain platform `Activity`s, UI built in code, no Compose or
AndroidX UI). The owner can't build locally: **edit → commit → push → watch the GitHub Actions
build**. The APK is published at `releases/latest/download/Seed-Stream.apk`. It's signed with the
shared key in `Desktop\chat-notifier-signing\` (never regenerate it).

## Libraries
- `org.libtorrent4j:libtorrent4j` + `-android-arm64` 2.1.0-39 (libtorrent 2.0).
  - Reach raw settings with `settings_pack.int_types.X.swigValue()`.
  - Torrents are added synchronously with `SessionHandle(session.swig()).addTorrent(params, ec)`.
- `org.videolan.android:libvlc-all` 3.7.x.
  - Setters that return a value (`setTime`, `setSpuTrack`, `setSpuDelay`, `setAudioTrack`) aren't
    Kotlin properties, so call them as methods.
- Only `arm64-v8a` is packaged; `isMinifyEnabled = false` because of JNI.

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
- `ui/FilesActivity`:
  - `prefs.cloudReady` → `startCloud()`: `findByHash` (reuse, no download used up) →
    `isCached` → `create(add_only_if_cached)`;
  - otherwise "Stream from peers now" / "Fetch it in the cloud" (polls `mylist?id` every 15 s);
  - the peer path (`startPeers`) holds the engine key only when it's used.
- `ui/PlayerActivity` cloud mode (`EXTRA_URL`): no engine. `loadCloudExtras()` fetches the file
  list once, for subtitle links (`addSlave` with https URLs) and Next.
- **History rows:**
  - one row per video; cloud-only rows use `HistoryDb.CLOUD_INDEX_BASE` (1,000,000) + TorBox
    file id;
  - `findByFile(name, size)` reuses a row made by either path;
  - peer playback calls `resolveEngineIndex` to move a cloud row to libtorrent's index;
  - the engine's kept-file logic skips cloud indices.
- `cloud/CloudDownloads`:
  - Keep goes to `getExternalFilesDir()/Torrents/<hash>/<row filePath>` (the same place as peer
    downloads), so local playback just works;
  - download ids live in the `cloud_downloads` table (DB v2);
  - `reconcile()` runs in `MainActivity.onResume`.
- User choice: TorBox only (not Real-Debrid/AllDebrid/Premiumize). The user pastes their own key
  in Settings.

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
- Android phone only. Extras chosen: subtitles and keep for offline (not casting, not PiP).
- No built-in search of torrent sites: it plays links the user provides.

## Not yet verified on a phone
Everything runtime: time to first frame, seeking, subtitles, kept downloads in the background,
Wi-Fi-only pausing, and the whole TorBox flow (it needs the user's account). Unit tests cover
only the pure logic (`PieceMath`, `RangeHeader`, `WatchRules`, `MediaFiles`, TorBox response
parsing, `CloudFiles`).
