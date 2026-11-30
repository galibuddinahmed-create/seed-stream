package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// One torrent in the library.
type Item struct {
	ID     int       `json:"id"`
	Hash   string    `json:"hash"`
	Added  time.Time `json:"added"`
	Magnet string    `json:"magnet,omitempty"`

	t          *torrent.Torrent
	lastBytes  int64
	lastAt     time.Time
	speed      int64
	stillSince time.Time
}

type savedState struct {
	NextID int              `json:"next_id"`
	Items  map[string]*Item `json:"items"`
}

// Engine is the torrent client and the list of what's in the library.
type Engine struct {
	mu      sync.Mutex
	cl      *torrent.Client
	home    string
	dir     string
	state   savedState
	streams int
	testing bool
}

// newEngine starts the torrent client. forTests keeps it off the internet (no DHT, trackers or port forwarding).
func newEngine(home, downloadDir string, forTests bool) (*Engine, error) {
	if err := os.MkdirAll(downloadDir, 0o755); err != nil {
		return nil, fmt.Errorf("can't use the download folder %s: %w", downloadDir, err)
	}
	if err := os.MkdirAll(filepath.Join(home, "torrents"), 0o755); err != nil {
		return nil, err
	}
	e := &Engine{home: home, dir: downloadDir, state: savedState{NextID: 1, Items: map[string]*Item{}}, testing: forTests}
	if data, err := os.ReadFile(e.statePath()); err == nil {
		if err := json.Unmarshal(data, &e.state); err != nil {
			log.Printf("library.json is damaged, starting empty: %v", err)
			e.state = savedState{NextID: 1, Items: map[string]*Item{}}
		}
	}

	cfg := torrent.NewDefaultClientConfig()
	cfg.DataDir = downloadDir
	// Unfinished files are called ".part"; finished ones are known complete from their names after a restart.
	cfg.DefaultStorage = storage.NewFileOpts(storage.NewFileClientOpts{ClientBaseDir: downloadDir})
	cfg.Seed = false // stop sharing once it's downloaded: your upload is for streaming to your phone
	cfg.EstablishedConnsPerTorrent = 80
	cfg.HalfOpenConnsPerTorrent = 40
	if forTests {
		cfg.NoDHT = true
		cfg.ListenPort = 0
		cfg.NoDefaultPortForwarding = true
		cfg.DisableIPv6 = true
	}
	cl, err := torrent.NewClient(cfg)
	if err != nil {
		// Another program may already have the usual torrent port.
		cfg.ListenPort = 0
		cl, err = torrent.NewClient(cfg)
		if err != nil {
			return nil, fmt.Errorf("can't start the torrent engine: %w", err)
		}
	}
	e.cl = cl

	for hash, item := range e.state.Items {
		item.Hash = hash
		if err := e.restore(item); err != nil {
			log.Printf("couldn't reopen %s: %v", hash, err)
		}
	}
	go e.measure()
	return e, nil
}

func (e *Engine) statePath() string { return filepath.Join(e.home, "library.json") }

func (e *Engine) torrentFile(hash string) string {
	return filepath.Join(e.home, "torrents", hash+".torrent")
}

func (e *Engine) saveLocked() {
	data, _ := json.MarshalIndent(e.state, "", "  ")
	temp := e.statePath() + ".tmp"
	if err := os.WriteFile(temp, data, 0o600); err == nil {
		_ = os.Rename(temp, e.statePath())
	}
}

func (e *Engine) restore(item *Item) error {
	var t *torrent.Torrent
	var err error
	if mi, loadErr := metainfo.LoadFromFile(e.torrentFile(item.Hash)); loadErr == nil {
		t, err = e.cl.AddTorrent(mi)
	} else if item.Magnet != "" {
		t, err = e.addMagnetLocked(item.Magnet)
	} else {
		return fmt.Errorf("nothing to reopen it from")
	}
	if err != nil {
		return err
	}
	item.t = t
	go e.whenInfo(item)
	return nil
}

func (e *Engine) addMagnetLocked(uri string) (*torrent.Torrent, error) {
	spec, err := torrent.TorrentSpecFromMagnetUri(uri)
	if err != nil {
		return nil, err
	}
	e.addTrackers(spec)
	t, _, err := e.cl.AddTorrentSpec(spec)
	return t, err
}

func (e *Engine) addTrackers(spec *torrent.TorrentSpec) {
	if !e.testing {
		spec.Trackers = append(spec.Trackers, publicTrackers())
	}
}

// Once the file list is known: keep a copy of it, and download everything.
func (e *Engine) whenInfo(item *Item) {
	select {
	case <-item.t.GotInfo():
	case <-item.t.Closed():
		return
	}
	mi := item.t.Metainfo()
	var buf bytes.Buffer
	if err := mi.Write(&buf); err == nil {
		_ = os.WriteFile(e.torrentFile(item.Hash), buf.Bytes(), 0o600)
	}
	item.t.DownloadAll()
}

