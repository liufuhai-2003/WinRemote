package main

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"net"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	udpMagic0   = 0x53 // 'S'
	udpMagic1   = 0x4C // 'L'
	udpTypePing = 0x10
	udpTypePong = 0x11
	udpTypeAck  = 0x12
	udpTypePLI  = 0x13
	udpTypeMove = 0x14
	udpTypeData = 0x20
	udpMaxFrag  = 1160
)

var defaultStunServers = []string{
	"stun.miwifi.com:3478",
	"stun.qq.com:3478",
	"stun.cloudflare.com:3478",
}

type P2PCandidate struct {
	Addr string `json:"addr"`
	Kind string `json:"kind"` // LAN | IPv6 | STUN
}

type P2PSession struct {
	conn       *net.UDPConn
	token      uint64
	tokenHex   string
	localPort  int
	candidates []P2PCandidate

	mu         sync.RWMutex
	peerCands  []*net.UDPAddr
	peerKinds  []string
	bestAddr   *net.UDPAddr
	bestKind   string
	bestRttMs  int64
	lastRxUnix int64  // atomic unix millis
	verified   uint32 // atomic: 1 only after two-way Host->Client->Host UDP PONG/ACK is confirmed!
	mutedUntil int64  // atomic unix millis: circuit-breaker backoff if UDP experiences high RTT or loss
	pliBurst   int
	pliWinAt   int64

	msgSeq   uint32
	closed   uint32
	stopCh   chan struct{}
	onAck    func(seq uint16)
	onPLI    func()
	onMove   func(nx, ny float64)
}

func NewP2PSession(
	onAck func(seq uint16),
	onPLI func(),
	onMove func(nx, ny float64),
) (*P2PSession, error) {
	conn, err := net.ListenUDP("udp", &net.UDPAddr{Port: 0})
	if err != nil {
		return nil, err
	}
	_ = conn.SetReadBuffer(1024 * 1024)
	_ = conn.SetWriteBuffer(1024 * 1024)

	var tokBytes [8]byte
	_, _ = rand.Read(tokBytes[:])
	tok := binary.BigEndian.Uint64(tokBytes[:])
	if tok == 0 {
		tok = 0x53756E4C696E6B33
		binary.BigEndian.PutUint64(tokBytes[:], tok)
	}

	laddr, _ := conn.LocalAddr().(*net.UDPAddr)
	port := 0
	if laddr != nil {
		port = laddr.Port
	}

	p := &P2PSession{
		conn:      conn,
		token:     tok,
		tokenHex:  hex.EncodeToString(tokBytes[:]),
		localPort: port,
		bestRttMs: 999999,
		stopCh:    make(chan struct{}),
		onAck:     onAck,
		onPLI:     onPLI,
		onMove:    onMove,
	}
	p.candidates = p.gatherLocalAndStunCandidates()
	go p.readLoop()
	return p, nil
}

func (p *P2PSession) TokenHex() string {
	return p.tokenHex
}

func (p *P2PSession) Candidates() []P2PCandidate {
	return p.candidates
}

func (p *P2PSession) Close() {
	if !atomic.CompareAndSwapUint32(&p.closed, 0, 1) {
		return
	}
	close(p.stopCh)
	_ = p.conn.Close()
}

func (p *P2PSession) IsActive() bool {
	if atomic.LoadUint32(&p.closed) != 0 || atomic.LoadUint32(&p.verified) == 0 {
		return false
	}
	nowMs := time.Now().UnixMilli()
	if muted := atomic.LoadInt64(&p.mutedUntil); muted > nowMs {
		return false
	}
	last := atomic.LoadInt64(&p.lastRxUnix)
	if last == 0 || nowMs-last > 3200 {
		return false
	}
	p.mu.RLock()
	ok := p.bestAddr != nil && p.bestRttMs <= 120
	p.mu.RUnlock()
	return ok
}

func isCGNATorVPN(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	// 100.64.0.0/10 (RFC 6598 CGNAT / Tailscale / ZeroTier virtual TUN)
	return v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127
}

func (p *P2PSession) ActiveMode() string {
	if !p.IsActive() {
		return ""
	}
	p.mu.RLock()
	k := p.bestKind
	p.mu.RUnlock()
	if k == "" {
		return "P2P-UDP"
	}
	return "P2P-" + k
}

