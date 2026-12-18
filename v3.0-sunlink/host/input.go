package main

import (
	"math"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode/utf16"
	"unsafe"
)

const (
	INPUT_MOUSE    = 0
	INPUT_KEYBOARD = 1

	MOUSEEVENTF_MOVE        = 0x0001
	MOUSEEVENTF_LEFTDOWN    = 0x0002
	MOUSEEVENTF_LEFTUP      = 0x0004
	MOUSEEVENTF_RIGHTDOWN   = 0x0008
	MOUSEEVENTF_RIGHTUP     = 0x0010
	MOUSEEVENTF_MIDDLEDOWN  = 0x0020
	MOUSEEVENTF_MIDDLEUP    = 0x0040
	MOUSEEVENTF_WHEEL       = 0x0800
	MOUSEEVENTF_HWHEEL      = 0x1000
	MOUSEEVENTF_VIRTUALDESK = 0x4000
	MOUSEEVENTF_ABSOLUTE    = 0x8000

	KEYEVENTF_EXTENDEDKEY = 0x0001
	KEYEVENTF_KEYUP       = 0x0002
	KEYEVENTF_UNICODE     = 0x0004
)

var (
	procSendInput     = modUser32.NewProc("SendInput")
	procSetCursorPos  = modUser32.NewProc("SetCursorPos")
	procMapVirtualKey = modUser32.NewProc("MapVirtualKeyW")
	procVkKeyScanW    = modUser32.NewProc("VkKeyScanW")
)

// Exact 40-byte Win64 INPUT struct (type uint32 + 4-byte padding + 32-byte union).
type winInput struct {
	Type uint32
	_    uint32
	Data [32]byte
}

type mouseInput struct {
	dx          int32
	dy          int32
	mouseData   uint32
	dwFlags     uint32
	time        uint32
	_           uint32
	dwExtraInfo uintptr
}

type keybdInput struct {
	wVk         uint16
	wScan       uint16
	dwFlags     uint32
	time        uint32
	_           uint32
	dwExtraInfo uintptr
}

func makeMouseInput(mi mouseInput) winInput {
	var in winInput
	in.Type = INPUT_MOUSE
	*(*mouseInput)(unsafe.Pointer(&in.Data[0])) = mi
	return in
}

func makeKeyInput(ki keybdInput) winInput {
	var in winInput
	in.Type = INPUT_KEYBOARD
	*(*keybdInput)(unsafe.Pointer(&in.Data[0])) = ki
	return in
}

func sendInputs(inputs []winInput) {
	if len(inputs) == 0 {
		return
	}
	if isServiceAgent {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		syncThreadToInputDesktop()
	}
	_, _, _ = procSendInput.Call(
		uintptr(len(inputs)),
		uintptr(unsafe.Pointer(&inputs[0])),
		unsafe.Sizeof(inputs[0]),
	)
}

func MoveMouseAbs(nx, ny float64, monitorID int) {
	if nx < 0 {
		nx = 0
	} else if nx > 1 {
		nx = 1
	}
	if ny < 0 {
		ny = 0
	} else if ny > 1 {
		ny = 1
	}
	left, top, width, height := GetMonitorRect(monitorID)
	px := int(math.Round(float64(left) + nx*float64(maxInt(1, width-1))))
	py := int(math.Round(float64(top) + ny*float64(maxInt(1, height-1))))

	_, _, _ = procSetCursorPos.Call(uintptr(int32(px)), uintptr(int32(py)))

	vx := getSystemMetric(SM_XVIRTUALSCREEN)
	vy := getSystemMetric(SM_YVIRTUALSCREEN)
	vw := maxInt(1, getSystemMetric(SM_CXVIRTUALSCREEN))
	vh := maxInt(1, getSystemMetric(SM_CYVIRTUALSCREEN))

	absX := int32(((px - vx) * 65535) / maxInt(1, vw-1))
	absY := int32(((py - vy) * 65535) / maxInt(1, vh-1))
	sendInputs([]winInput{makeMouseInput(mouseInput{
		dx:      absX,
		dy:      absY,
		dwFlags: MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
	})})
}