var errNotTorrent = errors.New("that isn't a magnet link or a .torrent file")

// Add puts a magnet link or .torrent file in the library. It returns the existing item when it's
// already there.
func (e *Engine) Add(magnet string, file []byte) (*Item, bool, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	var spec *torrent.TorrentSpec
	var err error
	switch {
	case magnet != "":
		spec, err = torrent.TorrentSpecFromMagnetUri(magnet)
	case len(file) > 0:
		var mi *metainfo.MetaInfo
		if mi, err = metainfo.Load(bytes.NewReader(file)); err == nil {
			spec, err = torrent.TorrentSpecFromMetaInfoErr(mi)
		}
	default:
		err = errNotTorrent
	}
	if err != nil || spec == nil {
		return nil, false, errNotTorrent
	}
	hash := spec.InfoHash.HexString()
	if existing, ok := e.state.Items[hash]; ok && existing.t != nil {
		return existing, true, nil
	}
	e.addTrackers(spec)
	t, _, err := e.cl.AddTorrentSpec(spec)
	if err != nil {
		return nil, false, err
	}
	item := &Item{ID: e.state.NextID, Hash: hash, Added: time.Now().UTC(), Magnet: magnet, t: t}
	e.state.NextID++
	e.state.Items[hash] = item
	if len(file) > 0 {
		_ = os.WriteFile(e.torrentFile(hash), file, 0o600)
	}
	e.saveLocked()
	go e.whenInfo(item)
	return item, false, nil
}

func (e *Engine) Find(id int) *Item {
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, item := range e.state.Items {
		if item.ID == id && item.t != nil {
			return item
		}
	}
	return nil
}

func (e *Engine) FindHash(hash string) *Item {
	e.mu.Lock()
	defer e.mu.Unlock()
	item := e.state.Items[strings.ToLower(hash)]
	if item == nil || item.t == nil {
		return nil
	}
	return item
}

func (e *Engine) Items() []*Item {
	e.mu.Lock()
	defer e.mu.Unlock()
	list := make([]*Item, 0, len(e.state.Items))
	for _, item := range e.state.Items {
		if item.t != nil {
			list = append(list, item)
		}
	}
	sort.Slice(list, func(a, b int) bool { return list[a].ID > list[b].ID })
	return list
}

// Delete removes a torrent from the library and its files from this PC's disk.
func (e *Engine) Delete(id int) error {
	e.mu.Lock()
	var item *Item
	for _, it := range e.state.Items {
		if it.ID == id {
			item = it
		}
	}
	if item == nil {
		e.mu.Unlock()
		return fmt.Errorf("not in the library")
	}
	delete(e.state.Items, item.Hash)
	e.saveLocked()
	e.mu.Unlock()

	var files []string
	if item.t != nil {
		if item.t.Info() != nil {
			for _, f := range item.t.Files() {
				files = append(files, f.Path())
			}
		}
		item.t.Drop() // closes the files, so Windows lets them be deleted
	}
	_ = os.Remove(e.torrentFile(item.Hash))
	for _, name := range files {
		full, ok := e.inside(name)
		if !ok {
			continue
		}
		for _, candidate := range []string{full, full + ".part"} {
			if err := os.Remove(candidate); err != nil && !os.IsNotExist(err) {
				log.Printf("couldn't delete %s: %v", candidate, err)
			}
		}
		e.removeEmptyFolders(filepath.Dir(full))
	}
	return nil
}

// inside turns a path from a torrent into one in the download folder, refusing anything outside it.
func (e *Engine) inside(name string) (string, bool) {
	full := filepath.Join(e.dir, filepath.FromSlash(name))
	rel, err := filepath.Rel(e.dir, full)
	if err != nil || rel == "." || strings.HasPrefix(rel, "..") || filepath.IsAbs(rel) {
		return "", false
	}
	return full, true
}

func (e *Engine) removeEmptyFolders(dir string) {
	for {
		rel, err := filepath.Rel(e.dir, dir)
		if err != nil || rel == "." || strings.HasPrefix(rel, "..") {
			return
		}
		if os.Remove(dir) != nil { // fails when it isn't empty
			return
		}
		dir = filepath.Dir(dir)
	}
}

