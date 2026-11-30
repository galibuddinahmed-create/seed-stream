package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Server answers the phone app. Its API copies the parts of TorBox's that the app uses
// (https://api-docs.torbox.app), so the app reads this PC and TorBox the same way.
type Server struct {
	settings *Settings
	engine   *Engine
	quit     chan struct{}
}

func (s *Server) routes() http.Handler {
	mux := http.NewServeMux()
	// For the phone, without a token
	mux.HandleFunc("GET /v1/api/hello", s.hello)
	mux.HandleFunc("POST /v1/api/pair", s.pair)
	// For the phone, with its token
	mux.HandleFunc("GET /v1/api/user/me", s.auth(s.me))
	mux.HandleFunc("GET /v1/api/torrents/mylist", s.auth(s.mylist))
	mux.HandleFunc("POST /v1/api/torrents/createtorrent", s.auth(s.create))
	mux.HandleFunc("GET /v1/api/torrents/checkcached", s.auth(s.checkCached))
	mux.HandleFunc("GET /v1/api/torrents/requestdl", s.auth(s.requestLink))
	mux.HandleFunc("PUT /v1/api/torrents/edittorrent", s.auth(s.edit))
	mux.HandleFunc("POST /v1/api/torrents/controltorrent", s.auth(s.control))
	mux.HandleFunc("GET /stream/{id}/{file}/{name}", s.auth(s.stream))
	// For whoever sits at this PC
	mux.HandleFunc("GET /{$}", s.local(s.page))
	mux.HandleFunc("GET /local/status", s.local(s.status))
	mux.HandleFunc("POST /local/settings", s.local(s.changeSettings))
	mux.HandleFunc("POST /local/forget", s.local(s.forget))
	mux.HandleFunc("POST /local/quit", s.local(s.stop))
	return mux
}

// ---------------------------------------------------------------- answers in TorBox's shape

func reply(w http.ResponseWriter, status int, success bool, code, detail string, data any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	var errorCode any
	if code != "" {
		errorCode = code
	}
	_ = json.NewEncoder(w).Encode(map[string]any{"success": success, "error": errorCode, "detail": detail, "data": data})
}

func ok(w http.ResponseWriter, detail string, data any) { reply(w, 200, true, "", detail, data) }

func fail(w http.ResponseWriter, status int, code, detail string) {
	reply(w, status, false, code, detail, nil)
}

func (s *Server) auth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token := r.URL.Query().Get("token")
		if header := r.Header.Get("Authorization"); strings.HasPrefix(header, "Bearer ") {
			token = strings.TrimPrefix(header, "Bearer ")
		}
		if !s.settings.Allowed(token) {
			fail(w, http.StatusForbidden, "BAD_TOKEN", "This phone isn't paired with this PC any more. Pair it again in Seed Stream's Settings.")
			return
		}
		next(w, r)
	}
}

// ---------------------------------------------------------------- the phone

func (s *Server) hello(w http.ResponseWriter, r *http.Request) {
	c := s.settings.Get()
	ok(w, "Seed Stream Server", map[string]any{"app": appID, "version": version, "id": c.ID, "name": c.Name})
}

