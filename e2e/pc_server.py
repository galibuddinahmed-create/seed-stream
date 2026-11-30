"""Runs the real Seed Stream Server on the test machine, with a series already in its download folder.

The emulator reaches it at 10.0.2.2. Its status page answers here because this script is on the same
machine, which is how the test reads the pairing code, like a person looking at the PC's screen.
"""
import hashlib
import json
import os
import shutil
import subprocess
import time
import urllib.request
import uuid
from pathlib import Path

PORT = 8710
ADDRESS = f"10.0.2.2:{PORT}"  # the test machine, as the emulator sees it
NAME = "Test PC"
SERIES = "Harbour Lights S01"


def bencode(value):
    if isinstance(value, int):
        return b"i%de" % value
    if isinstance(value, bytes):
        return b"%d:%s" % (len(value), value)
    if isinstance(value, str):
        return bencode(value.encode())
    if isinstance(value, list):
        return b"l" + b"".join(bencode(v) for v in value) + b"e"
    if isinstance(value, dict):
        return b"d" + b"".join(bencode(k) + bencode(value[k]) for k in sorted(value)) + b"e"
    raise TypeError(value)


def make_torrent(folder, piece_length=256 << 10):
    """A .torrent for every file in [folder], in a stable order."""
    files = sorted(p for p in folder.rglob("*") if p.is_file())
    pieces, buffer = [], b""
    for f in files:
        with f.open("rb") as source:
            while chunk := source.read(1 << 20):
                buffer += chunk
                while len(buffer) >= piece_length:
                    pieces.append(hashlib.sha1(buffer[:piece_length]).digest())
                    buffer = buffer[piece_length:]
    if buffer:
        pieces.append(hashlib.sha1(buffer).digest())
    info = {
        "name": folder.name,
        "piece length": piece_length,
        "pieces": b"".join(pieces),
        "files": [{"length": f.stat().st_size, "path": list(f.relative_to(folder).parts)} for f in files],
    }
    return bencode({"info": info}), hashlib.sha1(bencode(info)).hexdigest()


class PcServer:
    def __init__(self, binary, media, work=Path("e2e-pc")):
        self.work = work.resolve()
        shutil.rmtree(self.work, ignore_errors=True)
        self.home = self.work / "home"
        self.downloads = self.work / "downloads"
        self.series = self.downloads / SERIES
        self.series.mkdir(parents=True)
        self.home.mkdir(parents=True)
        # Already downloaded: complete files, as they'd be after a finished download.
        shutil.copy(Path(media) / "ep1.mp4", self.series / "Harbour.Lights.S01E01.mp4")
        shutil.copy(Path(media) / "ep2.mp4", self.series / "Harbour.Lights.S01E02.mp4")
        self.torrent, self.hash = make_torrent(self.series)
        (self.home / "config.json").write_text(json.dumps(
            {"port": PORT, "name": NAME, "download_dir": str(self.downloads)}), encoding="utf-8")
        env = dict(os.environ, SEEDSTREAM_HOME=str(self.home))
        self.log = (self.work / "server-output.txt").open("w")
        os.chmod(binary, 0o755)
        self.process = subprocess.Popen([binary, "--headless"], env=env, stdout=self.log, stderr=subprocess.STDOUT)
        self.token = ""
        for _ in range(60):
            try:
                if self.hello()["app"] == "seed-stream-server":
                    break
            except OSError:
                time.sleep(0.5)
        else:
            raise RuntimeError("Seed Stream Server didn't start")

    def call(self, method, path, body=None, headers=None, local=False):
        request = urllib.request.Request(f"http://{'localhost' if local else '127.0.0.1'}:{PORT}{path}",
                                         data=body, method=method, headers=headers or {})
        if self.token and not local:
            request.add_header("Authorization", f"Bearer {self.token}")
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.loads(response.read() or b"null")

    def hello(self):
        return self.call("GET", "/v1/api/hello")["data"]

    def code(self):
        """The pairing code, as the PC's screen shows it."""
        return self.call("GET", "/local/status", local=True)["code"]

    def pair_test_tool(self):
        body = json.dumps({"code": self.code(), "device": "e2e test tool"}).encode()
        self.token = self.call("POST", "/v1/api/pair", body, {"Content-Type": "application/json"})["data"]["token"]

    def add_series(self):
        boundary = uuid.uuid4().hex
        body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"series.torrent\"\r\n"
                f"Content-Type: application/x-bittorrent\r\n\r\n").encode() + self.torrent + f"\r\n--{boundary}--\r\n".encode()
        added = self.call("POST", "/v1/api/torrents/createtorrent", body,
                          {"Content-Type": f"multipart/form-data; boundary={boundary}"})
        return added["data"]["torrent_id"]

    def items(self):
        return self.call("GET", "/v1/api/torrents/mylist")["data"] or []

    def stop(self):
        self.process.terminate()
        try:
            self.process.wait(10)
        except subprocess.TimeoutExpired:
            self.process.kill()
        self.log.close()
