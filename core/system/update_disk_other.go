//go:build !windows

package system

import (
	"os"
	"path/filepath"
	"syscall"
)

// diskFreeBytes 返回 dir 所在分区对当前用户可用的字节数。
// 若 dir 尚不存在，则逐级向上查找最近的已存在父目录。
func diskFreeBytes(dir string) (uint64, error) {
	target := nearestExistingDir(dir)
	var st syscall.Statfs_t
	if err := syscall.Statfs(target, &st); err != nil {
		return 0, err
	}
	return st.Bavail * uint64(st.Bsize), nil
}

func nearestExistingDir(dir string) string {
	cur := filepath.Clean(dir)
	for {
		if fi, err := os.Stat(cur); err == nil && fi.IsDir() {
			return cur
		}
		parent := filepath.Dir(cur)
		if parent == cur {
			return cur
		}
		cur = parent
	}
}