func (s *Server) pair(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Code   string `json:"code"`
		Device string `json:"device"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		fail(w, http.StatusBadRequest, "INVALID_OPTION", "Send the code as JSON.")
		return
	}
	token, err := s.settings.Pair(strings.TrimSpace(body.Code), strings.TrimSpace(body.Device))
	switch {
	case errors.Is(err, errLocked):
		fail(w, http.StatusTooManyRequests, "LOCKED", "Too many wrong codes. Wait 5 minutes, then use the new code shown on your PC.")
	case err != nil:
		fail(w, http.StatusForbidden, "BAD_CODE", "That code isn't right. Check the code shown on your PC.")
	default:
		c := s.settings.Get()
		log.Printf("paired a new phone: %s", body.Device)
		ok(w, "Paired", map[string]any{"token": token, "id": c.ID, "name": c.Name})
	}
}

func (s *Server) me(w http.ResponseWriter, r *http.Request) {
	c := s.settings.Get()
	ok(w, "", map[string]any{"plan": -1, "name": c.Name, "id": c.ID, "free_bytes": freeBytes(c.DownloadDir)})
}

func (s *Server) mylist(w http.ResponseWriter, r *http.Request) {
	if raw := r.URL.Query().Get("id"); raw != "" {
		id, _ := strconv.Atoi(raw)
		item := s.engine.Find(id)
		if item == nil {
			fail(w, http.StatusNotFound, "ITEM_NOT_FOUND", "That isn't in the library on your PC.")
			return
		}
		ok(w, "", s.engine.View(item))
		return
	}
	list := []map[string]any{}
	for _, item := range s.engine.Items() {
		list = append(list, s.engine.View(item))
	}
	ok(w, "", list)
}

func complete(view map[string]any) bool {
	done, _ := view["download_finished"].(bool)
	return done
}

func (s *Server) create(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseMultipartForm(25 << 20); err != nil {
		fail(w, http.StatusBadRequest, "MISSING_REQUIRED_OPTION", "Send a magnet link or a .torrent file.")
		return
	}
	magnet := strings.TrimSpace(r.FormValue("magnet"))
	var file []byte
	if part, _, err := r.FormFile("file"); err == nil {
		file, _ = io.ReadAll(io.LimitReader(part, 20<<20))
		part.Close()
	}
	if magnet != "" && len(file) > 0 {
		fail(w, http.StatusBadRequest, "TOO_MANY_OPTIONS", "Send a magnet link or a .torrent file, not both.")
		return
	}
	if r.FormValue("add_only_if_cached") == "true" {
		// "Only if it's ready straight away": only when this PC already has the whole thing.
		item := s.findSource(magnet, file)
		if item == nil || !complete(s.engine.View(item)) {
			fail(w, http.StatusBadRequest, "DOWNLOAD_NOT_CACHED", "Your PC doesn't have this one yet.")
			return
		}
		ok(w, "Already on your PC", map[string]any{"torrent_id": item.ID, "hash": item.Hash, "auth_id": "pc"})
		return
	}
	item, existed, err := s.engine.Add(magnet, file)
	if err != nil {
		fail(w, http.StatusBadRequest, "BOZO_TORRENT", "That magnet link or .torrent file doesn't work: "+err.Error())
		return
	}
	detail := "Saved on your PC"
	if existed {
		detail = "Already on your PC"
	} else {
		log.Printf("added %s", item.Hash)
	}
	ok(w, detail, map[string]any{"torrent_id": item.ID, "hash": item.Hash, "auth_id": "pc"})
}

func (s *Server) findSource(magnet string, file []byte) *Item {
	if magnet != "" {
		if u, err := url.Parse(magnet); err == nil {
			for _, xt := range u.Query()["xt"] {
				if hash, found := strings.CutPrefix(strings.ToLower(xt), "urn:btih:"); found {
					return s.engine.FindHash(hash)
				}
			}
		}
	}
	return nil
}

func (s *Server) checkCached(w http.ResponseWriter, r *http.Request) {
	found := []map[string]any{}
	for _, raw := range r.URL.Query()["hash"] {
		for _, hash := range strings.Split(raw, ",") {
			item := s.engine.FindHash(strings.TrimSpace(hash))
			if item == nil {
				continue
			}
			view := s.engine.View(item)
			if complete(view) {
				found = append(found, map[string]any{"hash": item.Hash, "name": view["name"], "size": view["size"]})
			}
		}
	}
	if len(found) == 0 {
		ok(w, "Not on your PC", nil)
		return
	}
	ok(w, "On your PC", found)
}

// A link the player can open. It works from wherever the phone reached this PC (home Wi-Fi or Tailscale).
func (s *Server) requestLink(w http.ResponseWriter, r *http.Request) {
	query := r.URL.Query()
	id, _ := strconv.Atoi(query.Get("torrent_id"))
	fileID, _ := strconv.Atoi(query.Get("file_id"))
	item := s.engine.Find(id)
	if item == nil {
		fail(w, http.StatusNotFound, "ITEM_NOT_FOUND", "That isn't in the library on your PC.")
		return
	}
	if item.t.Info() == nil {
		fail(w, http.StatusConflict, "NOT_CACHED", "Your PC is still finding this torrent's file list.")
		return
	}
	files := item.t.Files()
	if fileID < 0 || fileID >= len(files) {
		fail(w, http.StatusNotFound, "ITEM_NOT_FOUND", "No such file in that torrent.")
		return
	}
	name := files[fileID].Path()
	if slash := strings.LastIndex(name, "/"); slash >= 0 {
		name = name[slash+1:]
	}
	link := fmt.Sprintf("http://%s/stream/%d/%d/%s?token=%s",
		r.Host, item.ID, fileID, url.PathEscape(name), url.QueryEscape(query.Get("token")))
	if query.Get("redirect") == "true" {
		http.Redirect(w, r, link, http.StatusTemporaryRedirect)
		return
	}
	ok(w, "", link)
}

// AirLock is TorBox's permanent storage: everything on this PC already is.
func (s *Server) edit(w http.ResponseWriter, r *http.Request) {
	ok(w, "Kept on your PC", nil)
}

func (s *Server) control(w http.ResponseWriter, r *http.Request) {
	var body struct {
		TorrentID int    `json:"torrent_id"`
		Operation string `json:"operation"`
		All       bool   `json:"all"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		fail(w, http.StatusBadRequest, "INVALID_OPTION", "Send the change as JSON.")
		return
	}
	if body.All || body.Operation != "delete" {
		fail(w, http.StatusBadRequest, "INVALID_OPTION", "Only deleting one torrent at a time is possible.")
		return
	}
	if err := s.engine.Delete(body.TorrentID); err != nil {
		fail(w, http.StatusNotFound, "ITEM_NOT_FOUND", "That isn't in the library on your PC.")
		return
	}
	log.Printf("deleted torrent %d from the phone", body.TorrentID)
	ok(w, "Deleted from your PC", nil)
}

