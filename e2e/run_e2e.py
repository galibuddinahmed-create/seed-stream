"""End-to-end test: the real app on an emulator, driven through its screens, against fake_services.

    python3 e2e/run_e2e.py            the library, playback, Keep and offline play (debug build)
    python3 e2e/run_e2e.py upgrade    installs the last published APK, then updates it to the new one
    python3 e2e/run_e2e.py pc         the library on the real Seed Stream Server instead of TorBox
"""
import re
import subprocess
import sys
import time
import traceback
import xml.etree.ElementTree as ET
from pathlib import Path

import fake_services as fake

APP = "com.gahmed.seedstream"
MAIN = f"{APP}/.ui.MainActivity"
DEBUG_APK = "app/build/outputs/apk/debug/app-debug.apk"

out = Path("e2e-out")
out.mkdir(exist_ok=True)
results = []
size = (1080, 2340)


def adb(*args, check=True, binary=False, timeout=90):
    try:
        done = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        print(f"      adb didn't answer within {timeout} s: {args}", flush=True)
        if check:
            raise
        return b"" if binary else ""
    if check and done.returncode != 0:
        raise RuntimeError(f"adb {args} failed: {done.stdout!r} {done.stderr!r}")
    return done.stdout if binary else done.stdout.decode("utf-8", "replace")


def screenshot(name):
    (out / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True, check=False))


# -------------------------------------------------------------------- reading and using the screen

def nodes():
    for _ in range(4):
        adb("shell", "rm", "-f", "/sdcard/ui.xml", check=False)
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml", check=False)
        raw = adb("exec-out", "cat", "/sdcard/ui.xml", check=False)
        try:
            root = ET.fromstring(raw)
        except ET.ParseError:
            time.sleep(1)
            continue
        found = []
        for node in root.iter("node"):
            box = list(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))
            if len(box) == 4 and box[2] > box[0] and box[3] > box[1]:
                found.append((node.get("text", ""), node.get("content-desc", ""), box, node.get("class", "")))
        return found
    return []


def on_screen():
    return [text or desc for text, desc, _, _ in nodes() if text or desc]


def find(wanted, exact=True, last=False):
    wanted = wanted.lower()
    matches = []
    for text, desc, box, kind in nodes():
        for value in (text.lower(), desc.lower()):
            if value and (value == wanted if exact else wanted in value):
                matches.append(box)
                break
    return (matches[-1] if last else matches[0]) if matches else None


def swipe(up=True):
    x = size[0] // 2
    top, bottom = int(size[1] * 0.35), int(size[1] * 0.72)
    start, end = (bottom, top) if up else (top, bottom)
    adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "450")
    time.sleep(1)


def wait_for(wanted, seconds=20, exact=True, scroll=False, last=False):
    until = time.time() + seconds
    swipes = 0
    while time.time() < until:
        box = find(wanted, exact, last)
        if box:
            return box
        if scroll and swipes < 12:
            swipe(up=swipes < 6)
            swipes += 1
        else:
            time.sleep(1)
    return None


