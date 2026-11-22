"""Stand-ins for TorBox, its CDN and TVmaze, for the emulator test.

Every show, film and video here is made up and generated on the test machine: nothing real is
fetched and no real account is used. The API shapes follow TorBox's documented responses.
"""
import hashlib
import json
import re
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

PORT = 8765
BASE = f"http://10.0.2.2:{PORT}"  # this computer, as the emulator sees it
TEST_KEY = "test-key-e2e-only"
EPISODE_SECONDS = 22
FILM_SECONDS = 100



def test_hash(name):
    return hashlib.sha1(f"seed-stream-test-{name}".encode()).hexdigest()


HASH_SEASON1 = test_hash("season1")
HASH_SEASON2 = test_hash("season2")
HASH_FILM = test_hash("film")
HASH_EPISODE3 = test_hash("episode3")
HASH_SLOW = test_hash("slow")
HASH_OUTSIDE = test_hash("outside")


class State:
    def __init__(self, media):
        self.media = Path(media)
        self.lock = threading.RLock()
        self.next_id = 100
        self.items = []
        self.requests = []  # (what, detail)
        self.airlocked = []
        self.created = []
        self.slow_ready = False
        self.drop_film_once = False
        self.dropped_link = None
        self.links = 0
        self.add(HASH_SEASON1, "Harbour Lights S01", [
            # The # checks that Keep copes with awkward file names.
            ("Harbour Lights S01/Harbour.Lights.S01E01.Take #1.mp4", "ep1.mp4"),
            ("Harbour Lights S01/Harbour.Lights.S01E02.mp4", "ep2.mp4"),
            ("Harbour Lights S01/Harbour.Lights.S01E02.en.srt", "ep2.srt"),
        ], created="2026-11-03T10:00:00Z")
        self.add(HASH_SEASON2, "Harbour.Lights.S02E01.720p", [
            ("Harbour.Lights.S02E01.720p.mp4", "ep4.mp4"),
        ], created="2026-11-02T10:00:00Z")
        self.add(HASH_FILM, "Paper Boats 2024", [
            ("Paper Boats 2024/Paper.Boats.2024.1080p.mp4", "film.mp4"),
        ], created="2026-11-01T10:00:00Z")

    def add(self, digest, name, files, ready=True, created=None):
        self.next_id += 1
        item = {
            "id": self.next_id, "auth_id": "test", "hash": digest, "name": name, "magnet": None,
            "active": not ready, "created_at": created or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "download_state": "cached" if ready else "downloading", "seeds": 4, "peers": 1,
            "progress": 1 if ready else 0.35, "download_speed": 0 if ready else 42_000_000,
            "eta": 0 if ready else 90, "expires_at": "2026-12-22T10:00:00Z" if ready else None,
            "download_present": ready, "download_finished": ready, "airlocked": False,
            "alternative_hashes": [], "files": [],
        }
        for index, (path, local) in enumerate(files):
            item["files"].append({
                "id": index, "name": path, "short_name": path.rsplit("/", 1)[-1],
                "size": (self.media / local).stat().st_size, "_local": local,
            })
        item["size"] = sum(f["size"] for f in item["files"])
        self.items.append(item)
        return item

    def public(self, item):
        copy = dict(item)
        copy["files"] = [{k: v for k, v in f.items() if not k.startswith("_")} for f in item["files"]]
        return copy

    def finish_slow(self):
        with self.lock:
            for item in self.items:
                if item["hash"] == HASH_SLOW:
                    item.update(active=False, download_state="cached", progress=1, download_speed=0, eta=0,
                                download_present=True, download_finished=True)

    def seen(self, what, detail=None):
        with self.lock:
            return [d for w, d in self.requests if w == what and (detail is None or d == detail)]


def ffmpeg(*args):
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *args], check=True)


