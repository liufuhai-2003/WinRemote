package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

//go:embed web/index.html
var embeddedWebConsole []byte

var wsUpgrader = websocket.Upgrader{
	ReadBufferSize:  4096,
	WriteBufferSize: 65536,
	CheckOrigin:     func(r *http.Request) bool { return true },
}

type Server struct {
	auth    *AuthManager
	httpSrv *http.Server
	termMu  sync.Mutex
	terms   map[*RemoteTerminal]struct{}
}

func NewServer(auth *AuthManager, addr string) *Server {
	s := &Server{
		auth:  auth,
		terms: make(map[*RemoteTerminal]struct{}),
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/", s.handleRoot)
	mux.HandleFunc("/api/info", s.handleInfo)
	mux.HandleFunc("/api/auth/connect", s.handleAuthConnect)
	mux.HandleFunc("/api/auth/status/", s.handleAuthStatus)
	mux.HandleFunc("/api/auth/check", s.handleAuthCheck)
	mux.HandleFunc("/api/system/info", s.handleSystemInfo)
	mux.HandleFunc("/api/clipboard", s.handleClipboard)
	mux.HandleFunc("/api/files/drives", s.handleFilesDrives)
	mux.HandleFunc("/api/files/list", s.handleFilesList)
	mux.HandleFunc("/api/files/download", s.handleFilesDownload)
	mux.HandleFunc("/api/files/upload", s.handleFilesUpload)
	mux.HandleFunc("/api/files/mkdir", s.handleFilesMkdir)
	mux.HandleFunc("/api/files/rename", s.handleFilesRename)
	mux.HandleFunc("/api/files/delete", s.handleFilesDelete)
	mux.HandleFunc("/ws/desktop", s.handleWSDesktop)
	mux.HandleFunc("/ws/terminal", s.handleWSTerminal)

	s.httpSrv = &http.Server{
		Addr:    addr,
		Handler: s.corsMiddleware(mux),
	}
	return s
}

func (s *Server) Start() error {
	return s.httpSrv.ListenAndServe()
}

func (s *Server) Shutdown() {
	s.termMu.Lock()
	for t := range s.terms {
		t.Close()
	}
	s.terms = make(map[*RemoteTerminal]struct{})
	s.termMu.Unlock()

	s.auth.CloseAll()
	SetPrivacyScreen(false)
	ReleaseAllInputs()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_ = s.httpSrv.Shutdown(ctx)
}

func (s *Server) corsMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if origin := r.Header.Get("Origin"); origin != "" {
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type, X-Session-Token")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
			w.Header().Set("Vary", "Origin")
		}
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func extractToken(r *http.Request) string {
	tok := r.Header.Get("X-Session-Token")
	if tok == "" {
		tok = r.URL.Query().Get("token")
	}
	return tok
}

func clientIP(r *http.Request) string {
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		return strings.TrimSpace(strings.Split(xff, ",")[0])
	}
	return r.RemoteAddr
}

func (s *Server) requireSession(w http.ResponseWriter, r *http.Request) *ActiveSession {
	sess := s.auth.ValidateSession(extractToken(r))
	if sess == nil {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "未授权或会话已过期"})
		return nil
	}
	return sess
}

func (s *Server) handleRoot(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(embeddedWebConsole)
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	host, _ := os.Hostname()
	writeJSON(w, 200, map[string]any{
		"hostname":         host,
		"os":               "Windows",
		"version":          AppVersion,
		"protocol_version": 3,
		"is_admin":         isRunningAsAdmin(),
		"capabilities":     []string{"h264", "desktop_tiles", "audio", "privacy_screen", "power", "files", "terminal", "clipboard", "trust_auth"},
	})
}