// Speeds, measured every 2 seconds.
func (e *Engine) measure() {
	for range time.Tick(2 * time.Second) {
		e.mu.Lock()
		now := time.Now()
		for _, item := range e.state.Items {
			if item.t == nil || item.t.Info() == nil {
				continue
			}
			done := item.t.BytesCompleted()
			if !item.lastAt.IsZero() {
				seconds := now.Sub(item.lastAt).Seconds()
				if seconds > 0 {
					item.speed = int64(float64(done-item.lastBytes) / seconds)
				}
			}
			if done != item.lastBytes || item.stillSince.IsZero() {
				item.stillSince = now
			}
			item.lastBytes = done
			item.lastAt = now
		}
		e.mu.Unlock()
	}
}

// Busy says whether something is downloading or streaming, so the PC should stay awake.
func (e *Engine) Busy() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.streams > 0 {
		return true
	}
	for _, item := range e.state.Items {
		if item.t == nil {
			continue
		}
		if item.t.Info() == nil || item.t.BytesCompleted() < item.t.Length() {
			return true
		}
	}
	return false
}

func (e *Engine) streamStarted() {
	e.mu.Lock()
	e.streams++
	e.mu.Unlock()
}

func (e *Engine) streamEnded() {
	e.mu.Lock()
	e.streams--
	e.mu.Unlock()
}

// View describes an item the way TorBox's API does, so the phone app can read both the same way.
func (e *Engine) View(item *Item) map[string]any {
	e.mu.Lock()
	speed, stillSince := item.speed, item.stillSince
	e.mu.Unlock()

	t := item.t
	info := t.Info()
	stats := t.Stats()
	files := []map[string]any{}
	var size, done int64
	complete := false
	if info != nil {
		for i, f := range t.Files() {
			files = append(files, map[string]any{
				"id": i, "name": f.Path(), "short_name": path.Base(f.Path()), "size": f.Length(),
			})
		}
		size = t.Length()
		done = t.BytesCompleted()
		complete = done >= size
	}
	progress := 0.0
	if size > 0 {
		progress = float64(done) / float64(size)
	}
	state := "downloading"
	switch {
	case info == nil:
		state = "metaDL"
	case complete:
		state = "cached"
	case stats.ActivePeers == 0 && time.Since(stillSince) > 2*time.Minute:
		state = "stalled (no seeds)"
	}
	if complete {
		speed = 0
	}
	eta := int64(0)
	if speed > 0 && size > done {
		eta = (size - done) / speed
	}
	return map[string]any{
		"id":                item.ID,
		"hash":              item.Hash,
		"name":              t.Name(),
		"size":              size,
		"created_at":        item.Added.UTC().Format(time.RFC3339),
		"download_state":    state,
		"progress":          progress,
		"download_speed":    speed,
		"eta":               eta,
		"seeds":             stats.ConnectedSeeders,
		"peers":             stats.ActivePeers,
		"download_finished": complete,
		"download_present":  complete,
		"active":            !complete,
		"streamable":        info != nil, // plays while it downloads
		"airlocked":         false,
		"expires_at":        nil,
		"files":             files,
	}
}

var mediaTypes = map[string]string{
	".mkv": "video/x-matroska", ".mp4": "video/mp4", ".m4v": "video/mp4", ".avi": "video/x-msvideo",
	".webm": "video/webm", ".mov": "video/quicktime", ".ts": "video/mp2t", ".srt": "application/x-subrip",
	".vtt": "text/vtt", ".ass": "text/x-ssa", ".ssa": "text/x-ssa",
}

// Stream sends one file to the player, while it downloads if need be. Seeking works (HTTP ranges).
func (e *Engine) Stream(w http.ResponseWriter, r *http.Request, item *Item, fileID int) {
	if item.t.Info() == nil {
		http.Error(w, "the file list isn't known yet", http.StatusServiceUnavailable)
		return
	}
	files := item.t.Files()
	if fileID < 0 || fileID >= len(files) {
		http.NotFound(w, r)
		return
	}
	f := files[fileID]
	e.streamStarted()
	defer e.streamEnded()

	reader := f.NewReader()
	defer reader.Close()
	reader.SetContext(r.Context()) // a player that hangs up mustn't leave a read waiting forever
	reader.SetResponsive()
	reader.SetReadahead(16 << 20)
	if kind, ok := mediaTypes[strings.ToLower(path.Ext(f.Path()))]; ok {
		w.Header().Set("Content-Type", kind)
	} else {
		w.Header().Set("Content-Type", "application/octet-stream")
	}
	http.ServeContent(w, r, path.Base(f.Path()), item.Added, readSeeker{reader})
}

type readSeeker struct{ r torrent.Reader }

func (s readSeeker) Read(b []byte) (int, error)             { return s.r.Read(b) }
func (s readSeeker) Seek(off int64, whence int) (int64, error) { return s.r.Seek(off, whence) }

var _ io.ReadSeeker = readSeeker{}

func (e *Engine) Close() {
	e.mu.Lock()
	e.saveLocked()
	e.mu.Unlock()
	e.cl.Close()
}
