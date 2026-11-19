# Seed Stream

An Android app that plays videos from torrents while they download. It's built on **libtorrent**
(the engine inside qBittorrent and Deluge) and **VLC's player**. It remembers what you watched,
where you stopped, and how much time you've spent watching.

## Install

1. On your phone, open
   **https://github.com/galibuddinahmed-create/seed-stream/releases/latest/download/Seed-Stream.apk**
   (you need to be signed in to GitHub, since the repository is private).
2. Open the downloaded file and tap **Install**. If the phone asks, allow installs from your browser.
3. Updates install the same way, on top of the old version. Your history and kept videos stay.

## Using it

- **Play something:**
  - paste a magnet link and tap **Play**,
  - tap a magnet link in your browser,
  - share a link to Seed Stream from another app, or
  - use **Open .torrent file**.
- **Pick a video:** if a torrent has several videos (a season pack, say), tap the one you want.
  Each one shows whether you've watched it.
- **Resume:** open something you didn't finish and you'll be asked *Resume from 42:13* or
  *Start over*.
- **Home screen:**
  - *Continue watching* lists videos you've started.
  - *History* lists everything you've watched, with the time spent on each.
  - The line at the top shows how long you've watched today, in the last 7 days, and in total.
  - Long-press any item to keep it, delete its download, or remove it from your history.
- **In the player:**
  - tap the screen to show the controls;
  - **Audio** and **Subtitles** pick tracks;
  - Subtitles → **Load a subtitle file from the phone…** adds your own `.srt`, and **Timing**
    fixes early or late subtitles;
  - **Fit** changes the zoom;
  - **Next ▶** plays the next episode.
- **Keep for offline:** turn on **Keep** for a video (in the player, the file list, or by
  long-pressing it on the home screen). It finishes downloading in the background and stays on
  your phone, so you can watch it with no internet. Videos you don't keep go into a cache. When
  the cache passes the size set in Settings (15 GB to start with), the oldest are deleted.
  **Uninstalling the app deletes all downloaded videos.**

## Cloud streaming (TorBox): the fastest way

With a TorBox account, Seed Stream checks the cloud first:

- **TorBox downloads torrents on its own servers.** Popular ones are already there.
- **Your phone then plays a normal web link at your full internet speed.** There's no waiting for
  peers, skipping ahead is near-instant, and your phone doesn't share anything.

**Set it up:**
1. Sign up at **torbox.app** (there's a free plan to try it; real use needs a paid plan, from
   about $3/month).
2. Open **torbox.app/settings** and copy your **API key**.
3. In Seed Stream: **Settings → Cloud streaming → paste the key → Save & test**. It should say
   "Connected to TorBox" and show your plan.

**What happens when you open a link:**
- **Ready in the cloud:** it plays straight away.
- **Not in the cloud yet:** choose **Stream from peers now**, or **Fetch it in the cloud**. TorBox
  downloads it (usually a few minutes for a well-shared torrent), and it plays as soon as it's
  ready.
- **Something wrong with TorBox** (key, plan limit, TorBox down): you'll see TorBox's message and
  can stream from peers instead.
- **Keep for offline** on a cloud video downloads it to the phone at full speed. Progress shows in
  your notifications.

Your API key is private: TorBox doesn't allow sharing it. To stop using the cloud, switch off
**Use the cloud first** or tap **Remove my TorBox key**.

## Speed: what to expect

The app is tuned to be as fast as a torrent allows:

- lots of connections;
- every way of finding peers (DHT, PEX, local discovery, UPnP);
- about 40 extra public trackers added to every link;
- it remembers known peers between uses;
- it downloads the part just ahead of what you're watching first.

The top speed still depends on **how many people are sharing the file and on your internet**.
A popular torrent on home Wi-Fi starts in seconds. One with only a couple of people sharing will be
slow in any app. Mobile networks usually block incoming connections, so Wi-Fi is faster.

**Wi-Fi only** is on to start with, so the app never uses your mobile data. Switch it off in
Settings if you want to stream on mobile data.

## Xiaomi / Redmi / POCO setup

For kept videos to keep downloading with the screen off: Settings → **Open this app's phone
settings** → **Battery saver** → *No restrictions*, and switch **Autostart** on.

## Good free videos to test with

Blender's open films: *Sintel* (it has subtitles inside), *Big Buck Bunny*, *Tears of Steel*.
Also any public-domain film on archive.org (every item there has a torrent link).

Use it for videos you're allowed to watch. Your internet provider can see torrent traffic.
