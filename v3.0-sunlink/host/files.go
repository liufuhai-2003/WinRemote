package main

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"unsafe"
)

var (
	modKernel32          = syscall.NewLazyDLL("kernel32.dll")
	procGetLogicalDrives = modKernel32.NewProc("GetLogicalDrives")
	procGetDiskFreeExW   = modKernel32.NewProc("GetDiskFreeSpaceExW")
)

type DriveInfo struct {
	Path  string `json:"path"`
	Label string `json:"label"`
	Total uint64 `json:"total"`
	Free  uint64 `json:"free"`
}

type FileEntry struct {
	Name  string `json:"name"`
	Path  string `json:"path"`
	IsDir bool   `json:"is_dir"`
	Size  int64  `json:"size"`
	Mtime int64  `json:"mtime"`
}

func ListDrives() []DriveInfo {
	mask, _, _ := procGetLogicalDrives.Call()
	var drives []DriveInfo
	for i := 0; i < 26; i++ {
		if (mask & (1 << uint(i))) == 0 {
			continue
		}
		letter := fmt.Sprintf("%c:", 'A'+i)
		root := letter + `\`
		var freeAvail, totalBytes, totalFree uint64
		rootPtr, _ := syscall.UTF16PtrFromString(root)
		_, _, _ = procGetDiskFreeExW.Call(
			uintptr(unsafe.Pointer(rootPtr)),
			uintptr(unsafe.Pointer(&freeAvail)),
			uintptr(unsafe.Pointer(&totalBytes)),
			uintptr(unsafe.Pointer(&totalFree)),
		)
		drives = append(drives, DriveInfo{
			Path:  root,
			Label: letter,
			Total: totalBytes,
			Free:  freeAvail,
		})
	}
	return drives
}

func ListDirectory(pathStr string) (map[string]any, error) {
	if strings.TrimSpace(pathStr) == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			pathStr = `C:\`
		} else {
			pathStr = home
		}
	}
	clean := filepath.Clean(pathStr)
	entries, err := os.ReadDir(clean)
	if err != nil {
		return nil, err
	}

	items := make([]FileEntry, 0, len(entries))
	for _, e := range entries {
		info, err := e.Info()
		if err != nil {
			continue
		}
		isDir := e.IsDir()
		var sz int64
		if !isDir {
			sz = info.Size()
		}
		items = append(items, FileEntry{
			Name:  e.Name(),
			Path:  filepath.Join(clean, e.Name()),
			IsDir: isDir,
			Size:  sz,
			Mtime: info.ModTime().Unix(),
		})
	}

	sort.Slice(items, func(i, j int) bool {
		if items[i].IsDir != items[j].IsDir {
			return items[i].IsDir
		}
		return strings.ToLower(items[i].Name) < strings.ToLower(items[j].Name)
	})

	parent := filepath.Dir(clean)
	if parent == clean {
		parent = ""
	}
	return map[string]any{
		"path":   clean,
		"parent": parent,
		"items":  items,
	}, nil
}

func MakeDir(parentDir, name string) (string, error) {
	clean := strings.TrimSpace(strings.NewReplacer("/", "", `\`, "").Replace(name))
	if clean == "" || clean == "." || clean == ".." {
		return "", fmt.Errorf("无效的文件夹名称")
	}
	target := filepath.Join(parentDir, clean)
	if err := os.Mkdir(target, 0755); err != nil {
		return "", err
	}
	return target, nil
}

func RenameItem(pathStr, newName string) (string, error) {
	clean := strings.TrimSpace(strings.NewReplacer("/", "", `\`, "").Replace(newName))
	if clean == "" || clean == "." || clean == ".." {
		return "", fmt.Errorf("无效的新名称")
	}
	dst := filepath.Join(filepath.Dir(pathStr), clean)
	if err := os.Rename(pathStr, dst); err != nil {
		return "", err
	}
	return dst, nil
}

func DeleteItem(pathStr string) error {
	clean := filepath.Clean(pathStr)
	if filepath.Dir(clean) == clean {
		return fmt.Errorf("不能删除磁盘根目录")
	}
	return os.RemoveAll(clean)
}
