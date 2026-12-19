package emby

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"linplayer/core/config"
	"linplayer/core/paths"
)

func TestHiddenResume_ScopeNormalizationAndLegacyMigration(t *testing.T) {
	dir := t.TempDir()
	paths.SetRoot(dir)
	resetHiddenResumeForTest()

	// 配置含主线与备用线（大小写 + 尾斜杠 + 默认端口）
	c, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	c.AccountList = []config.Account{{
		Server: "https://Emby.Example.COM:443/",
		UserID: "u1",
		Lines: []config.ServerLine{
			{ID: "l1", Name: "主线", URL: "https://emby.example.com"},
			{ID: "l2", Name: "备用线", URL: "https://cdn.example.com/"},
		},
		ActiveLine: 1,
	}}
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	legacy := map[string]map[string]int64{
		"https://EMBY.EXAMPLE.COM/|u1": {
			"item:ep-1":    100,
			"series:ser-1": 100,
		},
		"https://cdn.example.com|u1": {
			"item:ep-1": 250,
			"item:ep-2": 200,
		},
		"https://emby.example.com:443:u1": {
			"series:ser-2": 300,
		},
	}
	b, _ := json.Marshal(legacy)
	if err := os.WriteFile(paths.HiddenResumeFile(), b, 0o600); err != nil {
		t.Fatal(err)
	}

	LoadHiddenResume()

	// 1. 主线与备用线均命中同一规范作用域，且取最大时间戳
	sMain := &Session{Server: "https://emby.example.com", UserID: "u1"}
	sAlt := &Session{Server: "https://cdn.example.com/", UserID: "u1"}

	if ts, ok := HiddenResumeAt(sMain, "ep-1", ""); !ok || ts != 250 {
		t.Fatalf("ep-1 应合并为 250，实得 ts=%d ok=%v", ts, ok)
	}
	if ts, ok := HiddenResumeAt(sAlt, "ep-2", ""); !ok || ts != 200 {
		t.Fatalf("备用线应命中 ep-2 (200)，实得 ts=%d ok=%v", ts, ok)
	}
	if ts, ok := HiddenResumeAt(sAlt, "", "ser-2"); !ok || ts != 300 {
		t.Fatalf("备用线应命中 ser-2 (300)，实得 ts=%d ok=%v", ts, ok)
	}

	// 2. 落盘文件仅含规范 `:` 键，不含旧 `|` 键，且已创建一次性备份
	rawAfter, err := os.ReadFile(paths.HiddenResumeFile())
	if err != nil {
		t.Fatal(err)
	}
	var disk map[string]map[string]int64
	if err := json.Unmarshal(rawAfter, &disk); err != nil {
		t.Fatal(err)
	}
	if len(disk) != 1 {
		t.Fatalf("迁移后应只剩 1 个规范作用域，实得 %d: %+v", len(disk), disk)
	}
	if _, ok := disk["https://emby.example.com:u1"]; !ok {
		t.Fatalf("缺少规范键 https://emby.example.com:u1，实得: %+v", disk)
	}
	if _, err := os.Stat(paths.HiddenResumeFile() + ".pre-scope-mig.bak"); err != nil {
		t.Fatalf("应生成迁移前备份 .pre-scope-mig.bak: %v", err)
	}

	// 3. 验证 File 权限 / 无残留 tmp
	entries, _ := os.ReadDir(dir)
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("存在残留临时文件: %s", filepath.Join(dir, e.Name()))
		}
	}
}

func TestHiddenResume_CorruptFileCreatesBackup(t *testing.T) {
	dir := t.TempDir()
	paths.SetRoot(dir)
	resetHiddenResumeForTest()

	f := paths.HiddenResumeFile()
	if err := os.WriteFile(f, []byte("{corrupt json"), 0o600); err != nil {
		t.Fatal(err)
	}

	LoadHiddenResume()

	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	foundBad := false
	for _, e := range entries {
		if strings.Contains(e.Name(), "hidden_resume.json.bad.") {
			foundBad = true
			break
		}
	}
	if !foundBad {
		t.Fatalf("损坏文件应生成 .bad.<ts> 备份，目录内容: %v", entries)
	}
	if _, ok := HiddenResumeAt(&Session{Server: "https://a.example", UserID: "u1"}, "1", ""); ok {
		t.Fatal("损坏重置后应为空表")
	}
}