func MoveMouseRel(dx, dy int) {
	sendInputs([]winInput{makeMouseInput(mouseInput{
		dx:      int32(dx),
		dy:      int32(dy),
		dwFlags: MOUSEEVENTF_MOVE,
	})})
}

var (
	inputStateMu  sync.Mutex
	heldMouseBtns = map[string]bool{}
	heldKeyVKs    = map[uint16]bool{}
)

func MouseButton(button, action string) {
	var downFlag, upFlag uint32
	btnKey := "left"
	switch button {
	case "right":
		btnKey = "right"
		downFlag, upFlag = MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP
	case "middle":
		btnKey = "middle"
		downFlag, upFlag = MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP
	default:
		downFlag, upFlag = MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP
	}

	switch action {
	case "down":
		inputStateMu.Lock()
		heldMouseBtns[btnKey] = true
		inputStateMu.Unlock()
		sendInputs([]winInput{makeMouseInput(mouseInput{dwFlags: downFlag})})
	case "up":
		inputStateMu.Lock()
		delete(heldMouseBtns, btnKey)
		inputStateMu.Unlock()
		sendInputs([]winInput{makeMouseInput(mouseInput{dwFlags: upFlag})})
	case "dblclick":
		inputStateMu.Lock()
		delete(heldMouseBtns, btnKey)
		inputStateMu.Unlock()
		sendInputs([]winInput{makeMouseInput(mouseInput{dwFlags: downFlag}), makeMouseInput(mouseInput{dwFlags: upFlag})})
		time.Sleep(45 * time.Millisecond)
		sendInputs([]winInput{makeMouseInput(mouseInput{dwFlags: downFlag}), makeMouseInput(mouseInput{dwFlags: upFlag})})
	default:
		inputStateMu.Lock()
		delete(heldMouseBtns, btnKey)
		inputStateMu.Unlock()
		sendInputs([]winInput{makeMouseInput(mouseInput{dwFlags: downFlag}), makeMouseInput(mouseInput{dwFlags: upFlag})})
	}
}

func MouseWheel(dy, dx int) {
	var list []winInput
	if dy != 0 {
		list = append(list, makeMouseInput(mouseInput{
			mouseData: uint32(int32(dy)),
			dwFlags:   MOUSEEVENTF_WHEEL,
		}))
	}
	if dx != 0 {
		list = append(list, makeMouseInput(mouseInput{
			mouseData: uint32(int32(dx)),
			dwFlags:   MOUSEEVENTF_HWHEEL,
		}))
	}
	sendInputs(list)
}

var vkMap = map[string]uint16{
	"backspace":   0x08,
	"tab":         0x09,
	"enter":       0x0D,
	"return":      0x0D,
	"shift":       0xA0,
	"lshift":      0xA0,
	"rshift":      0xA1,
	"control":     0xA2,
	"ctrl":        0xA2,
	"lctrl":       0xA2,
	"rctrl":       0xA3,
	"alt":         0xA4,
	"lalt":        0xA4,
	"ralt":        0xA5,
	"pause":       0x13,
	"capslock":    0x14,
	"escape":      0x1B,
	"esc":         0x1B,
	"space":       0x20,
	" ":           0x20,
	"pageup":      0x21,
	"pagedown":    0x22,
	"end":         0x23,
	"home":        0x24,
	"arrowleft":   0x25,
	"left":        0x25,
	"arrowup":     0x26,
	"up":          0x26,
	"arrowright":  0x27,
	"right":       0x27,
	"arrowdown":   0x28,
	"down":        0x28,
	"printscreen": 0x2C,
	"prtsc":       0x2C,
	"sysrq":       0x2C,
	"snapshot":    0x2C,
	"insert":      0x2D,
	"delete":      0x2E,
	"del":         0x2E,
	"meta":        0x5B,
	"win":         0x5B,
	"lwin":        0x5B,
	"contextmenu": 0x5D,
	"f1":          0x70,
	"f2":          0x71,
	"f3":          0x72,
	"f4":          0x73,
	"f5":          0x74,
	"f6":          0x75,
	"f7":          0x76,
	"f8":          0x77,
	"f9":          0x78,
	"f10":         0x79,
	"f11":         0x7A,
	"f12":         0x7B,
	";":           0xBA,
	"=":           0xBB,
	",":           0xBC,
	"-":           0xBD,
	".":           0xBE,
	"/":           0xBF,
	"`":           0xC0,
	"[":           0xDB,
	"\\":          0xDC,
	"]":           0xDD,
	"'":           0xDE,
}

