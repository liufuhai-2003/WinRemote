window.FilesModule = (function () {
  let currentPath = "";
  let parentPath = "";
  let initialized = false;

  function formatBytes(bytes) {
    if (!bytes) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let i = 0;
    let val = bytes;
    while (val >= 1024 && i < units.length - 1) {
      val /= 1024;
      i++;
    }
    return `${val.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
  }

  async function loadDrives() {
    const resp = await window.WinRemote.apiFetch("/api/files/drives");
    const data = await resp.json();
    const bar = document.getElementById("drives-bar");
    bar.innerHTML = "";

    const homeBtn = document.createElement("button");
    homeBtn.className = "tool-btn";
    homeBtn.textContent = "🏠 用户目录";
    homeBtn.onclick = () => loadDir(data.home);
    bar.appendChild(homeBtn);

    (data.drives || []).forEach((d) => {
      const btn = document.createElement("button");
      btn.className = "tool-btn";
      btn.textContent = `💽 ${d.label} (剩 ${formatBytes(d.free)})`;
      btn.onclick = () => loadDir(d.path);
      bar.appendChild(btn);
    });

    if (!currentPath) {
      await loadDir(data.home);
    }
  }

  async function loadDir(path) {
    try {
      const resp = await window.WinRemote.apiFetch(
        `/api/files/list?path=${encodeURIComponent(path || "")}`
      );
      const data = await resp.json();
      if (!resp.ok) {
        window.WinRemote.showToast(data.error || "无法打开目录");
        return;
      }
      currentPath = data.path;
      parentPath = data.parent || "";
      document.getElementById("file-path-input").value = currentPath;
      renderList(data.items || []);
    } catch (e) {
      window.WinRemote.showToast("加载目录失败：" + e.message);
    }
  }

  function renderList(items) {
    const container = document.getElementById("file-list");
    container.innerHTML = "";

    if (!items.length) {
      container.innerHTML = `<div class="muted" style="padding:20px;text-align:center;">空文件夹</div>`;
      return;
    }

    items.forEach((item) => {
      const row = document.createElement("div");
      row.className = "file-item";

      const main = document.createElement("div");
      main.className = "file-main";
      main.innerHTML = `
        <span class="file-icon">${item.is_dir ? "📁" : "📄"}</span>
        <div class="file-meta">
          <div class="file-name"></div>
          <div class="file-sub">${item.is_dir ? "文件夹" : formatBytes(item.size)}</div>
        </div>
      `;
      main.querySelector(".file-name").textContent = item.name;
      main.onclick = () => {
        if (item.is_dir) loadDir(item.path);
        else downloadFile(item.path);
      };

      const actions = document.createElement("div");
      actions.className = "file-actions";

      if (!item.is_dir) {
        const dlBtn = document.createElement("button");
        dlBtn.className = "tool-btn";
        dlBtn.textContent = "⬇️";
        dlBtn.title = "下载";
        dlBtn.onclick = (e) => {
          e.stopPropagation();
          downloadFile(item.path);
        };
        actions.appendChild(dlBtn);
      }

      const renBtn = document.createElement("button");
      renBtn.className = "tool-btn";
      renBtn.textContent = "✏️";
      renBtn.title = "重命名";
      renBtn.onclick = async (e) => {
        e.stopPropagation();
        const newName = prompt("输入新名称：", item.name);
        if (!newName || newName === item.name) return;
        const resp = await window.WinRemote.apiFetch("/api/files/rename", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ path: item.path, new_name: newName }),
        });
        if (resp.ok) {
          window.WinRemote.showToast("已重命名");
          loadDir(currentPath);
        } else {
          const d = await resp.json();
          window.WinRemote.showToast(d.error || "重命名失败");
        }
      };
      actions.appendChild(renBtn);

      const delBtn = document.createElement("button");
      delBtn.className = "tool-btn";
      delBtn.textContent = "🗑️";
      delBtn.title = "删除";
      delBtn.onclick = async (e) => {
        e.stopPropagation();
        if (!confirm(`确定要删除「${item.name}」吗？此操作不可恢复。`)) return;
        const resp = await window.WinRemote.apiFetch("/api/files/delete", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ path: item.path }),
        });
        if (resp.ok) {
          window.WinRemote.showToast("已删除");
          loadDir(currentPath);
        } else {
          const d = await resp.json();
          window.WinRemote.showToast(d.error || "删除失败");
        }
      };
      actions.appendChild(delBtn);

      row.appendChild(main);
      row.appendChild(actions);
      container.appendChild(row);
    });
  }

  function downloadFile(path) {
    const token = window.WinRemote.state.sessionToken;
    const url = `/api/files/download?path=${encodeURIComponent(path)}&token=${encodeURIComponent(token)}`;
    const a = document.createElement("a");
    a.href = url;
    a.download = "";
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  function uploadFiles(fileList) {
    if (!fileList || !fileList.length) return;
    const formData = new FormData();
    for (const f of fileList) {
      formData.append("files", f, f.name);
    }

    const progBox = document.getElementById("upload-progress");
    const progBar = document.getElementById("upload-progress-bar");
    const progText = document.getElementById("upload-progress-text");
    progBox.classList.remove("hidden");
    progBar.style.width = "0%";
    progText.textContent = "正在上传...";

    const xhr = new XMLHttpRequest();
    xhr.open("POST", `/api/files/upload?dir=${encodeURIComponent(currentPath)}`);
    xhr.setRequestHeader("X-Session-Token", window.WinRemote.state.sessionToken);

    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        const pct = Math.round((e.loaded / e.total) * 100);
        progBar.style.width = pct + "%";
        progText.textContent = `上传中 ${pct}%`;
      }
    };

    xhr.onload = () => {
      progBox.classList.add("hidden");
      if (xhr.status >= 200 && xhr.status < 300) {
        window.WinRemote.showToast("文件上传完成");
        loadDir(currentPath);
      } else {
        window.WinRemote.showToast("上传失败");
      }
    };

    xhr.onerror = () => {
      progBox.classList.add("hidden");
      window.WinRemote.showToast("上传出错");
    };

    xhr.send(formData);
  }

  function init() {
    if (!initialized) {
      initialized = true;
      document.getElementById("btn-file-up").addEventListener("click", () => {
        if (parentPath) loadDir(parentPath);
      });
      document.getElementById("btn-file-refresh").addEventListener("click", () => {
        loadDir(currentPath);
      });
      document.getElementById("btn-file-mkdir").addEventListener("click", async () => {
        const name = prompt("新建文件夹名称：");
        if (!name) return;
        const resp = await window.WinRemote.apiFetch("/api/files/mkdir", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ dir: currentPath, name }),
        });
        if (resp.ok) {
          window.WinRemote.showToast("文件夹已创建");
          loadDir(currentPath);
        } else {
          const d = await resp.json();
          window.WinRemote.showToast(d.error || "创建失败");
        }
      });
      document.getElementById("file-upload-input").addEventListener("change", (e) => {
        uploadFiles(e.target.files);
        e.target.value = "";
      });
    }
    loadDrives();
  }

  return { init, loadDir };
})();
