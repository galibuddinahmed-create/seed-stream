package main

// The status page this PC's browser shows at http://localhost:8710/ (only this PC can open it).
const statusPage = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Seed Stream Server</title>
<style>
  :root { --bg: #0a0d14; --card: #171b24; --text: #f2f3f5; --dim: #9aa3b2; --accent: #4c8dff; --good: #3fbf7f; --bad: #ff6b6b; }
  * { box-sizing: border-box; }
  body { margin: 0; background: var(--bg); color: var(--text); font: 15px/1.5 "Segoe UI", system-ui, sans-serif; }
  main { max-width: 760px; margin: 0 auto; padding: 28px 18px 60px; }
  h1 { margin: 0 0 4px; font-size: 26px; color: var(--accent); }
  h2 { margin: 28px 0 10px; font-size: 17px; }
  .dim { color: var(--dim); }
  .card { background: var(--card); border-radius: 12px; padding: 16px 18px; margin-top: 10px; }
  .code { font-size: 44px; letter-spacing: 10px; font-weight: 700; font-variant-numeric: tabular-nums; }
  .row { display: flex; gap: 12px; align-items: center; justify-content: space-between; }
  .bar { height: 5px; background: #2b3140; border-radius: 3px; overflow: hidden; margin-top: 8px; }
  .bar > div { height: 100%; background: var(--accent); }
  button { background: #242a36; color: var(--text); border: 0; border-radius: 8px; padding: 8px 14px; font: inherit; cursor: pointer; }
  button:hover { background: #303746; }
  input[type=text] { width: 100%; background: #0f131b; color: var(--text); border: 1px solid #2b3140; border-radius: 8px; padding: 8px 10px; font: inherit; }
  label { display: flex; gap: 10px; align-items: center; }
  .note { margin-top: 6px; font-size: 13px; }
  #message { color: var(--good); }
</style>
</head>
<body>
<main>
  <h1>Seed Stream Server</h1>
  <div class="dim" id="summary">Loading…</div>

  <h2>Pair a phone</h2>
  <div class="card">
    <div class="dim">In Seed Stream on your phone: Settings → Where your library lives → <b>My PC</b> → Find my PC, then type this code.</div>
    <div class="code" id="code">······</div>
    <div class="dim note">The code works once and changes after each phone is paired. Phones on your Wi-Fi can find this PC at: <span id="addresses"></span></div>
  </div>

  <h2>Paired phones</h2>
  <div id="devices"></div>

  <h2>Library on this PC</h2>
  <div id="items"></div>

  <h2>Settings</h2>
  <div class="card">
    <label><input type="checkbox" id="awake"> Keep this PC awake all the time</label>
    <div class="dim note">Off: it's kept awake only while something downloads or streams, then sleeps as usual.
      Either way, a phone can only reach this PC while it's on and awake, and closing a laptop's lid puts it to sleep.</div>
  </div>
  <div class="card">
    <div>Download folder</div>
    <div class="row" style="margin-top:8px"><input type="text" id="folder"><button id="saveFolder">Save</button></div>
    <div class="dim note">It can only be changed while the library is empty. Free space: <span id="free"></span></div>
  </div>
  <p id="message"></p>
  <p class="dim note">To stop the server, use Quit in the blue play icon's menu by the clock. It starts again when you sign in.</p>
</main>
<script>
const $ = (id) => document.getElementById(id);
function size(bytes) {
  if (bytes < 0) return "unknown";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  while (bytes >= 1000 && i < units.length - 1) { bytes /= 1000; i++; }
  return bytes.toFixed(i >= 3 ? 1 : 0) + " " + units[i];
}
function text(tag, value, cls) { const e = document.createElement(tag); e.textContent = value; if (cls) e.className = cls; return e; }
async function post(path, body) {
  const r = await fetch(path, { method: "POST", headers: { "X-Seed-Stream": "1", "Content-Type": "application/json" }, body: JSON.stringify(body) });
  $("message").textContent = await r.text();
  refresh();
}
async function refresh() {
  let s;
  try { s = await (await fetch("/local/status")).json(); } catch (e) { $("summary").textContent = "Not running."; return; }
  $("summary").textContent = s.name + " · version " + s.version + (s.awake ? " · keeping this PC awake" : "");
  $("code").textContent = s.code;
  $("addresses").textContent = s.addresses.join(", ") || "no network";
  $("free").textContent = size(s.free_bytes);
  if (document.activeElement !== $("folder")) $("folder").value = s.download_dir;
  $("awake").checked = s.always_awake;

  const devices = $("devices"); devices.replaceChildren();
  if (s.devices.length === 0) devices.append(text("div", "No phones yet.", "dim"));
  s.devices.forEach((d, i) => {
    const card = text("div", "", "card row");
    const left = text("div", d.name);
    left.append(text("div", "Paired " + new Date(d.added).toLocaleDateString() + " · last seen " + new Date(d.last_seen).toLocaleString(), "dim note"));
    const forget = text("button", "Forget");
    forget.onclick = () => { if (confirm("Forget " + d.name + "? It won't reach this PC until it's paired again.")) post("/local/forget", { index: i }); };
    card.append(left, forget);
    devices.append(card);
  });

  const items = $("items"); items.replaceChildren();
  if (s.items.length === 0) items.append(text("div", "Nothing yet: add a magnet link with + in the phone app.", "dim"));
  s.items.forEach((it) => {
    const card = text("div", "", "card");
    const done = Math.round((it.progress || 0) * 100);
    const state = it.state === "cached" ? "On this PC" : it.state === "metaDL" ? "Finding the file list…" :
      it.state.startsWith("stalled") ? "Nobody is sharing it right now" : done + "% · " + size(it.speed) + "/s · " + it.peers + " peers";
    card.append(text("div", it.name || "New torrent"), text("div", size(it.size) + " · " + state, "dim note"));
    if (it.state !== "cached") { const bar = text("div", "", "bar"); const fill = document.createElement("div"); fill.style.width = done + "%"; bar.append(fill); card.append(bar); }
    items.append(card);
  });
}
$("awake").onchange = () => post("/local/settings", { always_awake: $("awake").checked });
$("saveFolder").onclick = () => post("/local/settings", { download_dir: $("folder").value });
refresh();
setInterval(refresh, 3000);
</script>
</body>
</html>
`
