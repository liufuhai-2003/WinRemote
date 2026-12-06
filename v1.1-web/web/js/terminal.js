window.TerminalModule = (function () {
  const outputEl = document.getElementById("term-output");
  const inputEl = document.getElementById("term-input");
  const shellSel = document.getElementById("sel-shell");

  let ws = null;
  let initialized = false;
  const history = [];
  let histIdx = -1;

  function appendOutput(text) {
    outputEl.textContent += text;
    if (outputEl.textContent.length > 150000) {
      outputEl.textContent = outputEl.textContent.slice(-100000);
    }
    outputEl.scrollTop = outputEl.scrollHeight;
  }

  function ensureConnected() {
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    if (!window.WinRemote.state.sessionToken) return;

    const shell = shellSel.value || "powershell";
    ws = new WebSocket(window.WinRemote.wsUrl(`/ws/terminal?shell=${encodeURIComponent(shell)}`));

    ws.onopen = () => {
      appendOutput(`\n[已连接 ${shell.toUpperCase()} 终端]\n`);
    };

    ws.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (msg.type === "output") {
          appendOutput(msg.data);
        }
      } catch (_) {}
    };

    ws.onclose = () => {
      ws = null;
      appendOutput("\n[终端连接已关闭]\n");
    };
  }

  function disconnect() {
    if (ws) {
      ws.onclose = null;
      ws.close();
      ws = null;
    }
  }

  function sendCommand(cmd) {
    ensureConnected();
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      window.WinRemote.showToast("终端正在连接，请稍候再试");
      return;
    }
    if (cmd.trim()) {
      history.push(cmd);
      histIdx = history.length;
    }
    appendOutput(`> ${cmd}\n`);
    ws.send(JSON.stringify({ type: "input", data: cmd }));
  }

  function init() {
    if (initialized) return;
    initialized = true;

    document.getElementById("btn-term-send").addEventListener("click", () => {
      const cmd = inputEl.value;
      inputEl.value = "";
      sendCommand(cmd);
    });

    inputEl.addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        e.preventDefault();
        const cmd = inputEl.value;
        inputEl.value = "";
        sendCommand(cmd);
      } else if (e.key === "ArrowUp") {
        if (histIdx > 0) {
          histIdx--;
          inputEl.value = history[histIdx];
        }
      } else if (e.key === "ArrowDown") {
        if (histIdx < history.length - 1) {
          histIdx++;
          inputEl.value = history[histIdx];
        } else {
          histIdx = history.length;
          inputEl.value = "";
        }
      }
    });

    document.getElementById("btn-term-clear").addEventListener("click", () => {
      outputEl.textContent = "";
    });

    document.getElementById("btn-term-restart").addEventListener("click", () => {
      if (ws && ws.readyState === WebSocket.OPEN) {
        outputEl.textContent = "";
        ws.send(JSON.stringify({ type: "restart", shell: shellSel.value }));
      } else {
        ensureConnected();
      }
    });

    shellSel.addEventListener("change", () => {
      disconnect();
      outputEl.textContent = "";
      ensureConnected();
    });

    document.querySelectorAll(".term-quick").forEach((btn) => {
      btn.addEventListener("click", () => {
        sendCommand(btn.dataset.cmd);
      });
    });
  }

  return { init, ensureConnected, disconnect };
})();