def tap(wanted, seconds=20, exact=True, scroll=False, last=False):
    box = wait_for(wanted, seconds, exact, scroll, last)
    if not box:
        raise RuntimeError(f"couldn't find {wanted!r}; on screen: {on_screen()}")
    adb("shell", "input", "tap", str((box[0] + box[2]) // 2), str((box[1] + box[3]) // 2))
    time.sleep(1.5)


def type_text(text):
    adb("shell", f"input text '{text}'")
    time.sleep(1)


def enter(hint, text):
    """Types into a box and makes sure all of it arrived: a fresh keyboard can drop characters."""
    tap(hint)
    for attempt in range(3):
        time.sleep(2)
        for at in range(0, len(text), 6):
            type_text(text[at:at + 6])
        fields = []
        for _ in range(6):  # software rendering can still be catching up with the keys
            fields = [(value, box) for value, _, box, kind in nodes() if kind.endswith("EditText")]
            if any(value == text for value, _ in fields):
                return
            time.sleep(2)
        print(f"      typing attempt {attempt + 1} got {[value for value, _ in fields]}; retrying", flush=True)
        if fields:
            _, box = fields[0]
            adb("shell", "input", "tap", str(box[2] - 12), str((box[1] + box[3]) // 2))
        adb("shell", "input keyevent KEYCODE_MOVE_END " + "KEYCODE_DEL " * (len(text) + 8))
    raise RuntimeError("couldn't type into the box")


def hide_keyboard():
    """Close the on-screen keyboard (it covers buttons, and swipes on it type instead of scrolling)."""
    if "mInputShown=true" in adb("shell", "dumpsys", "input_method", check=False):
        back()


def back():
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(2)


def top_activity():
    dump = adb("shell", "dumpsys", "activity", "activities", check=False)
    found = re.search(r"(?:topResumedActivity|mResumedActivity|ResumedActivity)[:=].*?/([\w.]+)", dump)
    return found.group(1) if found else ""


def wait_activity(name, seconds=20):
    until = time.time() + seconds
    while time.time() < until:
        if name in top_activity():
            return True
        time.sleep(1)
    return False


def to_home():
    for _ in range(5):
        # A dialog or the keyboard can be in the way even when Home is the screen underneath.
        if "MainActivity" in top_activity() and find("Home tab"):
            break
        back()
    else:
        adb("shell", "am", "start", "-n", MAIN)
        time.sleep(3)
    tap("Home tab")


def open_series():
    to_home()
    tap("Series tab")
    tap("Harbour Lights", last=True)
    if not wait_activity("TitleActivity"):
        raise RuntimeError("the series page didn't open")


def until(condition, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return True
        time.sleep(1)
    return bool(condition())


def crashes():
    log = adb("logcat", "-d", "-b", "crash", check=False)
    return log.strip() if APP in log else ""


diagnosed = 0
current_services = None  # the stand-in TorBox, for showing what it was asked


def device_alive():
    return adb("get-state", check=False, timeout=15).strip() == "device"


def last_words(path):
    """When the emulator dies: the end of the device log, and why the test machine thinks it died."""
    print("      ---- the emulator stopped; end of the device log", flush=True)
    noise = re.compile(r"AndroidRuntime: (Using default|Leaving lock|>>>>|Calling main|Shutting down)")
    lines = [x for x in path.read_text(encoding="utf-8", errors="replace").splitlines() if not noise.search(x)]
    for line in lines[-70:]:
        print("      last: " + line[:330], flush=True)
    done = subprocess.run(["sudo", "dmesg"], capture_output=True, text=True, errors="replace")
    telling = re.compile(r"oom|killed process|segfault|trap |qemu|emulator", re.I)
    for line in [x for x in done.stdout.splitlines() if telling.search(x)][-12:]:
        print("      kernel: " + line[:330], flush=True)


def diagnose():
    """What the device and the test machine were doing: printed, so the log alone explains a failure."""
    global diagnosed
    diagnosed += 1
    if diagnosed > 3:
        return
    print("      ---- diagnosis", flush=True)
    for command in (["free", "-m"], ["df", "-h", "/"]):
        done = subprocess.run(command, capture_output=True, text=True)
        print("      host: " + done.stdout.strip().replace("\n", "\n      host: "), flush=True)
    log = adb("logcat", "-d", "-v", "brief", "-t", "4000", check=False, timeout=30)
    telling = re.compile(r"PcLink|AndroidRuntime|FATAL|\bANR\b|F/DEBUG|F/libc|lowmemorykiller|OutOfMemory|Choreographer|"
                         r"Displayed|am_proc_died|has died|Killing .*seedstream|START u0.*seedstream|Force stopping")
    for line in [x for x in log.splitlines() if telling.search(x)][-45:]:
        print("      device: " + line[:400], flush=True)
    state = adb("shell", "dumpsys", "connectivity", check=False, timeout=30)
    for line in [x.strip() for x in state.splitlines() if re.search(r"Active default network|^\s*NetworkAgentInfo", x)][:3]:
        print("      network: " + line[:250], flush=True)
    pid = adb("shell", "pidof", APP, check=False, timeout=15).strip()
    if pid:
        own = adb("logcat", "-d", "-v", "brief", f"--pid={pid}", "-t", "3000", check=False, timeout=30).splitlines()
        for line in [x for x in own if x[:2] in ("W/", "E/") or "PcLink" in x or "TorBoxApi" in x][-25:]:
            print("      app: " + line[:330], flush=True)
    if current_services is not None:
        with current_services.lock:
            recent = current_services.requests[-12:]
        print("      stand-in TorBox was asked: " + ", ".join(f"{w}:{d}" if d else w for w, d in recent), flush=True)
    memory = adb("shell", "dumpsys", "meminfo", APP, check=False, timeout=30)
    for line in memory.splitlines():
        if re.search(r"TOTAL|Native Heap|Dalvik Heap|Graphics|No process", line):
            print("      memory: " + line.strip(), flush=True)


def frames_while_idle(seconds=8):
    time.sleep(3)
    adb("shell", "dumpsys", "gfxinfo", APP, "reset", check=False)
    time.sleep(seconds)
    found = re.search(r"Total frames rendered: (\d+)", adb("shell", "dumpsys", "gfxinfo", APP, check=False))
    return int(found.group(1)) if found else -1


def still_when_idle(name):
    frames = frames_while_idle()
    check(f"{name}: doesn't redraw endlessly", 0 <= frames <= 30, f"({frames} frames in 8 s of doing nothing)")


def check(name, ok, detail=""):
    results.append((name, bool(ok)))
    print(f"{'PASS' if ok else 'FAIL'}  {name}  {detail}", flush=True)
    if not ok:
        slug = re.sub(r"[^a-z0-9]+", "-", name.lower())
        screenshot(f"fail-{slug}")
        try:
            print(f"      on screen: {on_screen()}", flush=True)
        except Exception:
            pass
        crash = crashes()
        if crash:
            print(f"      crash:\n{crash[-4000:]}", flush=True)
        diagnose()


def pixels():
    """What's really drawn, as RGB bytes: the view tree can't show a blank picture or a covered bar."""
    png = adb("exec-out", "screencap", "-p", binary=True, check=False)
    done = subprocess.run(
        ["ffmpeg", "-loglevel", "error", "-f", "image2pipe", "-i", "pipe:0", "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1"],
        input=png, capture_output=True, timeout=60,
    )
    return done.stdout if len(done.stdout) == size[0] * size[1] * 3 else b""


def artwork_drawn(name):
    """The test backdrop fades into orange; the placeholder colours (teal to plum) never are."""
    raw, orange, looked = pixels(), 0, 0
    if raw:
        for y in range(0, int(size[1] * 0.38), 6):
            for x in range(0, size[0], 6):
                at = (y * size[0] + x) * 3
                r, g, b = raw[at], raw[at + 1], raw[at + 2]
                looked += 1
                orange += r > 80 and r > b + 15 and g > 40
    middle = ""
    if raw:
        at = (int(size[1] * 0.16) * size[0] + size[0] // 2) * 3
        middle = f"; middle colour {tuple(raw[at:at + 3])}"
    check(f"{name}: the wallpaper is really drawn", looked and orange > looked * 0.02,
          f"({orange} of {looked} samples{middle})")


def tab_bar_drawn():
    """The selected tab's blue icon AND its label, clear of the navigation bar."""
    raw, rows = pixels(), []
    if raw:
        for y in range(int(size[1] * 0.80), size[1]):
            for x in range(0, size[0] // 4, 2):
                at = (y * size[0] + x) * 3
                r, g, b = raw[at], raw[at + 1], raw[at + 2]
                if abs(r - 0x4C) < 24 and abs(g - 0x8D) < 24 and abs(b - 0xFF) < 24:
                    rows.append(y)
                    break
    tall = max(rows) - min(rows) if rows else 0
    check("tab bar: icon and label are both visible", tall >= 80, f"({tall} px)")


def inside_screen(name):
    """Nothing drawn off the side of the screen, and the tabs all fit."""
    tabs = [find(f"{tab} tab") for tab in ("Home", "Series", "Films", "My stuff")]
    ok = all(tabs) and all(box[0] >= 0 and box[2] <= size[0] for box in tabs)
    check(f"{name}: all four tabs fit on screen", ok, tabs)


# -------------------------------------------------------------------- the steps

def connect(services):
    adb("shell", "am", "start", "-n", MAIN)
    check("a new install offers to connect TorBox", wait_for("Connect TorBox", 60))
    screenshot("01-welcome")
    tap("Connect TorBox")
    enter("Paste your TorBox API key", fake.TEST_KEY)
    hide_keyboard()
    tap("Save & test", scroll=True)
    check("the key connects", wait_for("Connected to TorBox", 30, exact=False))
    screenshot("02-settings")
    to_home()


def library(services):
    check("home shows the series from TorBox", wait_for("Harbour Lights", 45))
    check("artwork is fetched", until(lambda: services.seen("image", "backdrop.jpg"), 40))
    time.sleep(4)
    screenshot("03-home")
    inside_screen("home")
    artwork_drawn("home")
    tab_bar_drawn()
    still_when_idle("home")
    check("only series names go to TVmaze, not films", "Paper Boats" not in " ".join(map(str, services.seen("search"))))

    tap("Films tab")
    check("films have their own tab", wait_for("Paper Boats 2024", 15))
    screenshot("04-films")

    open_series()
    time.sleep(3)
    screenshot("05-series")
    artwork_drawn("series page")
    still_when_idle("series page")
    check("series page: seasons", find("Season 1") and find("Season 2"))
    check("series page: episode names", wait_for("1. The Tide", scroll=True))
    check("series page: unsaved episodes are listed too", wait_for("3. Signal Fire", scroll=True))
    check("series page: says what isn't saved", wait_for("Not in your library", exact=False, scroll=True))
    screenshot("06-episodes")
    check("episode pictures are fetched", services.seen("image", "still.jpg"))
    tap("Season 2", scroll=True)
    check("season 2 comes from another torrent", wait_for("1. Return", scroll=True))
    screenshot("07-season2")


def open_link(link):
    """A magnet link opened from another app (as a browser does). Typing it is tested elsewhere."""
    adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", link, APP)
    tap("Save", 25)


def add_episode(services):
    to_home()
    open_link(f"magnet:?xt=urn:btih:{fake.HASH_EPISODE3}")
    check("adding saves to TorBox", until(lambda: fake.HASH_EPISODE3 in services.created, 25))
    check("adding opens the series page", wait_activity("TitleActivity", 30))
    check("what's added is saved permanently", until(lambda: fake.HASH_EPISODE3 in services.airlocked, 25))
    check("nothing else was changed on the account", services.airlocked == [fake.HASH_EPISODE3], services.airlocked)
    check("the new episode is counted", wait_for("4 of 5 episodes saved", 20, exact=False, scroll=True))


def binge(services):
    open_series()
    tap("Play S1 E1", scroll=True)
    check("the player opens", wait_activity("PlayerActivity"))
    check("episode 1 streams from the cloud", until(lambda: services.seen("cdn", "ep1.mp4"), 30))
    time.sleep(8)
    screenshot("08-player")
    check("the player doesn't crash", not crashes())
    check("next plays by itself", until(lambda: services.seen("cdn", "ep2.mp4"), 90))
    # By the time the next episode starts, the player has had the whole of episode 2 to load them.
    until(lambda: services.seen("cdn", "ep2.srt") or services.seen("cdn", "ep3.mp4"), 90)
    check("the episode's subtitles load", until(lambda: services.seen("cdn", "ep2.srt"), 5))
    time.sleep(6)
    screenshot("09-subtitled-episode")
    check("next crosses into another torrent", until(lambda: services.seen("cdn", "ep3.mp4"), 90))
    check("next crosses into the next season", until(lambda: services.seen("cdn", "ep4.mp4"), 90))
    check("the last episode closes the player", until(lambda: "PlayerActivity" not in top_activity(), 90))
    open_series()
    check("watched episodes are ticked", wait_for("✓ Watched", exact=False, scroll=True))
    screenshot("10-watched")


def resume(services):
    to_home()
    tap("Films tab")
    tap("Paper Boats 2024", last=True)
    services.drop_film_once = True
    tap("Play", scroll=True)
    check("the film plays", wait_activity("PlayerActivity"))
    check("a dropped link is replaced", until(lambda: len(services.seen("link", "film.mp4")) >= 2, 95))
    time.sleep(8)
    check("a dropped link doesn't end the film", "PlayerActivity" in top_activity())
    back()
    to_home()
    card = wait_for("Continue Paper Boats 2024", 20, scroll=True)
    check("the film is in Continue watching", card)
    screenshot("11-continue")
    left = re.search(r"(\d+)(s|m) left", " ".join(on_screen()))
    check("it remembers how far you got", left, left and left.group(0))
    if not card:
        return
    tap("Continue Paper Boats 2024", scroll=True)
    check("Continue opens the player", wait_activity("PlayerActivity"))
    time.sleep(9)
    back()
    to_home()
    # Had it started again from the beginning, 9 seconds in wouldn't count as "continue watching".
    check("Continue resumes rather than restarting", wait_for("Continue Paper Boats 2024", 20, scroll=True))
    tap("My stuff tab")
    check("time watched is counted", wait_for("Watched ", exact=False, scroll=True))
    screenshot("12-my-stuff")


def fetching(services):
    to_home()
    tap("Add to library")
    link = f"magnet:?xt=urn:btih:{fake.HASH_SLOW}"
    tap("Cancel")  # the + dialog itself is tested elsewhere; the link arrives as if from a browser
    open_link(link)
    check("shows TorBox fetching", wait_for("TorBox is fetching it", 25, exact=False))
    screenshot("13-fetching")
    tap("Stream from peers")
    # That screen has a spinner, so uiautomator can't read it: ask Android what's running instead.
    engine_running = until(
        lambda: "EngineService" in adb("shell", "dumpsys", "activity", "services", APP, check=False), 40,
    )
    check("streaming from peers is still there", engine_running and "FilesActivity" in top_activity())
    time.sleep(6)
    screenshot("13b-peers")
    check("the torrent engine doesn't crash", not crashes())
    back()
    to_home()
    open_link(link)
    check("adding twice finds the first one", wait_for("TorBox is fetching it", 25, exact=False))
    check("adding twice doesn't use up a second download", services.created.count(fake.HASH_SLOW) == 1)
    tap("Back to library")
    check("home shows what's being fetched", wait_for("TorBox is fetching", 20, scroll=True))
    check("nothing is made permanent before it's ready", fake.HASH_SLOW not in services.airlocked)
    services.finish_slow()
    check("it becomes permanent once ready", until(lambda: fake.HASH_SLOW in services.airlocked, 60))
    tap("Series tab")
    check("it appears as a series once ready", wait_for("Night Garden", 30))
    screenshot("14-series-grid")


def outside_link(services):
    to_home()
    before = list(services.created)
    outside = fake.HASH_OUTSIDE
    adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", f"magnet:?xt=urn:btih:{outside}", APP)
    check("a link from outside asks first", wait_for("Save to your library?", 20))
    check("and saves nothing until you agree", services.created == before)
    tap("Cancel")
    tap("My stuff tab")
    back()
    check("Back goes to Home from another tab",
          "MainActivity" in top_activity() and wait_for("Continue watching", 15, scroll=True))


def save_old_series(services):
    open_series()
    tap("Save permanently", scroll=True)
    tap("Save")
    wanted = {fake.HASH_SEASON1, fake.HASH_SEASON2}
    check("a whole series can be saved permanently", until(lambda: wanted <= set(services.airlocked), 25))
    check("and says so", wait_for("Saved permanently in TorBox", 20, scroll=True))
    screenshot("15-saved")


def keep_offline(services):
    open_series()
    tap("Season 1", scroll=True)
    tap("Keep: The Tide", scroll=True)
    check("Keep downloads from the cloud", until(lambda: len(services.seen("link", "ep1.mp4")) >= 2, 40))
    check("Keep finishes and shows On phone", wait_for("On phone", 100, exact=False))
    screenshot("16-kept")

    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    try:
        time.sleep(6)
        streamed = len(services.seen("cdn", "ep1.mp4"))
        tap("1. The Tide", scroll=True)
        check("a kept episode opens with no internet", wait_activity("PlayerActivity"))
        time.sleep(6)
        screenshot("17-offline")
        check("it plays from the phone", len(services.seen("cdn", "ep1.mp4")) == streamed and not crashes())
        back()
        to_home()
        tap("Series tab")
        check("the library still shows with no internet", wait_for("Harbour Lights", 20, scroll=True))
        screenshot("18-offline-home")
    finally:
        network_on()  # the next test runs on this same emulator


def network_on():
    """Wi-Fi on, and wait until Android has a network again."""
    adb("shell", "svc", "wifi", "enable", check=False)
    for _ in range(45):
        state = adb("shell", "dumpsys", "connectivity", check=False, timeout=30)
        active = re.search(r"Active default network: (\S+)", state)
        if active and active.group(1) != "none":
            time.sleep(3)
            return
        time.sleep(2)
    print("      (no network yet after turning Wi-Fi on)", flush=True)


STEPS = [connect, library, add_episode, binge, resume, fetching, outside_link, save_old_series, keep_offline]


# -------------------------------------------------------------------- running

def wait_booted():
    global size
    adb("wait-for-device", timeout=300)
    for _ in range(180):
        if adb("shell", "getprop", "sys.boot_completed", check=False).strip() == "1":
            time.sleep(10)
            break
        time.sleep(2)
    else:
        raise RuntimeError("the emulator didn't finish booting")
    adb("shell", "wm", "dismiss-keyguard", check=False)
    for setting in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb("shell", "settings", "put", "global", setting, "0")
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1", check=False)
    adb("shell", "svc", "power", "stayon", "true", check=False)
    adb("shell", "settings", "put", "secure", "immersive_mode_confirmations", "confirmed", check=False)
    # The emulator's network can count as metered, and Wi-Fi only (on by default) would block everything.
    adb("shell", "cmd", "netpolicy", "set", "metered-network", "AndroidWifi", "false", check=False)
    adb("shell", "svc", "data", "disable", check=False)
    adb("logcat", "-G", "8M", check=False)
    # Vulkan drawing hangs the emulator's software GPU on newer Android images.
    adb("shell", "setprop", "debug.hwui.renderer", "skiagl", check=False)
    w, h = re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1]
    size = (int(w), int(h))


def allow_notifications():
    if int(adb("shell", "getprop", "ro.build.version.sdk").strip()) >= 33:
        adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS", check=False)


def pc_scenario():
    """The real server program: pair by typed address and code, browse, play, delete from the PC."""
    import pc_server

    services = fake.start("e2e-media")  # still the stand-in TVmaze, for artwork
    pc = pc_server.PcServer("server-bin/seed-stream-server-linux-amd64", "e2e-media")
    try:
        pc.pair_test_tool()
        series_id = pc.add_series()
        check("the server takes a .torrent of files it already has",
              until(lambda: any(i["id"] == series_id and i["download_finished"] for i in pc.items()), 60),
              [(i["name"], i["download_state"], round(i["progress"], 2)) for i in pc.items()])

        network_on()  # in case the library test stopped while its Wi-Fi was off
        adb("uninstall", APP, check=False)
        adb("install", DEBUG_APK, timeout=240)
        allow_notifications()
        adb("logcat", "-b", "crash", "-c", check=False)
        adb("shell", "am", "start", "-n", MAIN)
        tap("Connect my PC", 60)
        tap("Type its address", scroll=True)
        enter("For example 192.168.1.20:8710", pc_server.ADDRESS)
        tap("Connect")
        if not wait_for("6-digit code", 25):
            check("the PC answers at the typed address", False)
            print(f"      the server answers here: {pc.hello()}", flush=True)
        code = pc.code()
        enter("6-digit code", code)
        tap("Pair")
        check("pairing with the PC's code works", wait_for(f"Paired with {pc_server.NAME}", 30, exact=False, scroll=True))
        check("the code is used up once paired", pc.code() != code)
        screenshot("pc-01-paired")
        to_home()
        check("the PC's series is in the library", wait_for("Harbour Lights", 45))
        screenshot("pc-02-home")

        open_series()
        check("its episodes are listed", wait_for("1. The Tide", scroll=True))
        check("nothing TorBox-only shows for a PC", not find("Save permanently", exact=False))
        tap("Play S1 E1", scroll=True)
        check("the player opens", wait_activity("PlayerActivity"))
        time.sleep(10)
        screenshot("pc-03-player")
        check("it streams from the PC without crashing", "PlayerActivity" in top_activity() and not crashes())
        check("next plays from the PC too, then the player closes",
              until(lambda: "PlayerActivity" not in top_activity(), 120))
        open_series()
        check("watched episodes are ticked", wait_for("✓ Watched", exact=False, scroll=True))

        tap("More options")
        tap("Delete from your PC")
        tap("Delete")
        check("deleting removes it from the PC's library", until(lambda: not pc.items(), 30))
        check("and its files from the PC's disk", until(lambda: not pc.series.exists(), 15),
              sorted(p.name for p in pc.downloads.rglob("*")))
        check("the app leaves the deleted series", until(lambda: "MainActivity" in top_activity(), 15))
        check("no crashes", not crashes())
    finally:
        pc.stop()
        tail = (pc.work / "server-output.txt").read_text(encoding="utf-8", errors="replace").splitlines()[-25:]
        print("      server: " + "\n      server: ".join(tail), flush=True)
    del services


def upgrade():
    """The APK people really install, over the one they already have."""
    adb("uninstall", APP, check=False)
    adb("install", "previous/Seed-Stream.apk", timeout=240)
    allow_notifications()
    adb("shell", "am", "start", "-n", MAIN)
    check("the published app starts", wait_activity("MainActivity", 90))
    time.sleep(8)
    adb("logcat", "-b", "crash", "-c", check=False)
    adb("install", "-r", "release/Seed-Stream.apk", timeout=240)
    check("the update installs over it", True)
    time.sleep(8)  # Android finishes replacing the package (and kills the old process) after install returns
    print("      " + adb("shell", "am", "start", "-W", "-n", MAIN, check=False).strip().replace("\n", " | "), flush=True)
    check("the update starts", wait_for("Connect TorBox", 90))
    check("the update doesn't crash", not crashes())
    screenshot("upgrade")


def scenario():
    global current_services
    services = fake.start("e2e-media")
    current_services = services
    adb("uninstall", APP, check=False)
    adb("install", DEBUG_APK, timeout=240)
    allow_notifications()
    adb("logcat", "-b", "crash", "-c", check=False)
    for step in STEPS:
        if not device_alive():
            check("the emulator kept running", False, f"(gone before {step.__name__})")
            break
        try:
            step(services)
        except Exception as e:
            check(f"step {step.__name__}", False, e)
            traceback.print_exc()
            if step is connect:
                break
    check("no crashes", not crashes())
    check("nothing was deleted from the account", not services.seen("delete"))
    print("service calls:", {w: len(services.seen(w)) for w in ("mylist", "link", "cdn", "image", "search")})


def main():
    wait_booted()
    log_path = out / f"logcat-{sys.argv[1] if sys.argv[1:] else 'library'}.txt"
    log_file = log_path.open("wb")
    follower = subprocess.Popen(["adb", "logcat", "-v", "brief"], stdout=log_file, stderr=subprocess.DEVNULL)
    try:
        if sys.argv[1:] == ["upgrade"]:
            upgrade()
        elif sys.argv[1:] == ["pc"]:
            pc_scenario()
        else:
            scenario()
    finally:
        follower.kill()
        follower.wait()
        log_file.close()
        if not device_alive():
            last_words(log_path)
    failed = [name for name, ok in results if not ok]
    print(f"\n{len(results) - len(failed)} passed, {len(failed)} failed")
    for name in failed:
        print("  failed:", name)
    sys.exit(1 if failed or not results else 0)


if __name__ == "__main__":
    main()