var extendedVKs = map[uint16]bool{
	0x21: true, 0x22: true, 0x23: true, 0x24: true,
	0x25: true, 0x26: true, 0x27: true, 0x28: true,
	0x2C: true, 0x2D: true, 0x2E: true, 0x5B: true, 0x5C: true,
	0xA3: true, 0xA5: true,
}

func isModifierVK(vk uint16) bool {
	switch vk {
	case 0x10, 0x11, 0x12, 0x5B, 0x5C, 0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5:
		return true
	}
	return false
}

func resolveVK(key string) uint16 {
	low := strings.ToLower(key)
	if vk, ok := vkMap[low]; ok {
		return vk
	}
	runes := []rune(key)
	if len(runes) == 1 {
		ch := runes[0]
		if ch >= 'a' && ch <= 'z' {
			return uint16(ch - 'a' + 'A')
		}
		if (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') {
			return uint16(ch)
		}
		r, _, _ := procVkKeyScanW.Call(uintptr(ch))
		if int16(r) != -1 {
			return uint16(r & 0xFF)
		}
	}
	return 0
}

func vkInput(vk uint16, up bool) winInput {
	var flags uint32
	if extendedVKs[vk] {
		flags |= KEYEVENTF_EXTENDEDKEY
	}
	if up {
		flags |= KEYEVENTF_KEYUP
	}
	scan, _, _ := procMapVirtualKey.Call(uintptr(vk), 0)
	return makeKeyInput(keybdInput{
		wVk:     vk,
		wScan:   uint16(scan & 0xFF),
		dwFlags: flags,
	})
}

func SendKey(key, action string) {
	vk := resolveVK(key)
	if vk == 0 {
		if len([]rune(key)) == 1 && (action == "press" || action == "down") {
			SendUnicodeText(key)
		}
		return
	}
	switch action {
	case "down":
		inputStateMu.Lock()
		heldKeyVKs[vk] = true
		inputStateMu.Unlock()
		sendInputs([]winInput{vkInput(vk, false)})
	case "up":
		inputStateMu.Lock()
		delete(heldKeyVKs, vk)
		inputStateMu.Unlock()
		sendInputs([]winInput{vkInput(vk, true)})
	default:
		inputStateMu.Lock()
		delete(heldKeyVKs, vk)
		inputStateMu.Unlock()
		sendInputs([]winInput{vkInput(vk, false)})
		time.Sleep(20 * time.Millisecond)
		sendInputs([]winInput{vkInput(vk, true)})
	}
}

