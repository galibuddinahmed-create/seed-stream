# Seed Stream

Your own streaming library, built on your TorBox account. What's saved in TorBox shows up as
posters: series with artwork, seasons and every episode, plus your films. Videos stream from TorBox
at full speed, and the app remembers what you watched and where you stopped.

It can also stream straight from peers with no TorBox account. It's built on **libtorrent** (the
engine inside qBittorrent) and **VLC's player**.

## Install

1. On your phone, open
   **https://github.com/galibuddinahmed-create/seed-stream/releases/latest/download/Seed-Stream.apk**
   (you need to be signed in to GitHub, since the repository is private).
2. Open the downloaded file and tap **Install**. If the phone asks, allow installs from your browser.
3. Updates install the same way, on top of the old version. Your key, history and kept videos stay.

## Your library on your own PC (Seed Stream Server)

Instead of TorBox, the library can live on your own Windows PC: free, as big as your disk, and nothing
expires. A video starts playing while the PC is still downloading it.

1. On the PC, download **Seed-Stream-Server.exe** from the same Releases page:
   https://github.com/galibuddinahmed-create/seed-stream/releases/latest/download/Seed-Stream-Server.exe
2. Run it. Windows may say "Windows protected your PC": click **More info → Run anyway**. Click **Yes** to
   install. If Windows asks about network access, click **Allow** (your phone can't reach the PC otherwise).
3. A page opens with a **6-digit pairing code**. There's also a blue play icon by the clock.
4. On the phone: Seed Stream → Settings → **Where your library lives → My PC → Find my PC** (phone on the
   same Wi-Fi), then type the code.

Things to know:
- The PC has to be **on and awake**. The server keeps it awake while something downloads or streams; there's
  a setting on its page to keep it awake all the time. Closing a laptop's lid still puts it to sleep.
- Downloads go to **Videos\Seed Stream** on the PC. A title can be deleted from the PC in the app (title
  page → ⋮ → Delete from your PC).
- Away from home, the phone can't reach the PC yet. Tailscale (a free app on both) would make that work: ask
  for it to be set up.
- The PC does the torrenting, so your internet provider can see it.

## Set up TorBox

1. Sign up at **torbox.app**. Saving permanently needs a paid plan (Essential is about $3/month).
2. Open **torbox.app/settings** and copy your **API key**.
3. In Seed Stream: tap **Connect TorBox** (or the settings icon), paste the key, then **Save & test**.

Everything already in your TorBox account appears on the home screen.

## Using it

- **Add:** tap **+** and paste a magnet link or open a .torrent file. Links tapped in the browser or
  shared to the app ask before saving. There's no torrent search: you add the links.
- **Series:** episodes group themselves by show and season, even from separate torrents. Open a
  series to see every episode. Faded ones aren't in your library yet.
- **Play:** the big button resumes or plays the next episode. At the end of an episode the next one
  starts after 8 seconds, including into the next season.
- **Press and hold an episode** for Keep for offline, Mark as watched, and other choices.
- **Download arrow:** keeps that episode on the phone for watching with no internet.
- **My stuff:** time watched, what's on the phone, and your history.
- **Wrong or missing artwork:** open the title → **⋮** → *Fix artwork and episode list*, or *Choose a
  picture from the phone*. Films have no automatic posters, so they use a coloured title card
  unless you choose a picture.

## How long TorBox keeps things

- Normally TorBox removes files **30 days after they were last played**.
- **AirLock** is its permanent storage: Essential 300 GB, Standard 500 GB, Pro 1 TB, free plan none.
- What you add through the app goes into AirLock by itself (there's a switch in Settings). For
  series that were already in your account, open the series and tap **Save permanently**.
- If your plan lapses, AirLock files go back to the 30-day rule after 7 days. TorBox can also
  remove files for copyright or server reasons, even from AirLock.
- The app never deletes from your TorBox account. To delete, use torbox.app.

## Speed

Videos that are ready in TorBox play at your internet's full speed. A new torrent has to be fetched
by TorBox first: instant for popular ones, longer for rare ones. While it fetches you can tap
**Stream from peers**, which is only as fast as the people sharing it.

**Wi-Fi only** is on to start with, so the app never uses your mobile data. Change it in Settings.

## Privacy

- Your TorBox key stays on the phone and only goes to TorBox.
- For artwork and episode names, series names are sent to TVmaze.com. Switch that off in Settings if
  you like. Artwork and episode guides: TVmaze (CC BY-SA).
- When streaming from peers, your internet provider and the peers can see the torrent traffic.

## Xiaomi / Redmi / POCO setup

For kept videos to keep downloading with the screen off: Settings → **Open this app's phone
settings** → **Battery saver** → *No restrictions*, and switch **Autostart** on.

Use it for videos you're allowed to watch.
