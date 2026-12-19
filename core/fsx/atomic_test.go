package fsx

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestWriteFileAtomic_CreatesParentAndNoTempLeft(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "nested", "sub")
	p := filepath.Join(dir, "data.json")
	want := []byte(`{"ok":true}`)

	if err := WriteFileAtomic(p, want, 0o600); err != nil {
		t.Fatalf("WriteFileAtomic 失败: %v", err)
	}
	got, err := os.ReadFile(p)
	if err != nil {
		t.Fatalf("读取目标文件失败: %v", err)
	}
	if string(got) != string(want) {
		t.Fatalf("内容不一致: want=%q got=%q", want, got)
	}
	if runtime.GOOS != "windows" {
		st, err := os.Stat(p)
		if err != nil {
			t.Fatal(err)
		}
		if st.Mode().Perm() != 0o600 {
			t.Fatalf("权限不一致: want=0600 got=%o", st.Mode().Perm())
		}
	}
	ents, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("残留临时文件: %s", e.Name())
		}
	}
}

func TestWriteFileAtomic_EmptyPathErrors(t *testing.T) {
	if err := WriteFileAtomic("   ", []byte("x"), 0o644); err == nil {
		t.Fatal("空路径应当报错")
	}
}

func TestWriteFileAtomic_NoZeroByteDuringOverwrite(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "state.json")
	initPayload := []byte(`{"seq":0,"pad":"` + strings.Repeat("a", 4096) + `"}`)
	if err := WriteFileAtomic(p, initPayload, 0o644); err != nil {
		t.Fatal(err)
	}

	var done atomic.Bool
	var readCount atomic.Int64
	var readErr atomic.Value
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for !done.Load() {
			b, err := os.ReadFile(p)
			if err != nil {
				// Windows 上 rename 极端瞬间可能出现短暂共享冲突，仅校验已读到的内容
				if runtime.GOOS == "windows" {
					time.Sleep(time.Millisecond)
					continue
				}
				readErr.Store(fmt.Errorf("读取失败: %w", err))
				return
			}
			if len(b) == 0 {
				readErr.Store(fmt.Errorf("观测到 0 字节文件"))
				return
			}
			var v struct {
				Seq int    `json:"seq"`
				Pad string `json:"pad"`
			}
			if err := json.Unmarshal(b, &v); err != nil {
				readErr.Store(fmt.Errorf("观测到损坏 JSON (len=%d): %w", len(b), err))
				return
			}
			if len(v.Pad) != 4096 {
				readErr.Store(fmt.Errorf("观测到截断内容 padLen=%d", len(v.Pad)))
				return
			}
			readCount.Add(1)
			if runtime.GOOS == "windows" {
				// Go os.ReadFile 在 Windows 下不带 FILE_SHARE_DELETE，极密空转会持续挡住 MoveFileExW
				time.Sleep(time.Millisecond)
			}
		}
	}()

	pad := strings.Repeat("b", 4096)
	for i := 1; i <= 80; i++ {
		payload := []byte(fmt.Sprintf(`{"seq":%d,"pad":"%s"}`, i, pad))
		if err := WriteFileAtomic(p, payload, 0o644); err != nil {
			done.Store(true)
			wg.Wait()
			t.Fatalf("第 %d 次原子写失败: %v", i, err)
		}
	}
	done.Store(true)
	wg.Wait()
	if v := readErr.Load(); v != nil {
		t.Fatal(v.(error))
	}
	if readCount.Load() == 0 {
		t.Fatal("并发读取次数为 0，测试未覆盖到并发读")
	}
}

func TestWriteFileAtomic_ConcurrentSamePathNoConflict(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "concurrent.json")

	const workers = 16
	const iters = 10
	var wg sync.WaitGroup
	errCh := make(chan error, workers*iters)

	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; i < iters; i++ {
				payload := []byte(fmt.Sprintf(`{"worker":%d,"iter":%d,"body":"%s"}`, id, i, strings.Repeat("x", 512)))
				if err := WriteFileAtomic(p, payload, 0o600); err != nil {
					errCh <- err
					return
				}
			}
		}(w)
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("并发写失败: %v", err)
	}

	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	if len(b) == 0 || !json.Valid(b) {
		t.Fatalf("最终文件非法或为空 (len=%d)", len(b))
	}
	ents, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("并发写后残留临时文件: %s", e.Name())
		}
	}
}

func TestBackupCorruptFile_ConsecutiveUniqueAndNoOverwrite(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "history.json")

	seen := map[string]string{}
	for i := 1; i <= 3; i++ {
		content := fmt.Sprintf("{corrupt-%d", i)
		if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
		bak, err := BackupCorruptFile(p)
		if err != nil {
			t.Fatalf("第 %d 次 BackupCorruptFile 失败: %v", i, err)
		}
		if !strings.HasPrefix(bak, p+".bad.") {
			t.Fatalf("备份文件名不符合约定: %s", bak)
		}
		if _, dup := seen[bak]; dup {
			t.Fatalf("连续损坏覆盖了旧备份路径: %s", bak)
		}
		seen[bak] = content
		if _, err := os.Stat(p); !os.IsNotExist(err) {
			t.Fatalf("原损坏文件未被移走: %v", err)
		}
	}

	for bak, want := range seen {
		got, err := os.ReadFile(bak)
		if err != nil {
			t.Fatalf("读取备份 %s 失败: %v", bak, err)
		}
		if string(got) != want {
			t.Fatalf("备份 %s 内容被覆盖: want=%q got=%q", bak, want, got)
		}
	}
}

func TestBackupCorruptFile_PrunesKeepingLatest5(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "kv.json")

	var baks []string
	for i := 1; i <= 7; i++ {
		if err := os.WriteFile(p, []byte(fmt.Sprintf("{bad-%d", i)), 0o600); err != nil {
			t.Fatal(err)
		}
		bak, err := BackupCorruptFile(p)
		if err != nil {
			t.Fatal(err)
		}
		baks = append(baks, bak)
	}

	ents, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	count := 0
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), "kv.json.bad.") {
			count++
		}
	}
	if count != maxCorruptBackups {
		t.Fatalf("应只保留最新 %d 份备份，实得 %d", maxCorruptBackups, count)
	}
	// 最新的那份必须还在
	last := baks[len(baks)-1]
	if _, err := os.Stat(last); err != nil {
		t.Fatalf("最新备份 %s 不应被清理: %v", last, err)
	}
}

func TestBackupCorruptFile_MissingFile(t *testing.T) {
	p := filepath.Join(t.TempDir(), "missing.json")
	if _, err := BackupCorruptFile(p); err == nil {
		t.Fatal("源文件不存在时应当报错")
	}
}