def make_media(folder):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)

    def video(name, seconds, hue, tone):
        ffmpeg("-f", "lavfi", "-i", f"testsrc2=size=640x360:rate=25:duration={seconds},hue=h={hue}",
               "-f", "lavfi", "-i", f"sine=frequency={tone}:duration={seconds}",
               "-c:v", "libx264", "-preset", "ultrafast", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
               "-b:v", "700k", "-g", "50", "-c:a", "aac", "-b:a", "64k", "-movflags", "+faststart",
               str(folder / name))

    for n, hue in ((1, 0), (2, 70), (3, 140), (4, 210), (5, 280)):
        video(f"ep{n}.mp4", EPISODE_SECONDS, hue, 300 + n * 50)
    video("film.mp4", FILM_SECONDS, 30, 440)
    (folder / "ep2.srt").write_text("1\n00:00:01,000 --> 00:00:20,000\nA test subtitle\n", encoding="utf-8")

    def picture(name, size, first, second):
        width, height = size.split("x")
        # Fixed end points: by default ffmpeg picks random ones, so each run got a different picture.
        ffmpeg("-f", "lavfi", "-i",
               f"gradients=size={size}:c0={first}:c1={second}:x0=0:y0=0:x1={int(width) - 1}:y1={int(height) - 1}:duration=1",
               "-frames:v", "1", str(folder / name))

    picture("poster.jpg", "680x1000", "0x1f6f8b", "0xe9c46a")
    picture("backdrop.jpg", "1920x1080", "0xc8641e", "0xf0b060")  # orange all over: no placeholder is
    picture("still.jpg", "480x270", "0x3a7d7c", "0xf2b880")


def show(show_id=7):
    return {
        "id": show_id, "name": "Harbour Lights", "url": "https://www.tvmaze.com/shows/7/harbour-lights",
        "premiered": "2021-03-01", "genres": ["Drama", "Mystery"], "status": "Ended", "weight": 60,
        "network": {"name": "Test Channel"}, "webChannel": None,
        "summary": "<p>A made-up series for testing: a small port town &amp; the lighthouse that won't go dark.</p>",
        "image": {"medium": f"{BASE}/img/poster.jpg", "original": f"{BASE}/img/poster.jpg"},
    }


EPISODES = [
    (1, 1, "The Tide"), (1, 2, "Low Water"), (1, 3, "Signal Fire"),
    (2, 1, "Return"), (2, 2, "Open Sea"),
]


