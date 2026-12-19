// Package fsx 提供跨平台原子落盘与损坏文件备份原语。
package fsx

import (
	"errors"
	"fmt"
	"hash/fnv"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	maxCorruptBackups   = 5
	winRenameMaxRetries = 5
	pathLockShards      = 64
)

var (
	backupMu  sync.Mutex
	pathLocks [pathLockShards]sync.Mutex
)

func lockForPath(path string) *sync.Mutex {
	cleaned := filepath.Clean(path)
	if runtime.GOOS == "windows" {
		cleaned = strings.ToLower(cleaned)
	}
	h := fnv.New32a()
	_, _ = h.Write([]byte(cleaned))
	return &pathLocks[h.Sum32()%pathLockShards]
}

// WriteFileAtomic 严格原子写入文件：
//  1. 自动创建父目录 (0o755)
//  2. 在同目录通过 os.CreateTemp 生成唯一临时文件 ".tmp-<base>-*"，避免并发写撞名
//  3. 显式设置文件权限（perm != 0 时）
//  4. 写入完整字节后执行 f.Sync() 并关闭文件
//  5. os.Rename 原子替换目标（Windows 下对杀软/句柄瞬时占用执行最多 5 次短退避重试）
//  6. 非 Windows 平台尽力同步父目录（忽略文件系统不支持等错误）
//  7. 若中途失败，defer 自动清理残留临时文件
func WriteFileAtomic(path string, data []byte, perm os.FileMode) error {
	if strings.TrimSpace(path) == "" {
		return errors.New("fsx: 目标路径为空")
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	base := filepath.Base(path)
	tmp, err := os.CreateTemp(dir, ".tmp-"+base+"-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	committed := false
	defer func() {
		if !committed {
			_ = os.Remove(tmpName)
		}
	}()

	if perm != 0 {
		if err := tmp.Chmod(perm); err != nil {
			_ = tmp.Close()
			return err
		}
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	pl := lockForPath(path)
	pl.Lock()
	err = renameWithRetry(tmpName, path)
	pl.Unlock()
	if err != nil {
		return err
	}
	committed = true
	syncDir(dir)
	return nil
}

// BackupCorruptFile 将损坏的文件重命名为 <path>.bad.<unixms>（若同名已存在则追加序号后缀），
// 绝不覆盖既有 .bad 备份文件，并自动保留最近 5 份 .bad.* 备份。
func BackupCorruptFile(path string) (string, error) {
	if strings.TrimSpace(path) == "" {
		return "", errors.New("fsx: 备份源路径为空")
	}
	backupMu.Lock()
	defer backupMu.Unlock()

	if _, err := os.Lstat(path); err != nil {
		return "", err
	}

	ts := time.Now().UnixMilli()
	var dst string
	for seq := 0; ; seq++ {
		if seq == 0 {
			dst = fmt.Sprintf("%s.bad.%d", path, ts)
		} else {
			dst = fmt.Sprintf("%s.bad.%d.%d", path, ts, seq)
		}
		_, err := os.Lstat(dst)
		if errors.Is(err, os.ErrNotExist) {
			break
		}
		if err != nil {
			return "", err
		}
	}

	if err := renameWithRetry(path, dst); err != nil {
		return "", err
	}
	syncDir(filepath.Dir(path))
	pruneCorruptBackups(path, maxCorruptBackups)
	return dst, nil
}

func renameWithRetry(src, dst string) error {
	var err error
	delay := 15 * time.Millisecond
	for attempt := 0; attempt < winRenameMaxRetries; attempt++ {
		err = os.Rename(src, dst)
		if err == nil {
			return nil
		}
		if runtime.GOOS != "windows" || !isTransientWinRenameErr(err) || attempt == winRenameMaxRetries-1 {
			return err
		}
		time.Sleep(delay)
		delay *= 2
	}
	return err
}

func isTransientWinRenameErr(err error) bool {
	if runtime.GOOS != "windows" {
		return false
	}
	if errors.Is(err, os.ErrPermission) {
		return true
	}
	var errno syscall.Errno
	if errors.As(err, &errno) {
		// ERROR_ACCESS_DENIED (5), ERROR_SHARING_VIOLATION (32), ERROR_LOCK_VIOLATION (33)
		return errno == 5 || errno == 32 || errno == 33
	}
	return false
}

func syncDir(dir string) {
	if runtime.GOOS == "windows" {
		return
	}
	d, err := os.Open(dir)
	if err != nil {
		return
	}
	_ = d.Sync()
	_ = d.Close()
}

type badEntry struct {
	name string
	ts   int64
	seq  int
}

func pruneCorruptBackups(path string, keep int) {
	if keep <= 0 {
		return
	}
	dir := filepath.Dir(path)
	prefix := filepath.Base(path) + ".bad."
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	var list []badEntry
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		if !strings.HasPrefix(name, prefix) {
			continue
		}
		suffix := strings.TrimPrefix(name, prefix)
		ts, seq, ok := parseBadSuffix(suffix)
		if !ok {
			continue
		}
		list = append(list, badEntry{name: name, ts: ts, seq: seq})
	}
	if len(list) <= keep {
		return
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].ts != list[j].ts {
			return list[i].ts > list[j].ts
		}
		return list[i].seq > list[j].seq
	})
	for _, old := range list[keep:] {
		_ = os.Remove(filepath.Join(dir, old.name))
	}
}

func parseBadSuffix(s string) (ts int64, seq int, ok bool) {
	if s == "" {
		return 0, 0, false
	}
	if i := strings.IndexByte(s, '.'); i >= 0 {
		tsVal, err := strconv.ParseInt(s[:i], 10, 64)
		if err != nil {
			return 0, 0, false
		}
		seqVal, err := strconv.Atoi(s[i+1:])
		if err != nil {
			return 0, 0, false
		}
		return tsVal, seqVal, true
	}
	tsVal, err := strconv.ParseInt(s, 10, 64)
	if err != nil {
		return 0, 0, false
	}
	return tsVal, 0, true
}