func (p *P2PSession) gatherLocalAndStunCandidates() []P2PCandidate {
	var out []P2PCandidate
	seen := make(map[string]bool)
	portStr := strconv.Itoa(p.localPort)

	addCand := func(addr, kind string) {
		if addr == "" || seen[addr] {
			return
		}
		seen[addr] = true
		out = append(out, P2PCandidate{Addr: addr, Kind: kind})
	}

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			low := strings.ToLower(iface.Name)
			if strings.Contains(low, "vmware") || strings.Contains(low, "virtualbox") || strings.Contains(low, "wsl") {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range addrs {
				ipNet, ok := a.(*net.IPNet)
				if !ok || ipNet.IP == nil {
					continue
				}
				ip := ipNet.IP
				if v4 := ip.To4(); v4 != nil {
					if v4.IsLoopback() || strings.HasPrefix(v4.String(), "169.254.") || isCGNATorVPN(v4) {
						continue
					}
					addCand(net.JoinHostPort(v4.String(), portStr), "LAN")
				} else if len(ip) == net.IPv6len && ip.IsGlobalUnicast() && !ip.IsPrivate() {
					// Publicly routable global IPv6 (e.g. Campus CERNET2 2001:da8:: / Telecom 240e:: / Mobile 2409::)
					addCand(net.JoinHostPort(ip.String(), portStr), "IPv6")
				}
			}
		}
	}

	// Fast parallel RFC 5389 STUN query on the SAME UDP socket (max 380ms budget)
	type stunTarget struct {
		addr *net.UDPAddr
	}
	var targets []stunTarget
	var wg sync.WaitGroup
	var tMu sync.Mutex
	for _, srv := range defaultStunServers {
		wg.Add(1)
		go func(hostPort string) {
			defer wg.Done()
			done := make(chan *net.UDPAddr, 1)
			go func() {
				ua, err := net.ResolveUDPAddr("udp4", hostPort)
				if err == nil {
					done <- ua
				} else {
					done <- nil
				}
			}()
			select {
			case ua := <-done:
				if ua != nil {
					tMu.Lock()
					targets = append(targets, stunTarget{addr: ua})
					tMu.Unlock()
				}
			case <-time.After(220 * time.Millisecond):
			}
		}(srv)
	}
	wg.Wait()

	if len(targets) > 0 {
		var req [20]byte
		req[0], req[1] = 0x00, 0x01 // Binding Request
		req[2], req[3] = 0x00, 0x00
		req[4], req[5], req[6], req[7] = 0x21, 0x12, 0xA4, 0x42 // Magic Cookie
		_, _ = rand.Read(req[8:20])

		for _, t := range targets {
			_, _ = p.conn.WriteToUDP(req[:], t.addr)
		}

		deadline := time.Now().Add(260 * time.Millisecond)
		var buf [512]byte
		for time.Now().Before(deadline) {
			_ = p.conn.SetReadDeadline(deadline)
			n, _, err := p.conn.ReadFromUDP(buf[:])
			if err != nil {
				break
			}
			if mapped := parseStunBindingResponse(buf[:n]); mapped != "" {
				addCand(mapped, "STUN")
				break
			}
		}
		_ = p.conn.SetReadDeadline(time.Time{})
	}

	return out
}

func parseStunBindingResponse(b []byte) string {
	if len(b) < 20 || b[0] != 0x01 || b[1] != 0x01 {
		return ""
	}
	if b[4] != 0x21 || b[5] != 0x12 || b[6] != 0xA4 || b[7] != 0x42 {
		return ""
	}
	msgLen := int(binary.BigEndian.Uint16(b[2:4]))
	end := 20 + msgLen
	if end > len(b) {
		end = len(b)
	}
	pos := 20
	var fallback string
	for pos+4 <= end {
		attrType := binary.BigEndian.Uint16(b[pos : pos+2])
		attrLen := int(binary.BigEndian.Uint16(b[pos+2 : pos+4]))
		pos += 4
		if pos+attrLen > end {
			break
		}
		val := b[pos : pos+attrLen]
		if attrType == 0x0020 && attrLen >= 8 && val[1] == 0x01 {
			// XOR-MAPPED-ADDRESS (IPv4)
			port := binary.BigEndian.Uint16(val[2:4]) ^ 0x2112
			ip := net.IPv4(val[4]^0x21, val[5]^0x12, val[6]^0xA4, val[7]^0x42)
			return net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))
		} else if attrType == 0x0001 && attrLen >= 8 && val[1] == 0x01 {
			// MAPPED-ADDRESS (IPv4)
			port := binary.BigEndian.Uint16(val[2:4])
			ip := net.IPv4(val[4], val[5], val[6], val[7])
			fallback = net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))
		}
		pos += (attrLen + 3) & ^3
	}
	return fallback
}