def make_handler(state):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def note(self, what, detail=None):
            with state.lock:
                state.requests.append((what, detail))

        def send_json(self, value, status=200):
            body = json.dumps(value).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def ok(self, data, detail="OK"):
            self.send_json({"success": True, "error": None, "detail": detail, "data": data})

        def fail(self, error, detail, status=400):
            self.send_json({"success": False, "error": error, "detail": detail, "data": None}, status)

        def authorised(self):
            if self.headers.get("Authorization") == f"Bearer {TEST_KEY}":
                return True
            self.fail("BAD_TOKEN", "Bad key.", 403)
            return False

        def body(self):
            return self.rfile.read(int(self.headers.get("Content-Length") or 0))

        def do_GET(self):
            url = urlparse(self.path)
            query = {k: v[0] for k, v in parse_qs(url.query).items()}
            path = url.path
            try:
                self.get(path, query)
            except (BrokenPipeError, ConnectionResetError):
                pass  # the player hangs up every time it seeks

        def get(self, path, query):
            if path == "/v1/api/user/me":
                if self.authorised():
                    self.ok({"plan": 1, "premium_expires_at": "2027-01-15T00:00:00Z"})
            elif path == "/v1/api/torrents/mylist":
                if not self.authorised():
                    return
                self.note("mylist")
                with state.lock:
                    if "id" in query:
                        found = [i for i in state.items if str(i["id"]) == query["id"]]
                        data = state.public(found[0]) if found else None
                    else:
                        data = [state.public(i) for i in state.items][int(query.get("offset", 0)):]
                if data is None:
                    self.fail("ITEM_NOT_FOUND", "Not found.", 404)
                else:
                    self.ok(data)
            elif path == "/v1/api/torrents/requestdl":
                self.request_link(query)
            elif path.startswith("/cdn/"):
                self.serve_video(path)
            elif path == "/tvmaze/search/shows":
                self.note("search", query.get("q"))
                wanted = "harbour lights" in query.get("q", "").lower()
                self.send_json([{"score": 1.0, "show": show()}] if wanted else [])
            elif path == "/tvmaze/shows/7":
                self.send_json(show())
            elif path == "/tvmaze/shows/7/episodes":
                self.send_json([
                    {"id": n, "season": s, "number": e, "name": name, "airdate": f"2021-03-0{n + 1}", "runtime": 45,
                     "summary": f"<p>{name}: a test episode summary.</p>",
                     "image": {"medium": f"{BASE}/img/still.jpg"}}
                    for n, (s, e, name) in enumerate(EPISODES)
                ])
            elif path == "/tvmaze/shows/7/images":
                self.send_json([{"type": "background", "main": True,
                                 "resolutions": {"original": {"url": f"{BASE}/img/backdrop.jpg"}}}])
            elif re.fullmatch(r"/img/(poster|backdrop|still)\.jpg", path):
                self.note("image", path.rsplit("/", 1)[-1])
                data = (state.media / path.rsplit("/", 1)[-1]).read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self.fail("ENDPOINT_NOT_FOUND", path, 404)

        def request_link(self, query):
            if query.get("token") != TEST_KEY:
                return self.fail("BAD_TOKEN", "Bad key.", 403)
            with state.lock:
                found = [(i, f) for i in state.items for f in i["files"]
                         if str(i["id"]) == query.get("torrent_id") and str(f["id"]) == query.get("file_id")]
                if not found:
                    return self.fail("ITEM_NOT_FOUND", "No such file.", 404)
                local = found[0][1]["_local"]
                state.links += 1
                link = f"/cdn/{state.links}/{local}"
                if local == "film.mp4" and state.drop_film_once:
                    state.drop_film_once = False
                    state.dropped_link = link
            self.note("link", local)
            if query.get("redirect") == "true":
                self.send_response(307)
                self.send_header("Location", BASE + link)
                self.send_header("Content-Length", "0")
                self.end_headers()
            else:
                self.ok(BASE + link)

        def serve_video(self, path):
            local = path.rsplit("/", 1)[-1]
            file = state.media / local
            if not re.fullmatch(r"[a-z0-9]+\.(mp4|srt)", local) or not file.exists():
                return self.fail("ITEM_NOT_FOUND", local, 404)
            size = file.stat().st_size
            start, end = 0, size - 1
            wanted = re.fullmatch(r"bytes=(\d+)-(\d*)", self.headers.get("Range") or "")
            if wanted:
                start = int(wanted.group(1))
                end = min(end, int(wanted.group(2))) if wanted.group(2) else end
            stop_at = end + 1
            if path == state.dropped_link:
                # This link dies 45% of the way through, like one that expired.
                stop_at = min(stop_at, int(size * 0.45))
                if start >= stop_at:
                    self.note("dropped", local)
                    return self.fail("LINK_OFFLINE", "Expired.", 410)
            if start > end:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.note("cdn", local)
            self.send_response(206 if wanted else 200)
            self.send_header("Content-Type", "video/mp4" if local.endswith("mp4") else "application/x-subrip")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            if wanted:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            with file.open("rb") as source:
                source.seek(start)
                left = stop_at - start
                while left > 0:
                    chunk = source.read(min(65536, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
            self.close_connection = True

        def do_POST(self):
            body = self.body()
            if urlparse(self.path).path != "/v1/api/torrents/createtorrent":
                return self.fail("ENDPOINT_NOT_FOUND", self.path, 404)
            if not self.authorised():
                return
            if b'name="magnet"' not in body:
                return self.fail("MISSING_REQUIRED_OPTION", "No magnet in the form.")
            with state.lock:
                if HASH_EPISODE3.encode() in body:
                    item = state.add(HASH_EPISODE3, "Harbour.Lights.S01E03.720p",
                                     [("Harbour.Lights.S01E03.720p.mp4", "ep3.mp4")])
                elif HASH_SLOW.encode() in body:
                    item = state.add(HASH_SLOW, "Night Garden S01E01",
                                     [("Night.Garden.S01E01.mp4", "ep5.mp4")], ready=False)
                else:
                    return self.fail("BOZO_TORRENT", "Unknown test torrent.")
                state.created.append(item["hash"])
            self.ok({"hash": item["hash"], "torrent_id": item["id"], "auth_id": "test"})

        def do_PUT(self):
            body = json.loads(self.body() or b"{}")
            if urlparse(self.path).path != "/v1/api/torrents/edittorrent":
                return self.fail("ENDPOINT_NOT_FOUND", self.path, 404)
            if not self.authorised():
                return
            if set(body) != {"torrent_id", "airlocked"} or body["airlocked"] is not True:
                return self.fail("INVALID_OPTION", f"Unexpected edit: {sorted(body)}")
            with state.lock:
                found = [i for i in state.items if i["id"] == body["torrent_id"]]
                if not found:
                    return self.fail("ITEM_NOT_FOUND", "No such torrent.", 404)
                found[0]["airlocked"] = True
                state.airlocked.append(found[0]["hash"])
            self.ok(None)

        def do_DELETE(self):
            self.note("delete", self.path)
            self.fail("NOT_ALLOWED", "The app must never delete.")

    return Handler


def start(media):
    make_media(media)
    state = State(media)
    server = ThreadingHTTPServer(("127.0.0.1", PORT), make_handler(state))
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return state
