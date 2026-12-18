package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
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
	ClearSessionPowerState()
	ReleaseVideoCodecs()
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
		"capabilities":     []string{"h264", "desktop_tiles", "udp_p2p", "audio", "privacy_screen", "power", "files", "terminal", "clipboard", "trust_auth"},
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
	// Wake display immediately when a remote client initiates connection (even if screen was turned off!)
	go ExecutePowerAction("wake_display")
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
	writeJSON(w, 200, map[string]any{"drives": ListDrives(), "home": GetDefaultDownloadsDir()})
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
		dir = GetDefaultDownloadsDir()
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
	if tc, ok := conn.UnderlyingConn().(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	s.auth.RegisterConn(sess.SessionToken, conn)
	defer func() {
		s.auth.UnregisterConn(sess.SessionToken, conn)
		SetUserPrivacyScreen(false)
		ClearSessionPowerState()
		ReleaseVideoCodecs()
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
	scale := 0.85
	quality := 68
	fps := 45
	bitrateKbps := 2800
	codec := "h264"
	paused := false
	forceFull := true
	audioEnabled := false

	// Smart in-flight window + Live ABR + Direct UDP P2P transport
	var sentSeq uint32
	var ackedSeq uint32
	var hasClientAck uint32
	var clientRttMs int64 = 20 // updated from client ack/ping_rtt
	ackSignal := make(chan struct{}, 1)
	stopCh := make(chan struct{})

	var p2pMu sync.RWMutex
	var p2pSess *P2PSession
	var lastPliUnix int64

	defer func() {
		p2pMu.Lock()
		ps := p2pSess
		p2pSess = nil
		p2pMu.Unlock()
		if ps != nil {
			ps.Close()
		}
	}()

	getP2P := func() *P2PSession {
		p2pMu.RLock()
		ps := p2pSess
		p2pMu.RUnlock()
		return ps
	}

	sendMediaBin := func(b []byte) error {
		if ps := getP2P(); ps != nil && ps.IsActive() {
			if err := ps.SendFrame(b); err == nil {
				return nil
			}
		}
		return safeWriteBin(b)
	}

	// Fast 60Hz cursor stream goroutine (5-byte packets, zero video overhead!)
	go func() {
		var lastCX, lastCY int32 = -99999, -99999
		ticker := time.NewTicker(16 * time.Millisecond)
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
					if err := sendMediaBin(cpkt); err != nil {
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
		ticker := time.NewTicker(15 * time.Millisecond)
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
					if err := sendMediaBin(pkt); err != nil {
						return
					}
				}
			}
		}
	}()

	// Zero-latency streaming supervisor: spawns a BRAND-NEW OS thread whenever the Windows desktop
	// switches (Default <-> Winlogon) or BitBlt fails, so SetThreadDesktop NEVER hits ERROR_BUSY!
	go func() {
		defer ReleaseVideoCodecs()

		lastPing := time.Now()
		lastCodec := ""
		wasUdpActive := false
		lastModeSent := ""
		abrKbps := 2500
		lastAbrUp := time.Now()

		for {
			select {
			case <-stopCh:
				return
			default:
			}

			workerDone := make(chan bool, 1)
			go func() {
				// LockOSThread WITHOUT UnlockOSThread on exit: when desktop switches, Go terminates
				// this OS thread so the next worker gets a 100% fresh OS thread with zero stale GDI state!
				runtime.LockOSThread()
				myDesk := ""
				if isServiceAgent {
					myDesk, _ = syncThreadToInputDesktop()
				}

				cap := NewScreenCapturer()
				defer cap.Release()

				cfgMu.Lock()
				initMon := monitorID
				cfgMu.Unlock()
				dxgiCap := OpenDXGICapturer(initMon)
				lastDxgiRetry := time.Now()
				defer func() {
					if dxgiCap != nil {
						dxgiCap.Close()
					}
				}()

				var lastFrameHash uint32
				hasLastFrame := false
				lastMotionAt := time.Now()
				polishPending := false
				needInitialKey := true
				consecCapErr := 0

				for {
					select {
					case <-stopCh:
						workerDone <- true
						return
					default:
					}

					if isServiceAgent {
						activeDesk := getActiveInputDesktopName()
						if activeDesk != "" && myDesk != "" && activeDesk != myDesk {
							workerDone <- false
							return
						}
					}

					ps := getP2P()
					udpActive := ps != nil && ps.IsActive()
					curMode := "WS"
					if udpActive {
						curMode = ps.ActiveMode()
					}

					cfgMu.Lock()
					mID, sc, q, f, br, cod, p, ff := monitorID, scale, quality, fps, bitrateKbps, codec, paused, forceFull
					forceFull = false
					cfgMu.Unlock()

					if needInitialKey {
						ff = true
						hasLastFrame = false
						needInitialKey = false
					}

					if udpActive != wasUdpActive || curMode != lastModeSent {
						wasUdpActive = udpActive
						lastModeSent = curMode
						ff = true
						hasLastFrame = false
						_ = safeWriteJSON(map[string]any{
							"type":   "p2p_status",
							"active": udpActive,
							"mode":   curMode,
						})
					}

					if cod != lastCodec {
						ff = true
						hasLastFrame = false
						lastCodec = cod
					}

					if p {
						if time.Since(lastPing) >= 4*time.Second {
							lastPing = time.Now()
							if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
								workerDone <- true
								return
							}
						}
						time.Sleep(150 * time.Millisecond)
						continue
					}

					// Over TCP WebSocket (e.g. SakuraFrp), dynamically adapt in-flight window & bitrate to RTT
					// so latency NEVER builds up into TCP bufferbloat!
					curRtt := atomic.LoadInt64(&clientRttMs)
					maxWin := uint16(3)
					if udpActive {
						maxWin = 6
					} else if curRtt > 90 {
						maxWin = 2
					}
					if atomic.LoadUint32(&hasClientAck) != 0 {
						curSent := uint16(atomic.LoadUint32(&sentSeq))
						curAck := uint16(atomic.LoadUint32(&ackedSeq))
						if uint16(curSent-curAck) >= maxWin {
							select {
							case <-ackSignal:
							case <-time.After(65 * time.Millisecond):
								atomic.StoreUint32(&ackedSeq, uint32(curSent))
							case <-stopCh:
								workerDone <- true
								return
							}
						}
					}

					t0 := time.Now()
					tCap := nowMicros()

					// Reopen DXGI if user switched monitor, or periodically retry if DXGI was briefly busy during Win+L transition
					if mID < 0 && dxgiCap != nil {
						dxgiCap.Close()
						dxgiCap = nil
					} else if mID >= 0 && dxgiCap != nil && dxgiCap.monitorID != mID {
						dxgiCap.Close()
						dxgiCap = OpenDXGICapturer(mID)
						lastDxgiRetry = time.Now()
						ff = true
						hasLastFrame = false
					} else if mID >= 0 && dxgiCap == nil && time.Since(lastDxgiRetry) >= 300*time.Millisecond {
						lastDxgiRetry = time.Now()
						if opened := OpenDXGICapturer(mID); opened != nil {
							dxgiCap = opened
							ff = true
							hasLastFrame = false
						}
					}

					var bgra []byte
					var srcW, srcH int
					var frameHash uint32
					var capErr error
					isPolishFrame := false

					if dxgiCap != nil {
						wantPolish := polishPending && cod == "h264" && time.Since(lastMotionAt) >= 180*time.Millisecond
						bgra, srcW, srcH, frameHash, capErr = dxgiCap.Capture(16, ff || wantPolish)
						if capErr == errDXGIAccessLost {
							// Desktop switched (Default <-> Winlogon / LockApp <-> LogonUI / UAC) or mode changed!
							if time.Since(lastPing) >= 4*time.Second {
								lastPing = time.Now()
								if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
									workerDone <- true
									return
								}
							}
							time.Sleep(40 * time.Millisecond)
							workerDone <- false
							return
						}
						if capErr == errDXGIUnchanged {
							if time.Since(lastPing) >= 4*time.Second {
								lastPing = time.Now()
								if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
									workerDone <- true
									return
								}
							}
							continue
						}
						if capErr != nil {
							// Unexpected DXGI error: fall back to GDI temporarily and retry DXGI shortly
							dxgiCap.Close()
							dxgiCap = nil
							lastDxgiRetry = time.Now()
							bgra, srcW, srcH, frameHash, capErr = cap.CaptureRawBGRA(mID)
						} else if !ff && hasLastFrame && frameHash == lastFrameHash {
							if wantPolish {
								isPolishFrame = true
								polishPending = false
							} else {
								if time.Since(lastPing) >= 4*time.Second {
									lastPing = time.Now()
									if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
										workerDone <- true
										return
									}
								}
								continue
							}
						}
					} else {
						bgra, srcW, srcH, frameHash, capErr = cap.CaptureRawBGRA(mID)
					}

					capTenths := clampTenthsMs(nowMicros() - tCap)
					if capErr != nil {
						consecCapErr++
						// CRITICAL: Keep heartbeat alive even if capture briefly fails during Win+L!
						if time.Since(lastPing) >= 4*time.Second {
							lastPing = time.Now()
							if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
								workerDone <- true
								return
							}
						}
						if isServiceAgent && consecCapErr >= 2 {
							time.Sleep(50 * time.Millisecond)
							workerDone <- false
							return
						}
						time.Sleep(60 * time.Millisecond)
						continue
					}
					consecCapErr = 0

					if dxgiCap == nil && !ff && hasLastFrame && frameHash == lastFrameHash {
						if polishPending && cod == "h264" && time.Since(lastMotionAt) >= 180*time.Millisecond {
							isPolishFrame = true
							polishPending = false
						} else {
							if time.Since(lastPing) >= 4*time.Second {
								lastPing = time.Now()
								if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
									workerDone <- true
									return
								}
							}
							time.Sleep(12 * time.Millisecond)
							continue
						}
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

			// Live Adaptive Bitrate (ABR): keep SakuraFrp 10Mbps TCP smooth and responsive!
			targetKbps := br
			if !udpActive {
				if curRtt > 140 {
					if targetKbps > 1100 {
						targetKbps = 1100
					}
				} else if curRtt > 75 {
					if targetKbps > 1600 {
						targetKbps = 1600
					}
				} else if curRtt > 30 {
					if targetKbps > 2200 {
						targetKbps = 2200
					}
				}
			}
			if abrKbps <= 0 || abrKbps > br {
				abrKbps = targetKbps
			} else if targetKbps < abrKbps {
				abrKbps = targetKbps // react down immediately on congestion!
				lastAbrUp = time.Now()
			} else if targetKbps > abrKbps && time.Since(lastAbrUp) >= 1500*time.Millisecond {
				abrKbps += 250
				if abrKbps > targetKbps {
					abrKbps = targetKbps
				}
				lastAbrUp = time.Now()
			}

			encodeKbps := abrKbps
			if isPolishFrame || ff {
				encodeKbps = br // Always use full crisp HD bitrate on wake/keyframe & static polish frame!
				if ff {
					abrKbps = br
				}
			}

			nextSeq := uint16(atomic.AddUint32(&sentSeq, 1))
			var pkt []byte
			var err error

			if cod == "h264" {
				pkt, _, err = EncodeH264V2(bgra, srcW, srcH, outW, outH, f, encodeKbps, ff, nextSeq, capTenths)
				if err != nil {
					// Seamless fallback to SIMD TurboJPEG tiles
					pkt, _, err = EncodeTilesV2(bgra, srcW, srcH, outW, outH, q, true, nextSeq, capTenths)
				}
			} else {
				pkt, _, err = EncodeTilesV2(bgra, srcW, srcH, outW, outH, q, ff, nextSeq, capTenths)
			}

			if err != nil || pkt == nil {
				atomic.AddUint32(&sentSeq, ^uint32(0)) // roll back unused seq
				if time.Since(lastPing) >= 4*time.Second {
					lastPing = time.Now()
					if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
						workerDone <- true
						return
					}
				}
			} else {
				if !isPolishFrame {
					lastMotionAt = time.Now()
					polishPending = true
				}
				lastFrameHash = frameHash
				hasLastFrame = true
				tSend := time.Now()
				if err := sendMediaBin(pkt); err != nil {
					workerDone <- true
					return
				}
				if !udpActive && time.Since(tSend) > 30*time.Millisecond && abrKbps > 900 {
					abrKbps = (abrKbps * 3) / 4
					if abrKbps < 900 {
						abrKbps = 900
					}
					lastAbrUp = time.Now()
				}
				if time.Since(lastPing) >= 4*time.Second {
					lastPing = time.Now()
					if err := safeWriteJSON(map[string]any{"type": "ping"}); err != nil {
						workerDone <- true
						return
					}
				}
			}

			if f < 1 {
				f = 1
			} else if f > 60 {
				f = 60
			}
			interval := time.Second / time.Duration(f)
			if elapsed := time.Since(t0); elapsed < interval {
				time.Sleep(interval - elapsed)
			}
				}
			}()

			if shouldStop := <-workerDone; shouldStop {
				return
			}
			time.Sleep(25 * time.Millisecond)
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
			if seqVal, ok := msg["seq"].(float64); ok {
				atomic.StoreUint32(&hasClientAck, 1)
				atomic.StoreUint32(&ackedSeq, uint32(uint16(seqVal)))
			} else {
				atomic.StoreUint32(&ackedSeq, atomic.LoadUint32(&sentSeq))
			}
			if rttVal, ok := msg["rtt"].(float64); ok && rttVal > 0 && rttVal < 10000 {
				atomic.StoreInt64(&clientRttMs, int64(rttVal))
			}
			select {
			case ackSignal <- struct{}{}:
			default:
			}
		case "ping_rtt":
			if ts, ok := msg["t"].(float64); ok {
				_ = safeWriteJSON(map[string]any{"type": "pong_rtt", "t": ts})
			}
		case "p2p_offer":
			var clientCands []P2PCandidate
			if rawArr, ok := msg["candidates"].([]any); ok {
				for _, item := range rawArr {
					if m, ok := item.(map[string]any); ok {
						addr, _ := m["addr"].(string)
						kind, _ := m["kind"].(string)
						if addr != "" {
							clientCands = append(clientCands, P2PCandidate{Addr: addr, Kind: kind})
						}
					}
				}
			}
			go func(cands []P2PCandidate) {
				onAck := func(seq uint16) {
					atomic.StoreUint32(&hasClientAck, 1)
					atomic.StoreUint32(&ackedSeq, uint32(seq))
					select {
					case ackSignal <- struct{}{}:
					default:
					}
				}
				onPLI := func() {
					nowMs := time.Now().UnixMilli()
					prev := atomic.LoadInt64(&lastPliUnix)
					if nowMs-prev >= 220 && atomic.CompareAndSwapInt64(&lastPliUnix, prev, nowMs) {
						cfgMu.Lock()
						forceFull = true
						cfgMu.Unlock()
					}
				}
				onMove := func(nx, ny float64) {
					NotifyRemoteInput()
					cfgMu.Lock()
					mID := monitorID
					cfgMu.Unlock()
					MoveMouseAbs(nx, ny, mID)
				}

				ps, err := NewP2PSession(onAck, onPLI, onMove)
				if err != nil {
					return
				}
				select {
				case <-stopCh:
					ps.Close()
					return
				default:
				}
				p2pMu.Lock()
				old := p2pSess
				p2pSess = ps
				p2pMu.Unlock()
				if old != nil {
					old.Close()
				}
				_ = safeWriteJSON(map[string]any{
					"type":       "p2p_answer",
					"token":      ps.TokenHex(),
					"candidates": ps.Candidates(),
				})
				ps.StartPunch(cands)
			}(clientCands)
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
			atomic.StoreUint32(&ackedSeq, atomic.LoadUint32(&sentSeq))
			select {
			case ackSignal <- struct{}{}:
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
				SetUserPrivacyScreen(en)
			}
		case "power":
			if act, ok := msg["action"].(string); ok {
				ExecutePowerAction(act)
				if act == "wake_display" {
					cfgMu.Lock()
					forceFull = true
					cfgMu.Unlock()
				}
			}
		case "unlock_password":
			if pw, ok := msg["password"].(string); ok && pw != "" {
				UnlockWithPassword(pw)
				cfgMu.Lock()
				forceFull = true
				cfgMu.Unlock()
			}
		case "move_abs":
			NotifyRemoteInput()
			x, _ := msg["x"].(float64)
			y, _ := msg["y"].(float64)
			cfgMu.Lock()
			mID := monitorID
			cfgMu.Unlock()
			MoveMouseAbs(x, y, mID)
		case "move_rel":
			NotifyRemoteInput()
			dx, _ := msg["dx"].(float64)
			dy, _ := msg["dy"].(float64)
			MoveMouseRel(int(dx), int(dy))
		case "mouse_btn":
			NotifyRemoteInput()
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
			NotifyRemoteInput()
			dy, _ := msg["dy"].(float64)
			dx, _ := msg["dx"].(float64)
			MouseWheel(int(dy), int(dx))
		case "key":
			NotifyRemoteInput()
			k, _ := msg["key"].(string)
			act, _ := msg["action"].(string)
			SendKey(k, act)
		case "hotkey":
			NotifyRemoteInput()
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
			NotifyRemoteInput()
			txt, _ := msg["text"].(string)
			SendUnicodeText(txt)
		case "release_all":
			NotifyRemoteInput()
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
