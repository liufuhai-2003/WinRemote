window.WinRemote = (function () {
  const LS_DEVICE_ID = "wr_device_id";
  const LS_DEVICE_NAME = "wr_device_name";
  const LS_DEVICE_TOKEN = "wr_device_token";
  const SS_SESSION_TOKEN = "wr_session_token";

  const state = {
    sessionToken: null,
    trusted: false,
    hostname: "Windows",
    activeTab: "desktop",
    statsTimer: null,
  };

  function generateId() {
    if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
    return "dev-" + Math.random().toString(36).slice(2) + Date.now().toString(36);
  }

  function detectDefaultDeviceName() {
    const ua = navigator.userAgent || "";
    if (/iPad/i.test(ua)) return "iPad 平板";
    if (/iPhone/i.test(ua)) return "iPhone 手机";
    if (/Android/i.test(ua)) return /Mobile/i.test(ua) ? "Android 手机" : "Android 平板";
    if (/Windows/i.test(ua)) return "Windows 浏览器";
    if (/Mac/i.test(ua)) return "Mac 浏览器";
    return "移动设备";
  }

  function getDeviceId() {
    let id = localStorage.getItem(LS_DEVICE_ID);
    if (!id) {
      id = generateId();
      localStorage.setItem(LS_DEVICE_ID, id);
    }
    return id;
  }

  function getDeviceToken() {
    return localStorage.getItem(LS_DEVICE_TOKEN) || null;
  }

  function setDeviceToken(token) {
    if (token) localStorage.setItem(LS_DEVICE_TOKEN, token);
    else localStorage.removeItem(LS_DEVICE_TOKEN);
  }

  let toastTimer = null;
  function showToast(msg) {
    const el = document.getElementById("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2400);
  }

  function wsUrl(path) {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const sep = path.includes("?") ? "&" : "?";
    return `${proto}//${location.host}${path}${sep}token=${encodeURIComponent(state.sessionToken)}`;
  }

  async function apiFetch(url, options = {}) {
    const headers = Object.assign({}, options.headers || {});
    if (state.sessionToken) {
      headers["X-Session-Token"] = state.sessionToken;
    }
    const resp = await fetch(url, Object.assign({}, options, { headers }));
    if (resp.status === 401) {
      onSessionExpired();
      throw new Error("会话已失效");
    }
    return resp;
  }

  function onSessionExpired() {
    state.sessionToken = null;
    sessionStorage.removeItem(SS_SESSION_TOKEN);
    clearInterval(state.statsTimer);
    if (window.DesktopModule) window.DesktopModule.disconnect();
    if (window.TerminalModule) window.TerminalModule.disconnect();
    document.getElementById("app-shell").classList.add("hidden");
    document.getElementById("auth-screen").classList.remove("hidden");
    showAuthError("连接已断开或已被电脑端取消信任，请重新连接。");
  }

  function showAuthError(msg) {
    const err = document.getElementById("auth-error");
    const status = document.getElementById("auth-status");
    status.classList.add("hidden");
    err.textContent = msg;
    err.classList.remove("hidden");
    document.getElementById("btn-connect").disabled = false;
  }

  async function startConnect(isAuto = false) {
    const nameInput = document.getElementById("device-name-input");
    const deviceName = nameInput.value.trim() || detectDefaultDeviceName();
    localStorage.setItem(LS_DEVICE_NAME, deviceName);

    const btn = document.getElementById("btn-connect");
    const statusBox = document.getElementById("auth-status");
    const statusText = document.getElementById("auth-status-text");
    const errBox = document.getElementById("auth-error");

    btn.disabled = true;
    errBox.classList.add("hidden");
    statusBox.classList.remove("hidden");
    statusText.textContent = isAuto ? "正在使用受信任凭据自动连接..." : "正在向电脑发送连接请求...";

    try {
      const resp = await fetch("/api/auth/connect", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          device_id: getDeviceId(),
          device_name: deviceName,
          device_token: getDeviceToken(),
        }),
      });
      const data = await resp.json();

      if (data.status === "approved") {
        enterWorkspace(data);
        return;
      }

      if (data.status === "pending" && data.request_id) {
        if (isAuto) {
          // Previously trusted token was revoked or invalid
          setDeviceToken(null);
        }
        statusText.textContent = "等待电脑端确认（请查看电脑屏幕上的弹窗）...";
        await pollApproval(data.request_id);
      } else {
        showAuthError(data.error || "无法建立连接");
      }
    } catch (e) {
      showAuthError("网络错误：" + e.message);
    }
  }

  async function pollApproval(requestId) {
    for (let i = 0; i < 6; i++) {
      const resp = await fetch(`/api/auth/status/${encodeURIComponent(requestId)}`);
      const data = await resp.json();
      if (data.status === "approved") {
        enterWorkspace(data);
        return;
      }
      if (data.status === "denied") {
        showAuthError("电脑端已拒绝此次连接请求。");
        return;
      }
      if (data.status === "expired" || data.status === "not_found") {
        showAuthError("连接请求已超时，请点击重新请求。");
        return;
      }
    }
    showAuthError("等待电脑确认超时，请重试。");
  }

  function enterWorkspace(authData) {
    state.sessionToken = authData.session_token;
    sessionStorage.setItem(SS_SESSION_TOKEN, authData.session_token);
    state.trusted = !!authData.trusted;
    if (authData.device_token) {
      setDeviceToken(authData.device_token);
    }

    document.getElementById("auth-screen").classList.add("hidden");
    document.getElementById("app-shell").classList.remove("hidden");
    document.getElementById("connected-host").textContent = state.hostname;
    const badge = document.getElementById("trust-badge");
    badge.classList.toggle("hidden", !state.trusted);

    if (window.DesktopModule) window.DesktopModule.connect();
    if (window.FilesModule) window.FilesModule.init();
    if (window.TerminalModule) window.TerminalModule.init();

    refreshSystemStats();
    clearInterval(state.statsTimer);
    state.statsTimer = setInterval(refreshSystemStats, 5000);
    showToast(state.trusted ? "已通过信任设备自动连接" : "连接成功（本次临时授权）");
  }

  async function refreshSystemStats() {
    if (!state.sessionToken) return;
    try {
      const resp = await apiFetch("/api/system/info");
      if (!resp.ok) return;
      const info = await resp.json();
      const el = document.getElementById("sys-stats");
      el.textContent = `CPU ${info.cpu_percent}% · 内存 ${info.mem_used_gb}/${info.mem_total_gb}G`;
    } catch (_) {}
  }

  function initTabs() {
    const tabs = document.querySelectorAll(".nav-tab");
    tabs.forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = btn.dataset.tab;
        state.activeTab = target;
        tabs.forEach((b) => b.classList.toggle("active", b === btn));
        document.querySelectorAll(".tab-panel").forEach((p) => {
          p.classList.toggle("active", p.id === "tab-" + target);
        });
        if (window.DesktopModule) {
          window.DesktopModule.setPaused(target !== "desktop");
        }
        if (target === "terminal" && window.TerminalModule) {
          window.TerminalModule.ensureConnected();
        }
      });
    });
  }

  function initClipboardModal() {
    const modal = document.getElementById("clip-modal");
    const textarea = document.getElementById("clip-textarea");

    document.getElementById("btn-clip-open").addEventListener("click", async () => {
      modal.classList.remove("hidden");
      try {
        const resp = await apiFetch("/api/clipboard");
        const data = await resp.json();
        textarea.value = data.text || "";
      } catch (_) {}
    });

    document.getElementById("btn-clip-close").addEventListener("click", () => {
      modal.classList.add("hidden");
    });

    document.getElementById("btn-clip-pull").addEventListener("click", async () => {
      try {
        const resp = await apiFetch("/api/clipboard");
        const data = await resp.json();
        textarea.value = data.text || "";
        showToast("已读取电脑剪贴板");
      } catch (_) {
        showToast("读取失败");
      }
    });

    document.getElementById("btn-clip-push").addEventListener("click", async () => {
      try {
        await apiFetch("/api/clipboard", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ text: textarea.value }),
        });
        showToast("已发送到电脑剪贴板");
        modal.classList.add("hidden");
      } catch (_) {
        showToast("发送失败");
      }
    });
  }

  async function boot() {
    initTabs();
    initClipboardModal();

    const nameInput = document.getElementById("device-name-input");
    nameInput.value = localStorage.getItem(LS_DEVICE_NAME) || detectDefaultDeviceName();

    document.getElementById("btn-connect").addEventListener("click", () => startConnect(false));

    try {
      const resp = await fetch("/api/info");
      const info = await resp.json();
      state.hostname = info.hostname || "Windows";
      document.getElementById("host-subtitle").textContent = `目标主机：${state.hostname} (${info.os})`;
    } catch (_) {
      document.getElementById("host-subtitle").textContent = "无法获取主机信息";
    }

    // Resume active session cleanly on refresh if still valid
    const savedSession = sessionStorage.getItem(SS_SESSION_TOKEN);
    if (savedSession) {
      try {
        const chk = await fetch("/api/auth/check", {
          headers: { "X-Session-Token": savedSession },
        });
        if (chk.ok) {
          const d = await chk.json();
          enterWorkspace({ session_token: savedSession, trusted: !!d.trusted });
          return;
        }
      } catch (_) {}
      sessionStorage.removeItem(SS_SESSION_TOKEN);
    }

    // Auto-connect if this device already holds a trusted token
    if (getDeviceToken()) {
      startConnect(true);
    }
  }

  window.addEventListener("DOMContentLoaded", boot);

  return {
    state,
    apiFetch,
    wsUrl,
    showToast,
  };
})();