func (s *Server) handleAuthConnect(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, 405, map[string]any{"error": "method not allowed"})
		return
	}
	var body struct {
		DeviceID    string `json:"device_id"`
		DeviceName  string `json:"device_name"`
		DeviceToken string `json:"device_token"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.DeviceID) == "" {
		writeJSON(w, 400, map[string]any{"error": "无效请求"})
		return
	}
	res := s.auth.RequestConnect(
		strings.TrimSpace(body.DeviceID),
		strings.TrimSpace(body.DeviceName),
		clientIP(r),
		r.UserAgent(),
		strings.TrimSpace(body.DeviceToken),
	)
	writeJSON(w, 200, res)
}

func (s *Server) handleAuthStatus(w http.ResponseWriter, r *http.Request) {
	reqID := strings.TrimPrefix(r.URL.Path, "/api/auth/status/")
	res := s.auth.WaitForRequest(reqID, 25*time.Second)
	writeJSON(w, 200, res)
}

func (s *Server) handleAuthCheck(w http.ResponseWriter, r *http.Request) {
	sess := s.auth.ValidateSession(extractToken(r))
	if sess == nil {
		writeJSON(w, 401, map[string]any{"valid": false})
		return
	}
	host, _ := os.Hostname()
	writeJSON(w, 200, map[string]any{
		"valid":       true,
		"device_name": sess.DeviceName,
		"trusted":     sess.Trusted,
		"hostname":    host,
	})
}

func (s *Server) handleSystemInfo(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	host, _ := os.Hostname()
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	writeJSON(w, 200, map[string]any{
		"hostname":   host,
		"os":         "Windows",
		"is_admin":   isRunningAsAdmin(),
		"host_mb":    float64(ms.Sys) / (1024 * 1024),
		"monitors":   ListMonitors(true),
		"lan_ips":    getLANIPs(),
	})
}

func (s *Server) handleClipboard(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	if r.Method == http.MethodGet {
		writeJSON(w, 200, map[string]any{"text": GetClipboardText()})
		return
	}
	var body struct {
		Text string `json:"text"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	ok := SetClipboardText(body.Text)
	writeJSON(w, 200, map[string]any{"ok": ok})
}

func (s *Server) handleFilesDrives(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	home, _ := os.UserHomeDir()
	writeJSON(w, 200, map[string]any{"drives": ListDrives(), "home": home})
}

func (s *Server) handleFilesList(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	data, err := ListDirectory(r.URL.Query().Get("path"))
	if err != nil {
		writeJSON(w, 400, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, 200, data)
}

func (s *Server) handleFilesDownload(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	p := r.URL.Query().Get("path")
	info, err := os.Stat(p)
	if err != nil || info.IsDir() {
		writeJSON(w, 404, map[string]any{"error": "文件不存在"})
		return
	}
	name := filepath.Base(p)
	w.Header().Set("Content-Disposition", "attachment; filename*=UTF-8''"+url.PathEscape(name))
	http.ServeFile(w, r, p)
}

func (s *Server) handleFilesUpload(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	dir := r.URL.Query().Get("dir")
	if dir == "" {
		dir, _ = os.UserHomeDir()
	}
	mr, err := r.MultipartReader()
	if err != nil {
		writeJSON(w, 400, map[string]any{"error": err.Error()})
		return
	}
	var uploaded []map[string]any
	for {
		part, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			writeJSON(w, 400, map[string]any{"error": err.Error()})
			return
		}
		fname := filepath.Base(part.FileName())
		if fname == "" || fname == "." {
			continue
		}
		dstPath := filepath.Join(dir, fname)
		f, err := os.Create(dstPath)
		if err != nil {
			_ = part.Close()
			writeJSON(w, 400, map[string]any{"error": err.Error()})
			return
		}
		n, _ := io.Copy(f, part)
		_ = f.Close()
		_ = part.Close()
		uploaded = append(uploaded, map[string]any{"name": fname, "path": dstPath, "size": n})
	}
	writeJSON(w, 200, map[string]any{"uploaded": uploaded})
}