func (s *Server) stream(w http.ResponseWriter, r *http.Request) {
	id, _ := strconv.Atoi(r.PathValue("id"))
	fileID, err := strconv.Atoi(r.PathValue("file"))
	item := s.engine.Find(id)
	if item == nil || err != nil {
		http.NotFound(w, r)
		return
	}
	s.engine.Stream(w, r, item, fileID)
}

// ---------------------------------------------------------------- this PC

// local only lets in this PC's own browser: not the network, and not other web sites (which can't
// send the extra header, or use another host name to get round that).
func (s *Server) local(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		ip := net.ParseIP(host)
		name := r.Host
		if h, _, err := net.SplitHostPort(r.Host); err == nil {
			name = h
		}
		if err != nil || ip == nil || !ip.IsLoopback() || (name != "localhost" && name != "127.0.0.1") {
			http.Error(w, "Only on this PC", http.StatusForbidden)
			return
		}
		if r.Method != http.MethodGet && r.Header.Get("X-Seed-Stream") != "1" {
			http.Error(w, "Missing header", http.StatusForbidden)
			return
		}
		next(w, r)
	}
}

func (s *Server) page(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy", "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'")
	_, _ = io.WriteString(w, statusPage)
}

func (s *Server) status(w http.ResponseWriter, r *http.Request) {
	c := s.settings.Get()
	devices := []map[string]any{}
	for _, d := range c.Devices {
		devices = append(devices, map[string]any{"name": d.Name, "added": d.Added, "last_seen": d.LastSeen})
	}
	items := []map[string]any{}
	for _, item := range s.engine.Items() {
		v := s.engine.View(item)
		items = append(items, map[string]any{
			"name": v["name"], "size": v["size"], "progress": v["progress"], "speed": v["download_speed"],
			"state": v["download_state"], "peers": v["peers"],
		})
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"name": c.Name, "version": version, "code": s.settings.Code(), "port": c.Port,
		"download_dir": c.DownloadDir, "free_bytes": freeBytes(c.DownloadDir), "always_awake": c.AlwaysAwake,
		"awake": keptAwake.Load(), "devices": devices, "addresses": addresses(c.Port), "items": items,
	})
}

func (s *Server) changeSettings(w http.ResponseWriter, r *http.Request) {
	var body struct {
		AlwaysAwake *bool   `json:"always_awake"`
		DownloadDir *string `json:"download_dir"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	message := "Saved."
	if body.DownloadDir != nil {
		dir := strings.TrimSpace(*body.DownloadDir)
		switch {
		case len(s.engine.Items()) > 0:
			http.Error(w, "The download folder can only be changed while the library is empty.", http.StatusConflict)
			return
		case dir == "" || !isAbs(dir):
			http.Error(w, "Type the folder's full path, for example D:\\Videos.", http.StatusBadRequest)
			return
		}
		if err := mkdirAll(dir); err != nil {
			http.Error(w, "Can't use that folder: "+err.Error(), http.StatusBadRequest)
			return
		}
		_ = s.settings.Update(func(c *Config) { c.DownloadDir = dir })
		message = "Saved. Quit and start Seed Stream Server again to use the new folder."
	}
	if body.AlwaysAwake != nil {
		_ = s.settings.Update(func(c *Config) { c.AlwaysAwake = *body.AlwaysAwake })
	}
	_, _ = io.WriteString(w, message)
}

func (s *Server) forget(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Index int `json:"index"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	_ = s.settings.Forget(body.Index)
	_, _ = io.WriteString(w, "Forgotten: that phone can't reach this PC any more.")
}

func (s *Server) stop(w http.ResponseWriter, r *http.Request) {
	_, _ = io.WriteString(w, "Stopping.")
	go func() {
		time.Sleep(300 * time.Millisecond)
		s.Quit()
	}()
}

func (s *Server) Quit() {
	select {
	case <-s.quit:
	default:
		close(s.quit)
	}
}

// addresses lists where phones can reach this PC: home network and Tailscale addresses.
func addresses(port int) []string {
	list := []string{}
	interfaces, _ := net.Interfaces()
	for _, i := range interfaces {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := i.Addrs()
		for _, a := range addrs {
			if n, isNet := a.(*net.IPNet); isNet && n.IP.To4() != nil && !n.IP.IsLinkLocalUnicast() {
				list = append(list, fmt.Sprintf("%s:%d", n.IP, port))
			}
		}
	}
	return list
}
