package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

type envelope struct {
	Success bool            `json:"success"`
	Error   *string         `json:"error"`
	Detail  string          `json:"detail"`
	Data    json.RawMessage `json:"data"`
}

type phone struct {
	t     *testing.T
	base  string
	token string
}

func (p *phone) call(method, path string, body io.Reader, contentType string) (int, envelope) {
	p.t.Helper()
	request, _ := http.NewRequest(method, p.base+path, body)
	if p.token != "" {
		request.Header.Set("Authorization", "Bearer "+p.token)
	}
	if contentType != "" {
		request.Header.Set("Content-Type", contentType)
	}
	resp, err := http.DefaultClient.Do(request)
	if err != nil {
		p.t.Fatalf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	var e envelope
	_ = json.NewDecoder(resp.Body).Decode(&e)
	return resp.StatusCode, e
}

func (p *phone) item(id int) map[string]any {
	p.t.Helper()
	status, e := p.call("GET", fmt.Sprintf("/v1/api/torrents/mylist?id=%d", id), nil, "")
	if status != 200 {
		p.t.Fatalf("mylist: %d %s", status, e.Detail)
	}
	var view map[string]any
	_ = json.Unmarshal(e.Data, &view)
	return view
}

func waitFor(t *testing.T, what string, seconds int, ok func() bool) {
	t.Helper()
	for i := 0; i < seconds*4; i++ {
		if ok() {
			return
		}
		time.Sleep(250 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// A real torrent from start to finish: another client shares a video; the server pairs a phone,
// adds the magnet link, streams part of the video while downloading, finishes it, then deletes it.
func TestWholeJourney(t *testing.T) {
	dir := t.TempDir()
	video := make([]byte, 5<<20)
	_, _ = rand.Read(video)
	show := filepath.Join(dir, "seed", "Test Show S01")
	if err := os.MkdirAll(show, 0o755); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(filepath.Join(show, "Test.Show.S01E01.mkv"), video, 0o644)
	_ = os.WriteFile(filepath.Join(show, "Test.Show.S01E01.en.srt"), []byte("1\n00:00:01,000 --> 00:00:02,000\nHi\n"), 0o644)

	info := metainfo.Info{PieceLength: 256 << 10}
	if err := info.BuildFromFilePath(show); err != nil {
		t.Fatal(err)
	}
	mi := metainfo.MetaInfo{InfoBytes: bencode.MustMarshal(info)}

	seedConfig := torrent.NewDefaultClientConfig()
	seedConfig.DataDir = filepath.Join(dir, "seed")
	seedConfig.DefaultStorage = storage.NewFileOpts(storage.NewFileClientOpts{ClientBaseDir: seedConfig.DataDir})
	seedConfig.Seed = true
	seedConfig.NoDHT = true
	seedConfig.ListenPort = 0
	seedConfig.NoDefaultPortForwarding = true
	seedConfig.DisableIPv6 = true
	seeder, err := torrent.NewClient(seedConfig)
	if err != nil {
		t.Fatal(err)
	}
	defer seeder.Close()
	shared, err := seeder.AddTorrent(&mi)
	if err != nil {
		t.Fatal(err)
	}
	<-shared.GotInfo()
	waitFor(t, "the seeder to know it has the files", 30, func() bool { return shared.BytesCompleted() == shared.Length() })
	magnet := mi.Magnet(nil, &info).String() + "&x.pe=127.0.0.1:" + strconv.Itoa(seeder.LocalPort())

	home := filepath.Join(dir, "home")
	downloads := filepath.Join(dir, "downloads")
	settings, err := loadSettings(home)
	if err != nil {
		t.Fatal(err)
	}
	engine, err := newEngine(home, downloads, true)
	if err != nil {
		t.Fatal(err)
	}
	defer engine.Close()
	web := httptest.NewServer((&Server{settings: settings, engine: engine, quit: make(chan struct{})}).routes())
	defer web.Close()
	p := &phone{t: t, base: web.URL}

	// Not paired yet: nothing but hello and pairing.
	if status, _ := p.call("GET", "/v1/api/torrents/mylist", nil, ""); status != http.StatusForbidden {
		t.Fatalf("an unpaired phone got %d, not 403", status)
	}
	pair := func(code string) (int, envelope) {
		body, _ := json.Marshal(map[string]string{"code": code, "device": "Test phone"})
		return p.call("POST", "/v1/api/pair", bytes.NewReader(body), "application/json")
	}
	if status, _ := pair(settings.Code() + "9"); status != http.StatusForbidden {
		t.Fatalf("a wrong code got %d", status)
	}
	code := settings.Code()
	status, answer := pair(code)
	if status != 200 {
		t.Fatalf("pairing failed: %d %s", status, answer.Detail)
	}
	var paired struct {
		Token string `json:"token"`
	}
	_ = json.Unmarshal(answer.Data, &paired)
	p.token = paired.Token
	if settings.Code() == code {
		t.Fatal("a code must only work once")
	}

	// Add, the way the app does (multipart form, like TorBox).
	var form bytes.Buffer
	writer := multipart.NewWriter(&form)
	_ = writer.WriteField("magnet", magnet)
	_ = writer.WriteField("allow_zip", "false")
	writer.Close()
	status, answer = p.call("POST", "/v1/api/torrents/createtorrent", &form, writer.FormDataContentType())
	if status != 200 {
		t.Fatalf("adding failed: %d %s", status, answer.Detail)
	}
	var added struct {
		ID   int    `json:"torrent_id"`
		Hash string `json:"hash"`
	}
	_ = json.Unmarshal(answer.Data, &added)
	if added.Hash != mi.HashInfoBytes().HexString() {
		t.Fatalf("hash %q, want %q", added.Hash, mi.HashInfoBytes().HexString())
	}

	waitFor(t, "the file list", 30, func() bool { return p.item(added.ID)["streamable"] == true })
	view := p.item(added.ID)
	files := view["files"].([]any)
	if len(files) != 2 {
		t.Fatalf("files: %v", files)
	}
	videoID := -1
	for _, f := range files {
		file := f.(map[string]any)
		if strings.HasSuffix(file["name"].(string), ".mkv") {
			videoID = int(file["id"].(float64))
			if file["name"] != "Test Show S01/Test.Show.S01E01.mkv" || file["short_name"] != "Test.Show.S01E01.mkv" {
				t.Fatalf("names: %v", file)
			}
		}
	}

	// A link, then a seek into the middle of the video, as VLC would.
	status, answer = p.call("GET", fmt.Sprintf("/v1/api/torrents/requestdl?token=%s&torrent_id=%d&file_id=%d", p.token, added.ID, videoID), nil, "")
	var link string
	_ = json.Unmarshal(answer.Data, &link)
	if status != 200 || !strings.HasPrefix(link, web.URL+"/stream/") {
		t.Fatalf("link: %d %q", status, link)
	}
	request, _ := http.NewRequest("GET", link, nil)
	request.Header.Set("Range", "bytes=3000000-3099999")
	resp, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	part, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusPartialContent || !bytes.Equal(part, video[3000000:3100000]) {
		t.Fatalf("range: status %d, %d bytes, right bytes: %v", resp.StatusCode, len(part), bytes.Equal(part, video[3000000:3100000]))
	}
	if resp.Header.Get("Content-Type") != "video/x-matroska" {
		t.Fatalf("content type %q", resp.Header.Get("Content-Type"))
	}
	stranger, _ := http.Get(strings.Split(link, "?")[0] + "?token=wrong")
	if stranger.StatusCode != http.StatusForbidden {
		t.Fatalf("a wrong token streamed: %d", stranger.StatusCode)
	}
	stranger.Body.Close()

	waitFor(t, "the whole download", 60, func() bool { return p.item(added.ID)["download_finished"] == true })
	onDisk := filepath.Join(downloads, "Test Show S01", "Test.Show.S01E01.mkv")
	if saved, err := os.ReadFile(onDisk); err != nil || !bytes.Equal(saved, video) {
		t.Fatalf("the finished file isn't right on disk: %v", err)
	}
	status, answer = p.call("GET", "/v1/api/torrents/checkcached?hash="+added.Hash+"&format=list", nil, "")
	if status != 200 || !strings.Contains(string(answer.Data), added.Hash) {
		t.Fatalf("checkcached: %d %s", status, answer.Data)
	}

	// Adding it again finds the one that's there.
	var again bytes.Buffer
	writer = multipart.NewWriter(&again)
	_ = writer.WriteField("magnet", magnet)
	writer.Close()
	_, answer = p.call("POST", "/v1/api/torrents/createtorrent", &again, writer.FormDataContentType())
	if !strings.Contains(string(answer.Data), fmt.Sprintf(`"torrent_id":%d`, added.ID)) {
		t.Fatalf("adding twice: %s", answer.Data)
	}

	// Delete: gone from the library and from the disk.
	body, _ := json.Marshal(map[string]any{"torrent_id": added.ID, "operation": "delete"})
	if status, answer = p.call("POST", "/v1/api/torrents/controltorrent", bytes.NewReader(body), "application/json"); status != 200 {
		t.Fatalf("delete: %d %s", status, answer.Detail)
	}
	if _, err := os.Stat(onDisk); !os.IsNotExist(err) {
		t.Fatalf("the file is still on disk: %v", err)
	}
	if _, err := os.Stat(filepath.Join(downloads, "Test Show S01")); !os.IsNotExist(err) {
		t.Fatalf("the empty folder is still there: %v", err)
	}
	_, answer = p.call("GET", "/v1/api/torrents/mylist", nil, "")
	if strings.TrimSpace(string(answer.Data)) != "[]" {
		t.Fatalf("library after delete: %s", answer.Data)
	}
}

func TestPairingLocksAfterWrongCodes(t *testing.T) {
	s, err := loadSettings(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	first := s.Code()
	for i := 0; i < 4; i++ {
		if _, err := s.Pair("x", "p"); err == nil || err == errLocked {
			t.Fatalf("try %d: %v", i, err)
		}
	}
	if _, err := s.Pair("x", "p"); err != errLocked {
		t.Fatalf("fifth wrong code: %v", err)
	}
	if _, err := s.Pair(s.Code(), "p"); err != errLocked {
		t.Fatal("even the right code must wait while locked")
	}
	if s.Code() == first {
		t.Fatal("locking must change the code")
	}
}

func TestOnlyThisPCSeesTheStatusPage(t *testing.T) {
	home := t.TempDir()
	settings, _ := loadSettings(home)
	server := &Server{settings: settings, quit: make(chan struct{})}
	routes := server.routes()

	check := func(method, host string, header bool, want int) {
		t.Helper()
		request := httptest.NewRequest(method, "http://"+host+"/local/forget", strings.NewReader(`{"index":5}`))
		request.RemoteAddr = "127.0.0.1:5555"
		if header {
			request.Header.Set("X-Seed-Stream", "1")
		}
		recorder := httptest.NewRecorder()
		routes.ServeHTTP(recorder, request)
		if recorder.Code != want {
			t.Fatalf("%s from host %s (header %v): %d, want %d", method, host, header, recorder.Code, want)
		}
	}
	check("POST", "localhost:8710", true, 200)
	check("POST", "localhost:8710", false, 403)      // another web site can't add the header
	check("POST", "evil.example:8710", true, 403)    // nor use its own name pointed at this PC
	request := httptest.NewRequest("GET", "http://192.168.1.5:8710/", nil)
	request.RemoteAddr = "192.168.1.9:4444" // a phone on the Wi-Fi
	recorder := httptest.NewRecorder()
	routes.ServeHTTP(recorder, request)
	if recorder.Code != 403 {
		t.Fatalf("the network saw the status page: %d", recorder.Code)
	}
}

func TestNothingOutsideTheDownloadFolder(t *testing.T) {
	e := &Engine{dir: filepath.Join(t.TempDir(), "downloads")}
	for _, bad := range []string{"../escape.mkv", "a/../../escape", "..", ""} {
		if _, ok := e.inside(bad); ok {
			t.Fatalf("%q was allowed", bad)
		}
	}
	if _, ok := e.inside("Show/S01E01.mkv"); !ok {
		t.Fatal("a normal path was refused")
	}
}

func TestIcon(t *testing.T) {
	icon := trayIcon()
	if len(icon) < 100 || icon[2] != 1 || !bytes.Equal(icon[22:26], []byte{0x89, 'P', 'N', 'G'}) {
		t.Fatalf("not an icon with a PNG inside: % x", icon[:26])
	}
}