func (s *Server) handleFilesMkdir(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	var body struct {
		Dir  string `json:"dir"`
		Name string `json:"name"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	p, err := MakeDir(body.Dir, body.Name)
	if err != nil {
		writeJSON(w, 400, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, 200, map[string]any{"path": p})
}

func (s *Server) handleFilesRename(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	var body struct {
		Path    string `json:"path"`
		NewName string `json:"new_name"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	p, err := RenameItem(body.Path, body.NewName)
	if err != nil {
		writeJSON(w, 400, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, 200, map[string]any{"path": p})
}

func (s *Server) handleFilesDelete(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	var body struct {
		Path string `json:"path"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if err := DeleteItem(body.Path); err != nil {
		writeJSON(w, 400, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, 200, map[string]any{"ok": true})
}

// --- Desktop WebSocket (Dirty-Tile Delta Streaming) ---

func (s *Server) handleWSDesktop(w http.ResponseWriter, r *http.Request) {
	sess := s.auth.ValidateSession(extractToken(r))
	if sess == nil {
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}
	conn, err := wsUpgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	s.auth.RegisterConn(sess.SessionToken, conn)
	defer func() {
		s.auth.UnregisterConn(sess.SessionToken, conn)
		SetPrivacyScreen(false)
		ReleaseAllInputs()
		_ = conn.Close()
		debug.FreeOSMemory()
	}()

	var writeMu sync.Mutex
	safeWriteJSON := func(v any) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		return conn.WriteJSON(v)
	}
	safeWriteBin := func(b []byte) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		return conn.WriteMessage(websocket.BinaryMessage, b)
	}

	// Automatically wake laptop display whenever a remote desktop session connects
	ExecutePowerAction("wake_display")

	_ = safeWriteJSON(map[string]any{"type": "monitors", "monitors": ListMonitors(true)})

	var cfgMu sync.Mutex
	monitorID := 0
	scale := 0.80
	quality := 65
	fps := 28
	bitrateKbps := 1800
	codec := "h264"
	paused := false
	forceFull := true
	audioEnabled := false

	// 2-frame sliding window pipeline: cuts RTT stall latency in half without bufferbloat
	ackCh := make(chan struct{}, 2)
	ackCh <- struct{}{}
	ackCh <- struct{}{}
	stopCh := make(chan struct{})

	// Fast 40Hz cursor stream goroutine (5-byte packets, zero video overhead!)
	go func() {
		var lastCX, lastCY int32 = -99999, -99999
		ticker := time.NewTicker(25 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-stopCh:
				return
			case <-ticker.C:
				cfgMu.Lock()
				mID, p := monitorID, paused
				cfgMu.Unlock()
				if p {
					continue
				}
				if cpkt := CaptureCursorPacket(mID, &lastCX, &lastCY); cpkt != nil {
					if err := safeWriteBin(cpkt); err != nil {
						return
					}
				}
			}
		}
	}()

	// On-demand WASAPI audio goroutine (0 MB RAM when audioEnabled == false!)
	go func() {
		var audioCap *AudioCapturer
		defer func() {
			if audioCap != nil {
				audioCap.Close()
			}
		}()
		ticker := time.NewTicker(25 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-stopCh:
				return
			case <-ticker.C:
				cfgMu.Lock()
				en := audioEnabled && !paused
				cfgMu.Unlock()
				if !en {
					if audioCap != nil {
						audioCap.Close()
						audioCap = nil
					}
					continue
				}
				if audioCap == nil {
					ac, err := NewAudioCapturer()
					if err != nil {
						time.Sleep(500 * time.Millisecond)
						continue
					}
					audioCap = ac
				}
				if pkt := audioCap.ReadPacket(); pkt != nil {
					if err := safeWriteBin(pkt); err != nil {
						return
					}
				}
			}
		}
	}()

	// Streaming goroutine (Media Foundation H.264 with seamless dirty-tile JPEG fallback)
	go func() {
		cap := NewScreenCapturer()
		defer cap.Release()
		var h264Enc *H264Encoder
		defer func() {
			if h264Enc != nil {
				h264Enc.Close()
			}
		}()
		lastPing := time.Now()
		h264Failed := false
		var lastH264Hash uint32
		hasLastH264 := false

		for {
			select {
			case <-stopCh:
				return
			default:
			}

			cfgMu.Lock()
			mID, sc, q, f, br, cod, p, ff := monitorID, scale, quality, fps, bitrateKbps, codec, paused, forceFull
			forceFull = false
			cfgMu.Unlock()

			if p {
				if time.Since(lastPing) >= 5*time.Second {
					lastPing = time.Now()
					if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
						return
					}
				}
				time.Sleep(200 * time.Millisecond)
				continue
			}

			t0 := time.Now()
			var pkt []byte
			var err error
			isH264Path := false

			if cod == "h264" && !h264Failed {
				bgra, srcW, srcH, frameHash, capErr := cap.CaptureRawBGRA(mID)
				if capErr != nil {
					time.Sleep(150 * time.Millisecond)
					continue
				}
				// Skip encoding completely when screen pixels are static!
				if !ff && hasLastH264 && frameHash == lastH264Hash {
					if time.Since(lastPing) >= 5*time.Second {
						lastPing = time.Now()
						if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
							return
						}
					}
					time.Sleep(25 * time.Millisecond)
					continue
				}

				if sc < 0.25 {
					sc = 0.25
				} else if sc > 1.0 {
					sc = 1.0
				}
				outW := int(float64(srcW)*sc) &^ 1
				outH := int(float64(srcH)*sc) &^ 1
				if outW < 64 {
					outW = 64
				}
				if outH < 64 {
					outH = 64
				}

				if h264Enc == nil || h264Enc.width != outW || h264Enc.height != outH || h264Enc.fps != f || h264Enc.kbps != br {
					if h264Enc != nil {
						h264Enc.Close()
						h264Enc = nil
					}
					enc, encErr := NewH264Encoder(outW, outH, f, br)
					if encErr != nil {
						h264Failed = true
					} else {
						h264Enc = enc
						ff = true
					}
				}
				if h264Enc != nil {
					isH264Path = true
					pkt, err = h264Enc.EncodeBGRAScaled(bgra, srcW, srcH, ff)
					if err != nil {
						h264Enc.Close()
						h264Enc = nil
						h264Failed = true
						isH264Path = false
					} else if pkt != nil {
						lastH264Hash = frameHash
						hasLastH264 = true
					}
				}
			} else {
				if h264Enc != nil {
					h264Enc.Close()
					h264Enc = nil
				}
				hasLastH264 = false
				pkt, err = cap.CaptureDelta(mID, sc, q, ff)
				if err != nil {
					time.Sleep(200 * time.Millisecond)
					continue
				}
			}

			if pkt == nil {
				if time.Since(lastPing) >= 5*time.Second {
					lastPing = time.Now()
					if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
						return
					}
				}
			} else {
				// H.264 streams continuously without 350ms ackCh stalls!
				if !isH264Path {
					select {
					case <-ackCh:
					case <-time.After(350 * time.Millisecond):
					case <-stopCh:
						return
					}
				}
				if err := safeWriteBin(pkt); err != nil {
					return
				}
				lastPing = time.Now()
			}

			if f < 1 {
				f = 1
			} else if f > 30 {
				f = 30
			}
			interval := time.Second / time.Duration(f)
			if elapsed := time.Since(t0); elapsed < interval {
				time.Sleep(interval - elapsed)
			}
		}
	}()

	// Input reader loop
	defer close(stopCh)
	for {
		mt, raw, err := conn.ReadMessage()
		if err != nil {
			return
		}
		if mt != websocket.TextMessage {
			continue
		}
		var msg map[string]any
		if err := json.Unmarshal(raw, &msg); err != nil {
			continue
		}
		mtype, _ := msg["type"].(string)
		switch mtype {
		case "ack":
			select {
			case ackCh <- struct{}{}:
			default:
			}
		case "pong":
		case "config":
			cfgMu.Lock()
			if v, ok := msg["monitor_id"].(float64); ok {
				monitorID = int(v)
			}
			if v, ok := msg["scale"].(float64); ok {
				scale = v
			}
			if v, ok := msg["quality"].(float64); ok {
				quality = int(v)
			}
			if v, ok := msg["fps"].(float64); ok {
				fps = int(v)
			}
			if v, ok := msg["bitrate_kbps"].(float64); ok {
				bitrateKbps = int(v)
			}
			if v, ok := msg["codec"].(string); ok && (v == "h264" || v == "tiles") {
				codec = v
			}
			if v, ok := msg["paused"].(bool); ok {
				paused = v
			}
			forceFull = true
			cfgMu.Unlock()
			select {
			case ackCh <- struct{}{}:
			default:
			}
		case "audio":
			if en, ok := msg["enabled"].(bool); ok {
				cfgMu.Lock()
				audioEnabled = en
				cfgMu.Unlock()
			}
		case "privacy":
			if en, ok := msg["enabled"].(bool); ok {
				SetPrivacyScreen(en)
			}
		case "power":
			if act, ok := msg["action"].(string); ok {
				ExecutePowerAction(act)
			}
		case "move_abs":
			x, _ := msg["x"].(float64)
			y, _ := msg["y"].(float64)
			cfgMu.Lock()
			mID := monitorID
			cfgMu.Unlock()
			MoveMouseAbs(x, y, mID)
		case "move_rel":
			dx, _ := msg["dx"].(float64)
			dy, _ := msg["dy"].(float64)
			MoveMouseRel(int(dx), int(dy))
		case "mouse_btn":
			if x, okX := msg["x"].(float64); okX {
				if y, okY := msg["y"].(float64); okY {
					cfgMu.Lock()
					mID := monitorID
					cfgMu.Unlock()
					MoveMouseAbs(x, y, mID)
				}
			}
			btn, _ := msg["button"].(string)
			act, _ := msg["action"].(string)
			MouseButton(btn, act)
		case "wheel":
			dy, _ := msg["dy"].(float64)
			dx, _ := msg["dx"].(float64)
			MouseWheel(int(dy), int(dx))
		case "key":
			k, _ := msg["key"].(string)
			act, _ := msg["action"].(string)
			SendKey(k, act)
		case "hotkey":
			if arr, ok := msg["keys"].([]any); ok {
				keys := make([]string, 0, len(arr))
				for _, item := range arr {
					if ks, ok := item.(string); ok {
						keys = append(keys, ks)
					}
				}
				SendHotkey(keys)
			}
		case "text":
			txt, _ := msg["text"].(string)
			SendUnicodeText(txt)
		case "release_all":
			ReleaseAllInputs()
		}
	}
}

// --- Terminal WebSocket ---

func (s *Server) handleWSTerminal(w http.ResponseWriter, r *http.Request) {
	sess := s.auth.ValidateSession(extractToken(r))
	if sess == nil {
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}
	conn, err := wsUpgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	s.auth.RegisterConn(sess.SessionToken, conn)

	var writeMu sync.Mutex
	sendOut := func(text string) {
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		_ = conn.WriteJSON(map[string]any{"type": "output", "data": text})
	}

	term := NewRemoteTerminal(r.URL.Query().Get("shell"), sendOut)
	s.termMu.Lock()
	s.terms[term] = struct{}{}
	s.termMu.Unlock()

	defer func() {
		s.termMu.Lock()
		delete(s.terms, term)
		s.termMu.Unlock()
		term.Close()
		s.auth.UnregisterConn(sess.SessionToken, conn)
		_ = conn.Close()
	}()

	_ = term.Start()

	for {
		mt, raw, err := conn.ReadMessage()
		if err != nil {
			return
		}
		if mt != websocket.TextMessage {
			continue
		}
		var msg map[string]any
		if err := json.Unmarshal(raw, &msg); err != nil {
			continue
		}
		mtype, _ := msg["type"].(string)
		switch mtype {
		case "input":
			if data, ok := msg["data"].(string); ok {
				_ = term.WriteCommand(data)
			}
		case "restart":
			sh, _ := msg["shell"].(string)
			_ = term.Restart(sh)
		}
	}
}