func SendHotkey(keys []string) {
	var mods []uint16
	var triggers []uint16
	for _, k := range keys {
		if vk := resolveVK(k); vk != 0 {
			if isModifierVK(vk) {
				mods = append(mods, vk)
			} else {
				triggers = append(triggers, vk)
			}
		}
	}
	if len(mods) == 0 && len(triggers) == 0 {
		return
	}
	// Press modifiers FIRST so Windows Shell (Win+Shift+S) and global hooks (Ctrl+Alt+A)
	// register GetAsyncKeyState modifier state before the trigger key arrives!
	if len(mods) > 0 {
		modDowns := make([]winInput, 0, len(mods))
		for _, vk := range mods {
			modDowns = append(modDowns, vkInput(vk, false))
		}
		sendInputs(modDowns)
		time.Sleep(18 * time.Millisecond)
	}
	if len(triggers) > 0 {
		trigDowns := make([]winInput, 0, len(triggers))
		trigUps := make([]winInput, 0, len(triggers))
		for _, vk := range triggers {
			trigDowns = append(trigDowns, vkInput(vk, false))
		}
		for i := len(triggers) - 1; i >= 0; i-- {
			trigUps = append(trigUps, vkInput(triggers[i], true))
		}
		sendInputs(trigDowns)
		time.Sleep(24 * time.Millisecond)
		sendInputs(trigUps)
		time.Sleep(10 * time.Millisecond)
	}
	if len(mods) > 0 {
		modUps := make([]winInput, 0, len(mods))
		for i := len(mods) - 1; i >= 0; i-- {
			modUps = append(modUps, vkInput(mods[i], true))
		}
		sendInputs(modUps)
	}
}

// ReleaseAllInputs ONLY releases keys and mouse buttons that were actually pressed down and not yet released!
// Never sends unsolicited MOUSEEVENTF_RIGHTUP (which would pop up a phantom Windows right-click menu!).
func ReleaseAllInputs() {
	inputStateMu.Lock()
	var list []winInput
	for vk := range heldKeyVKs {
		list = append(list, vkInput(vk, true))
	}
	heldKeyVKs = map[uint16]bool{}

	if heldMouseBtns["left"] {
		list = append(list, makeMouseInput(mouseInput{dwFlags: MOUSEEVENTF_LEFTUP}))
	}
	if heldMouseBtns["right"] {
		list = append(list, makeMouseInput(mouseInput{dwFlags: MOUSEEVENTF_RIGHTUP}))
	}
	if heldMouseBtns["middle"] {
		list = append(list, makeMouseInput(mouseInput{dwFlags: MOUSEEVENTF_MIDDLEUP}))
	}
	heldMouseBtns = map[string]bool{}
	inputStateMu.Unlock()

	if len(list) > 0 {
		sendInputs(list)
	}
}

func SendUnicodeText(text string) {
	if text == "" {
		return
	}
	var list []winInput
	for _, r := range text {
		if r == '\n' {
			list = append(list, vkInput(0x0D, false), vkInput(0x0D, true))
			continue
		}
		if r == '\t' {
			list = append(list, vkInput(0x09, false), vkInput(0x09, true))
			continue
		}
		for _, u := range utf16.Encode([]rune{r}) {
			list = append(list,
				makeKeyInput(keybdInput{wScan: u, dwFlags: KEYEVENTF_UNICODE}),
				makeKeyInput(keybdInput{wScan: u, dwFlags: KEYEVENTF_UNICODE | KEYEVENTF_KEYUP}),
			)
		}
	}
	sendInputs(list)
}

// SendPhysicalPasswordText injects real virtual-key + scan-code strokes (with Shift for uppercase/symbols)
// so Windows 11 Hello PIN and LogonUI Password boxes accept every character 100% reliably.
func SendPhysicalPasswordText(text string) {
	for _, r := range text {
		if r >= 0x20 && r <= 0x7E {
			res, _, _ := procVkKeyScanW.Call(uintptr(r))
			if int16(res) != -1 {
				vk := uint16(res & 0xFF)
				shift := (res & 0x0100) != 0
				if shift {
					sendInputs([]winInput{vkInput(0xA0, false)})
					time.Sleep(10 * time.Millisecond)
				}
				sendInputs([]winInput{vkInput(vk, false)})
				time.Sleep(15 * time.Millisecond)
				sendInputs([]winInput{vkInput(vk, true)})
				if shift {
					time.Sleep(10 * time.Millisecond)
					sendInputs([]winInput{vkInput(0xA0, true)})
				}
				time.Sleep(25 * time.Millisecond)
				continue
			}
		}
		SendUnicodeText(string(r))
		time.Sleep(25 * time.Millisecond)
	}
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}