func (p *P2PSession) StartPunch(peerList []P2PCandidate) {
	var addrs []*net.UDPAddr
	var kinds []string
	seen := make(map[string]bool)
	for _, c := range peerList {
		raw := strings.TrimSpace(c.Addr)
		if raw == "" || seen[raw] {
			continue
		}
		ua, err := net.ResolveUDPAddr("udp", raw)
		if err != nil || ua.Port <= 0 || isCGNATorVPN(ua.IP) {
			continue
		}
		seen[raw] = true
		addrs = append(addrs, ua)
		k := c.Kind
		if k == "" {
			if ua.IP.To4() == nil {
				k = "IPv6"
			} else {
				k = "UDP"
			}
		}
		kinds = append(kinds, k)
	}
	if len(addrs) == 0 {
		return
	}

	p.mu.Lock()
	p.peerCands = addrs
	p.peerKinds = kinds
	p.mu.Unlock()

	go func() {
		// Rapid simultaneous hole-punch burst (10 probes x 65ms), then gentle keepalive/retry
		for i := 0; i < 10; i++ {
			select {
			case <-p.stopCh:
				return
			default:
			}
			p.sendProbesToAll()
			time.Sleep(65 * time.Millisecond)
		}

		ticker := time.NewTicker(1000 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-p.stopCh:
				return
			case <-ticker.C:
				if p.IsActive() {
					p.mu.RLock()
					best := p.bestAddr
					kind := p.bestKind
					p.mu.RUnlock()
					if best != nil {
						p.sendPingTo(best, kind)
					}
				} else {
					p.sendProbesToAll()
				}
			}
		}
	}()
}

func (p *P2PSession) sendProbesToAll() {
	p.mu.RLock()
	addrs := p.peerCands
	kinds := p.peerKinds
	p.mu.RUnlock()
	for i, a := range addrs {
		p.sendPingTo(a, kinds[i])
	}
}

func (p *P2PSession) sendPingTo(addr *net.UDPAddr, kind string) {
	if addr == nil || atomic.LoadUint32(&p.closed) != 0 {
		return
	}
	kb := []byte(kind)
	if len(kb) > 16 {
		kb = kb[:16]
	}
	var pkt [37]byte
	pkt[0], pkt[1] = udpMagic0, udpMagic1
	pkt[2] = udpTypePing
	pkt[3] = 0
	binary.BigEndian.PutUint64(pkt[4:12], p.token)
	binary.BigEndian.PutUint64(pkt[12:20], uint64(time.Now().UnixMilli()))
	pkt[20] = byte(len(kb))
	copy(pkt[21:], kb)
	_, _ = p.conn.WriteToUDP(pkt[:21+len(kb)], addr)
}

func (p *P2PSession) promotePeer(addr *net.UDPAddr, kind string, rttMs int64) {
	if addr == nil {
		return
	}
	if kind == "" {
		if addr.IP.To4() == nil {
			kind = "IPv6"
		} else if addr.IP.IsPrivate() {
			kind = "LAN"
		} else {
			kind = "STUN"
		}
	}
	atomic.StoreInt64(&p.lastRxUnix, time.Now().UnixMilli())

	p.mu.Lock()
	defer p.mu.Unlock()
	if p.bestAddr == nil {
		cp := *addr
		p.bestAddr = &cp
		p.bestKind = kind
		if rttMs > 0 {
			p.bestRttMs = rttMs
		}
		return
	}
	if p.bestAddr.IP.Equal(addr.IP) && p.bestAddr.Port == addr.Port {
		if rttMs > 0 {
			p.bestRttMs = rttMs
		}
		return
	}
	// Switch if previous path went stale or new path is significantly faster (e.g. LAN/IPv6 beating NAT hairpin)
	if rttMs > 0 && rttMs+5 < p.bestRttMs {
		cp := *addr
		p.bestAddr = &cp
		p.bestKind = kind
		p.bestRttMs = rttMs
	}
}

