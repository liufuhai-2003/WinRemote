window.DesktopModule = (function () {
  const canvas = document.getElementById("desktop-canvas");
  const ctx = canvas.getContext("2d");
  const stage = document.getElementById("desktop-stage");
  const overlayMsg = document.getElementById("desktop-overlay-msg");
  const statusPill = document.getElementById("control-status-pill");
  const imeProxy = document.getElementById("ime-proxy");

  let ws = null;
  let reconnectTimer = null;
  let watchdogTimer = null;
  let reconnectDelay = 1000;
  let lastActivityAt = 0;
  let rendering = false;
  let trackpadMode = true; // Applies to finger touch; external mouse/pen always uses 1:1 direct control
  let hideLocalCursor = true;
  let paused = false;
  let pointerInsideCanvas = false;
  let keyboardCaptured = false;

  const cfg = {
    monitor_id: 0,
    scale: 0.75,
    quality: 65,
    fps: 15,
  };

  function updateControlUI() {
    const connected = !!(ws && ws.readyState === WebSocket.OPEN);
    const active = connected && (pointerInsideCanvas || keyboardCaptured);
    canvas.classList.toggle("controlling", active);
    canvas.classList.toggle("hide-local-cursor", hideLocalCursor && pointerInsideCanvas);
    if (statusPill) {
      if (!connected) {
        statusPill.textContent = "🔴 画面通道未连接（点右侧重连）";
        statusPill.classList.remove("active");
      } else if (active) {
        statusPill.textContent = "🟢 正在控制电脑（移出画面恢复平板）";
        statusPill.classList.add("active");
      } else {
        statusPill.textContent = "点击画面接管电脑键鼠";
        statusPill.classList.remove("active");
      }
    }
  }

  function sendJson(obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
    }
  }

  function releaseAll() {
    sendJson({ type: "release_all" });
  }

  function startWatchdog() {
    clearInterval(watchdogTimer);
    lastActivityAt = Date.now();
    watchdogTimer = setInterval(() => {
      if (!ws || ws.readyState !== WebSocket.OPEN) return;
      if (Date.now() - lastActivityAt > 14000) {
        try {
          ws.close();
        } catch (_) {}
      }
    }, 4000);
  }

  function connect() {
    disconnect();
    if (!window.WinRemote.state.sessionToken) return;
    overlayMsg.textContent = "正在连接远程画面...";
    overlayMsg.classList.remove("hidden");

    ws = new WebSocket(window.WinRemote.wsUrl("/ws/desktop"));
    ws.binaryType = "blob";

    ws.onopen = () => {
      reconnectDelay = 1000;
      startWatchdog();
      sendJson(Object.assign({ type: "config", paused }, cfg));
      updateControlUI();
    };

    ws.onmessage = async (ev) => {
      lastActivityAt = Date.now();
      if (typeof ev.data === "string") {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === "ping") {
            sendJson({ type: "pong" });
          } else if (msg.type === "monitors" && Array.isArray(msg.monitors)) {
            populateMonitors(msg.monitors);
          }
        } catch (_) {}
        return;
      }

      if (rendering) {
        sendJson({ type: "ack" });
        return;
      }
      rendering = true;
      try {
        if (window.createImageBitmap) {
          const bmp = await createImageBitmap(ev.data);
          if (canvas.width !== bmp.width || canvas.height !== bmp.height) {
            canvas.width = bmp.width;
            canvas.height = bmp.height;
          }
          ctx.drawImage(bmp, 0, 0);
          bmp.close();
        } else {
          const url = URL.createObjectURL(ev.data);
          await new Promise((resolve) => {
            const img = new Image();
            img.onload = () => {
              if (canvas.width !== img.width || canvas.height !== img.height) {
                canvas.width = img.width;
                canvas.height = img.height;
              }
              ctx.drawImage(img, 0, 0);
              URL.revokeObjectURL(url);
              resolve();
            };
            img.onerror = () => {
              URL.revokeObjectURL(url);
              resolve();
            };
            img.src = url;
          });
        }
        overlayMsg.classList.add("hidden");
      } finally {
        rendering = false;
        sendJson({ type: "ack" });
      }
    };

    ws.onclose = (ev) => {
      ws = null;
      clearInterval(watchdogTimer);
      pointerInsideCanvas = false;
      keyboardCaptured = false;
      updateControlUI();
      if (ev.code === 4001) return; // Kicked by host
      if (window.WinRemote.state.sessionToken) {
        const sec = Math.round(reconnectDelay / 1000);
        overlayMsg.textContent = `画面连接中断，${sec} 秒后自动重连...`;
        overlayMsg.classList.remove("hidden");
        reconnectTimer = setTimeout(connect, reconnectDelay);
        reconnectDelay = Math.min(8000, reconnectDelay * 2);
      }
    };
  }

  function disconnect() {
    clearTimeout(reconnectTimer);
    clearInterval(watchdogTimer);
    if (ws) {
      ws.onclose = null;
      ws.close();
      ws = null;
    }
    pointerInsideCanvas = false;
    keyboardCaptured = false;
    updateControlUI();
  }

  window.addEventListener("online", () => {
    if (window.WinRemote.state.sessionToken && (!ws || ws.readyState !== WebSocket.OPEN)) {
      reconnectDelay = 1000;
      connect();
    }
  });

  function setPaused(p) {
    paused = !!p;
    if (paused) {
      pointerInsideCanvas = false;
      keyboardCaptured = false;
      releaseAll();
      updateControlUI();
    }
    sendJson({ type: "config", paused });
  }

  function populateMonitors(monitors) {
    const sel = document.getElementById("sel-monitor");
    sel.innerHTML = "";
    monitors.forEach((m) => {
      const opt = document.createElement("option");
      opt.value = m.id;
      opt.textContent = `${m.name} (${m.width}×${m.height})`;
      if (m.id === cfg.monitor_id) opt.selected = true;
      sel.appendChild(opt);
    });
  }

  function getNormCoords(clientX, clientY) {
    const rect = canvas.getBoundingClientRect();
    if (!rect.width || !rect.height) return null;
    const x = Math.max(0, Math.min(1, (clientX - rect.left) / rect.width));
    const y = Math.max(0, Math.min(1, (clientY - rect.top) / rect.height));
    return { x, y };
  }

  // --- External Mouse & Stylus Control (Tablet / PC Browser) via Pointer Events ---
  let lastPointerSend = 0;
  let activeMouseBtn = null;

  canvas.addEventListener("pointerenter", (e) => {
    if (e.pointerType === "touch") return;
    pointerInsideCanvas = true;
    updateControlUI();
  });

  canvas.addEventListener("pointerleave", (e) => {
    if (e.pointerType === "touch") return;
    pointerInsideCanvas = false;
    if (activeMouseBtn) {
      sendJson({ type: "mouse_btn", button: activeMouseBtn, action: "up" });
      activeMouseBtn = null;
    }
    releaseAll();
    updateControlUI();
  });

  canvas.addEventListener("pointermove", (e) => {
    if (e.pointerType === "touch") return;
    pointerInsideCanvas = true;
    const now = performance.now();
    if (now - lastPointerSend < 16) return; // ~60Hz smooth tracking
    lastPointerSend = now;
    const norm = getNormCoords(e.clientX, e.clientY);
    if (norm) sendJson({ type: "move_abs", x: norm.x, y: norm.y });
  });

  canvas.addEventListener("pointerdown", (e) => {
    if (e.pointerType === "touch") return;
    e.preventDefault();
    if (imeProxy) {
      imeProxy.value = "";
      imeProxy.focus({ preventScroll: true });
    } else {
      canvas.focus({ preventScroll: true });
    }
    keyboardCaptured = true;
    pointerInsideCanvas = true;
    updateControlUI();

    const norm = getNormCoords(e.clientX, e.clientY);
    const btn = e.button === 2 ? "right" : e.button === 1 ? "middle" : "left";
    activeMouseBtn = btn;
    if (norm) sendJson({ type: "mouse_btn", button: btn, action: "down", x: norm.x, y: norm.y });
  });

  canvas.addEventListener("pointerup", (e) => {
    if (e.pointerType === "touch") return;
    e.preventDefault();
    const btn = e.button === 2 ? "right" : e.button === 1 ? "middle" : "left";
    activeMouseBtn = null;
    sendJson({ type: "mouse_btn", button: btn, action: "up" });
  });

  canvas.addEventListener("pointercancel", (e) => {
    if (e.pointerType === "touch") return;
    activeMouseBtn = null;
    pointerInsideCanvas = false;
    releaseAll();
    updateControlUI();
  });

  canvas.addEventListener("contextmenu", (e) => e.preventDefault());

  canvas.addEventListener(
    "wheel",
    (e) => {
      e.preventDefault();
      const dy = e.deltaY > 0 ? -120 : e.deltaY < 0 ? 120 : 0;
      const dx = e.deltaX > 0 ? 120 : e.deltaX < 0 ? -120 : 0;
      sendJson({ type: "wheel", dy, dx });
    },
    { passive: false }
  );

  canvas.addEventListener("blur", () => {
    keyboardCaptured = false;
    releaseAll();
    updateControlUI();
  });

  // Release control cleanly when user switches away from browser or tablet loses focus
  window.addEventListener("blur", () => {
    pointerInsideCanvas = false;
    keyboardCaptured = false;
    releaseAll();
    updateControlUI();
  });

  document.addEventListener("visibilitychange", () => {
    if (document.hidden) {
      pointerInsideCanvas = false;
      keyboardCaptured = false;
      releaseAll();
      updateControlUI();
    }
  });

  // --- Finger Touch Interaction (Trackpad + Direct Touch) ---
  let touchState = {
    count: 0,
    startX: 0,
    startY: 0,
    lastX: 0,
    lastY: 0,
    moved: false,
    startTime: 0,
    longPressTimer: null,
    longPressed: false,
    twoFingerMoved: false,
  };

  stage.addEventListener(
    "touchstart",
    (e) => {
      e.preventDefault();
      clearTimeout(touchState.longPressTimer);
      canvas.focus({ preventScroll: true });
      keyboardCaptured = true;
      updateControlUI();

      const touches = e.touches;
      touchState.count = touches.length;
      touchState.moved = false;
      touchState.longPressed = false;
      touchState.twoFingerMoved = false;
      touchState.startTime = Date.now();

      if (touches.length === 1) {
        const t = touches[0];
        touchState.startX = touchState.lastX = t.clientX;
        touchState.startY = touchState.lastY = t.clientY;

        if (!trackpadMode) {
          const norm = getNormCoords(t.clientX, t.clientY);
          if (norm) sendJson({ type: "move_abs", x: norm.x, y: norm.y });
          touchState.longPressTimer = setTimeout(() => {
            if (!touchState.moved) {
              touchState.longPressed = true;
              sendJson({ type: "mouse_btn", button: "right", action: "click" });
              window.WinRemote.showToast("已触发右键");
            }
          }, 550);
        }
      } else if (touches.length === 2) {
        touchState.lastX = (touches[0].clientX + touches[1].clientX) / 2;
        touchState.lastY = (touches[0].clientY + touches[1].clientY) / 2;
      }
    },
    { passive: false }
  );

  stage.addEventListener(
    "touchmove",
    (e) => {
      e.preventDefault();
      const touches = e.touches;
      if (touches.length === 1 && touchState.count === 1) {
        const t = touches[0];
        const dx = t.clientX - touchState.lastX;
        const dy = t.clientY - touchState.lastY;
        const totalDist = Math.hypot(t.clientX - touchState.startX, t.clientY - touchState.startY);
        if (totalDist > 6) {
          touchState.moved = true;
          clearTimeout(touchState.longPressTimer);
        }
        touchState.lastX = t.clientX;
        touchState.lastY = t.clientY;

        if (trackpadMode) {
          const sensitivity = 1.85;
          sendJson({
            type: "move_rel",
            dx: Math.round(dx * sensitivity),
            dy: Math.round(dy * sensitivity),
          });
        } else {
          const norm = getNormCoords(t.clientX, t.clientY);
          if (norm) sendJson({ type: "move_abs", x: norm.x, y: norm.y });
        }
      } else if (touches.length === 2) {
        const cy = (touches[0].clientY + touches[1].clientY) / 2;
        const dy = cy - touchState.lastY;
        if (Math.abs(dy) > 4) {
          touchState.twoFingerMoved = true;
          sendJson({ type: "wheel", dy: Math.round(dy * 4) });
          touchState.lastY = cy;
        }
      }
    },
    { passive: false }
  );

  stage.addEventListener(
    "touchend",
    (e) => {
      e.preventDefault();
      clearTimeout(touchState.longPressTimer);
      if (e.touches.length > 0) return;

      const dt = Date.now() - touchState.startTime;
      if (touchState.count === 2 && !touchState.twoFingerMoved && dt < 350) {
        sendJson({ type: "mouse_btn", button: "right", action: "click" });
        return;
      }

      if (touchState.count === 1 && !touchState.moved && !touchState.longPressed && dt < 350) {
        if (trackpadMode) {
          sendJson({ type: "mouse_btn", button: "left", action: "click" });
        } else {
          const norm = getNormCoords(touchState.startX, touchState.startY);
          if (norm) {
            sendJson({ type: "mouse_btn", button: "left", action: "click", x: norm.x, y: norm.y });
          }
        }
      }
    },
    { passive: false }
  );

  // --- Physical Keyboard + Chinese IME Proxy (Zero stuck modifiers) ---
  const MODIFIER_KEYS = new Set(["Control", "Alt", "Shift", "Meta"]);
  let isComposing = false;

  if (imeProxy) {
    imeProxy.addEventListener("compositionstart", () => {
      isComposing = true;
    });

    imeProxy.addEventListener("compositionend", () => {
      isComposing = false;
      const text = imeProxy.value;
      imeProxy.value = "";
      if (text && ws && ws.readyState === WebSocket.OPEN) {
        sendJson({ type: "text", text });
      }
    });

    imeProxy.addEventListener("input", () => {
      if (isComposing) return;
      const text = imeProxy.value;
      imeProxy.value = "";
      if (text && ws && ws.readyState === WebSocket.OPEN) {
        sendJson({ type: "text", text });
      }
    });

    imeProxy.addEventListener("blur", () => {
      isComposing = false;
      imeProxy.value = "";
      keyboardCaptured = false;
      releaseAll();
      updateControlUI();
    });

    imeProxy.addEventListener("keydown", (e) => {
      if (window.WinRemote.state.activeTab !== "desktop") return;
      if (!ws || ws.readyState !== WebSocket.OPEN) return;

      // Let tablet/OS Chinese IME handle composition keys naturally
      if (isComposing || e.isComposing || e.key === "Process" || e.keyCode === 229) {
        return;
      }

      if (MODIFIER_KEYS.has(e.key)) {
        return;
      }

      // Hotkey combos with Ctrl / Alt / Meta -> send atomically so modifiers never stick
      if (e.ctrlKey || e.altKey || e.metaKey) {
        e.preventDefault();
        const keys = [];
        if (e.ctrlKey) keys.push("ctrl");
        if (e.altKey) keys.push("alt");
        if (e.shiftKey) keys.push("shift");
        if (e.metaKey) keys.push("win");
        keys.push(e.key);
        sendJson({ type: "hotkey", keys });
        return;
      }

      // Printable single characters flow through imeProxy -> input/compositionend
      if (e.key.length === 1) {
        return;
      }

      // Special non-printable keys (Enter, Backspace, Tab, Esc, Arrows, Delete, F1-F12)
      e.preventDefault();
      e.stopPropagation();
      const keyName = e.code === "Escape" || e.keyCode === 27 ? "escape" : e.key;
      sendJson({ type: "key", key: keyName, action: "press" });
    });
  }

  // Fallback Escape capture at window level (supports Esc / Escape / Android GoBack)
  window.addEventListener(
    "keydown",
    (e) => {
      if (window.WinRemote.state.activeTab !== "desktop") return;
      if (!ws || ws.readyState !== WebSocket.OPEN) return;
      const isEsc =
        e.key === "Escape" ||
        e.key === "Esc" ||
        e.key === "GoBack" ||
        e.key === "BrowserBack" ||
        e.code === "Escape" ||
        e.keyCode === 27;
      if (!isEsc) return;
      const activeEl = document.activeElement;
      if (activeEl && activeEl !== imeProxy && activeEl !== canvas && activeEl !== document.body) {
        const tag = activeEl.tagName || "";
        if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      }
      if (!pointerInsideCanvas && !keyboardCaptured) return;
      e.preventDefault();
      e.stopPropagation();
      sendJson({ type: "key", key: "escape", action: "press" });
    },
    true
  );

  // --- Toolbar Controls ---
  const btnMode = document.getElementById("btn-mode-toggle");
  btnMode.addEventListener("click", () => {
    trackpadMode = !trackpadMode;
    btnMode.textContent = trackpadMode ? "👆 触控板" : "🎯 直触模式";
    btnMode.classList.toggle("active", trackpadMode);
    window.WinRemote.showToast(
      trackpadMode
        ? "手指触摸：触控板模式（外接鼠标始终 1:1 直控）"
        : "手指触摸：直触模式（点哪点哪、长按右键）"
    );
  });

  const btnHideCursor = document.getElementById("btn-hide-cursor");
  btnHideCursor.addEventListener("click", () => {
    hideLocalCursor = !hideLocalCursor;
    btnHideCursor.classList.toggle("active", hideLocalCursor);
    updateControlUI();
  });

  document.getElementById("btn-right-click").addEventListener("click", () => {
    sendJson({ type: "mouse_btn", button: "right", action: "click" });
  });

  document.getElementById("btn-dbl-click").addEventListener("click", () => {
    sendJson({ type: "mouse_btn", button: "left", action: "dblclick" });
  });

  document.getElementById("btn-release-keys").addEventListener("click", () => {
    releaseAll();
    window.WinRemote.showToast("已释放电脑端所有按键和鼠标状态");
  });

  document.getElementById("btn-reconnect").addEventListener("click", () => {
    window.WinRemote.showToast("正在重新连接远程桌面...");
    connect();
  });

  const kbdDrawer = document.getElementById("kbd-drawer");
  const kbdBtn = document.getElementById("btn-kbd-toggle");
  kbdBtn.addEventListener("click", () => {
    const hidden = kbdDrawer.classList.toggle("hidden");
    kbdBtn.classList.toggle("active", !hidden);
    if (!hidden) document.getElementById("kbd-text-input").focus();
  });

  const kbdInput = document.getElementById("kbd-text-input");
  function sendTypedText() {
    const text = kbdInput.value;
    if (!text) return;
    sendJson({ type: "text", text });
    kbdInput.value = "";
  }
  document.getElementById("btn-send-text").addEventListener("click", sendTypedText);
  kbdInput.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      if (kbdInput.value) sendTypedText();
      else sendJson({ type: "key", key: "enter", action: "press" });
    }
  });
  document.getElementById("btn-send-enter").addEventListener("click", () => {
    sendJson({ type: "key", key: "enter", action: "press" });
  });
  document.getElementById("btn-send-bksp").addEventListener("click", () => {
    sendJson({ type: "key", key: "backspace", action: "press" });
  });

  document.querySelectorAll("#kbd-drawer .key-chip").forEach((chip) => {
    chip.addEventListener("click", () => {
      if (chip.dataset.hotkey) {
        sendJson({ type: "hotkey", keys: chip.dataset.hotkey.split(",") });
      } else if (chip.dataset.key) {
        sendJson({ type: "key", key: chip.dataset.key, action: "press" });
      }
    });
  });

  // Settings Popover
  const pop = document.getElementById("settings-popover");
  document.getElementById("btn-settings-toggle").addEventListener("click", () => {
    pop.classList.toggle("hidden");
  });

  document.getElementById("sel-monitor").addEventListener("change", (e) => {
    cfg.monitor_id = parseInt(e.target.value, 10);
    sendJson(Object.assign({ type: "config" }, cfg));
  });
  document.getElementById("sel-scale").addEventListener("change", (e) => {
    cfg.scale = parseFloat(e.target.value);
    sendJson(Object.assign({ type: "config" }, cfg));
  });
  document.getElementById("rng-quality").addEventListener("input", (e) => {
    cfg.quality = parseInt(e.target.value, 10);
    document.getElementById("val-quality").textContent = cfg.quality;
    sendJson(Object.assign({ type: "config" }, cfg));
  });
  document.getElementById("sel-fps").addEventListener("change", (e) => {
    cfg.fps = parseInt(e.target.value, 10);
    sendJson(Object.assign({ type: "config" }, cfg));
  });

  // Fullscreen
  document.getElementById("btn-fullscreen").addEventListener("click", () => {
    const el = document.documentElement;
    if (!document.fullscreenElement) {
      if (el.requestFullscreen) el.requestFullscreen();
    } else if (document.exitFullscreen) {
      document.exitFullscreen();
    }
  });

  return { connect, disconnect, setPaused };
})();
