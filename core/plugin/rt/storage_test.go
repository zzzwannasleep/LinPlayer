package rt

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"linplayer/core/paths"
)

func TestKVStore_CorruptBackupDoesNotOverwrite(t *testing.T) {
	dir := t.TempDir()
	kvPath := filepath.Join(dir, "kv.json")

	// 第一次写坏文件并打开
	if err := os.WriteFile(kvPath, []byte("{bad-1"), 0o600); err != nil {
		t.Fatal(err)
	}
	s1, err := openKV(dir)
	if err != nil {
		t.Fatalf("第一次打开损坏 kv.json 不应失败: %v", err)
	}
	s1.Close()

	// 第二次再写坏文件并打开
	if err := os.WriteFile(kvPath, []byte("{bad-2"), 0o600); err != nil {
		t.Fatal(err)
	}
	s2, err := openKV(dir)
	if err != nil {
		t.Fatalf("第二次打开损坏 kv.json 不应失败: %v", err)
	}
	s2.Close()

	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	baks := []string{}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "kv.json.bad.") {
			baks = append(baks, e.Name())
		}
	}
	if len(baks) != 2 {
		t.Fatalf("期望保留 2 份独立的 .bad.<ts> 备份，实际: %v", baks)
	}
}

func TestKVStore_FlushKeepsDirtyOnWriteFailure(t *testing.T) {
	dir := t.TempDir()
	s, err := openKV(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	// 人为把目标 kv.json 位置占用为目录，制造 writeFileAtomic 失败
	if err := os.Mkdir(s.path, 0o755); err != nil {
		t.Fatal(err)
	}
	s.Set("k", json.RawMessage(`"v"`))
	if err := s.Flush(); err == nil {
		t.Fatal("写盘受阻时 Flush() 必须返回错误")
	}
	s.mu.Lock()
	stillDirty := s.dirty
	s.mu.Unlock()
	if !stillDirty {
		t.Fatal("写盘失败后 dirty 必须保持 true，不能静默清零")
	}

	// 恢复目录占用后调用 FlushAll，应落盘成功并清 dirty
	if err := os.Remove(s.path); err != nil {
		t.Fatal(err)
	}
	if err := FlushAll(); err != nil {
		t.Fatalf("恢复后 FlushAll() 失败: %v", err)
	}
	s.mu.Lock()
	afterDirty := s.dirty
	s.mu.Unlock()
	if afterDirty {
		t.Fatal("FlushAll() 成功后 dirty 应当为 false")
	}
	b, err := os.ReadFile(s.path)
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != `{"k":"v"}` {
		t.Fatalf("落盘内容不符，期望 {\"k\":\"v\"}，实际 %s", string(b))
	}
}

func TestSecrets_CorruptBackupAndRecover(t *testing.T) {
	paths.SetRoot(t.TempDir())
	// 重置缓存主密钥以隔离测试目录
	keyMu.Lock()
	keyLoaded = false
	keyVal = nil
	keyErr = nil
	keyMu.Unlock()

	dir := t.TempDir()
	secPath := filepath.Join(dir, "secrets.bin")
	if err := os.WriteFile(secPath, []byte("not-valid-ciphertext"), 0o600); err != nil {
		t.Fatal(err)
	}
	s, err := loadSecrets(secPath)
	if err != nil {
		t.Fatalf("损坏密钥区应备份重建而不阻断启动: %v", err)
	}

	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	foundBak := false
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "secrets.bin.bad.") {
			foundBak = true
			break
		}
	}
	if !foundBak {
		t.Fatal("损坏的 secrets.bin 未生成 .bad.<ts> 备份")
	}

	if err := s.Set("api_key", "secret-123"); err != nil {
		t.Fatalf("重建后写入密钥失败: %v", err)
	}
	s2, err := loadSecrets(secPath)
	if err != nil {
		t.Fatalf("重读新密钥区失败: %v", err)
	}
	if v, ok := s2.Get("api_key"); !ok || v != "secret-123" {
		t.Fatalf("读取回写密钥不符: got (%q, %v)", v, ok)
	}
}