func (p *P2PSession) readLoop() {
	var buf [2048]byte
	for {
		n, raddr, err := p.conn.ReadFromUDP(buf[:])
		if err != nil {
			if atomic.LoadUint32(&p.closed) != 0 {
				return
			}
			continue
		}
		if n < 12 || buf[0] != udpMagic0 || buf[1] != udpMagic1 {
			continue
		}
		if binary.BigEndian.Uint64(buf[4:12]) != p.token {
			continue
		}
		atomic.StoreInt64(&p.lastRxUnix, time.Now().UnixMilli())

		switch buf[2] {
		case udpTypePing:
			// Reply PONG immediately + send a reverse PING to raddr (supports asymmetric/symmetric NAT learning!)
			var pong [48]byte
			copy(pong[:], buf[:minInt(n, len(pong))])
			pong[2] = udpTypePong
			_, _ = p.conn.WriteToUDP(pong[:minInt(n, len(pong))], raddr)
			kind := ""
			if n >= 21 {
				kl := int(buf[20])
				if 21+kl <= n {
					kind = string(buf[21 : 21+kl])
				}
			}
			p.sendPingTo(raddr, kind)

		case udpTypePong:
			var rtt int64 = 1
			kind := ""
			if n >= 20 {
				sent := int64(binary.BigEndian.Uint64(buf[12:20]))
				if d := time.Now().UnixMilli() - sent; d > 0 && d < 10000 {
					rtt = d
				}
			}
			if n >= 21 {
				kl := int(buf[20])
				if 21+kl <= n {
					kind = string(buf[21 : 21+kl])
				}
			}
			// Circuit-breaker: if UDP path RTT spikes >140ms (e.g. slow overseas relay), step back cleanly to ABR TCP!
			if rtt > 140 {
				atomic.StoreInt64(&p.mutedUntil, time.Now().UnixMilli()+20_000)
			} else {
				p.promotePeer(raddr, kind, rtt)
				atomic.StoreUint32(&p.verified, 1)
			}

		case udpTypeAck:
			p.promotePeer(raddr, "", 0)
			atomic.StoreUint32(&p.verified, 1)
			if n >= 14 && p.onAck != nil {
				seq := binary.BigEndian.Uint16(buf[12:14])
				p.onAck(seq)
			}

		case udpTypePLI:
			atomic.StoreUint32(&p.verified, 1)
			nowMs := time.Now().UnixMilli()
			p.mu.Lock()
			if nowMs-p.pliWinAt > 4000 {
				p.pliWinAt = nowMs
				p.pliBurst = 1
			} else {
				p.pliBurst++
				if p.pliBurst >= 4 {
					// Heavy UDP packet loss -> mute UDP for 25s and stream cleanly over ABR TCP WebSocket!
					atomic.StoreInt64(&p.mutedUntil, nowMs+25_000)
					p.pliBurst = 0
				}
			}
			p.mu.Unlock()
			if p.onPLI != nil {
				p.onPLI()
			}

		case udpTypeMove:
			atomic.StoreUint32(&p.verified, 1)
			if n >= 16 && p.onMove != nil {
				ux := binary.BigEndian.Uint16(buf[12:14])
				uy := binary.BigEndian.Uint16(buf[14:16])
				p.onMove(float64(ux)/65535.0, float64(uy)/65535.0)
			}
		}
	}
}

// SendFrame transmits a media/cursor/audio binary packet over UDP P2P in <=1178-byte MTU-safe fragments.
func (p *P2PSession) SendFrame(payload []byte) error {
	if len(payload) == 0 {
		return nil
	}
	p.mu.RLock()
	dst := p.bestAddr
	p.mu.RUnlock()
	if dst == nil {
		return net.ErrClosed
	}

	msgID := uint16(atomic.AddUint32(&p.msgSeq, 1))
	fragCnt := (len(payload) + udpMaxFrag - 1) / udpMaxFrag
	var pkt [18 + udpMaxFrag]byte
	pkt[0], pkt[1] = udpMagic0, udpMagic1
	pkt[2] = udpTypeData
	pkt[3] = 0
	binary.BigEndian.PutUint64(pkt[4:12], p.token)
	binary.BigEndian.PutUint16(pkt[12:14], msgID)
	binary.BigEndian.PutUint16(pkt[16:18], uint16(fragCnt))

	for idx := 0; idx < fragCnt; idx++ {
		off := idx * udpMaxFrag
		end := off + udpMaxFrag
		if end > len(payload) {
			end = len(payload)
		}
		chunk := payload[off:end]
		binary.BigEndian.PutUint16(pkt[14:16], uint16(idx))
		copy(pkt[18:], chunk)
		if _, err := p.conn.WriteToUDP(pkt[:18+len(chunk)], dst); err != nil {
			return err
		}
		if idx > 0 && (idx&15) == 0 {
			runtime.Gosched()
		}
	}
	return nil
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}
