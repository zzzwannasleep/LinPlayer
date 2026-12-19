package datasource

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"sync"
	"testing"

	"linplayer/core/paths"
)

func TestFavorites_AtomicAndCorruptBackup(t *testing.T) {
	dir := t.TempDir()
	paths.SetRoot(dir)

	if err := saveFavs([]favEntry{{ServerID: "s1", Item: Item{"id": "m1", "name": "电影A"}, At: 100}}); err != nil {
		t.Fatalf("saveFavs 失败: %v", err)
	}
	got := loadFavs()
	if len(got) != 1 || got[0].Item.str("id") != "m1" {
		t.Fatalf("loadFavs 异常: %+v", got)
	}

	// 写入损坏 JSON 后读取，必须备份为 .bad.<ts> 并返回空
	if err := os.WriteFile(favFile(), []byte("not-json"), 0o644); err != nil {
		t.Fatal(err)
	}
	got = loadFavs()
	if len(got) != 0 {
		t.Fatalf("损坏后应返回空切片，实得: %+v", got)
	}
	assertHasBadBackup(t, dir, "source_favorites.json.bad.")
}

func TestSourceLinks_DedupAtomicAndCorruptBackup(t *testing.T) {
	dir := t.TempDir()
	paths.SetRoot(dir)
	ctx := context.Background()

	// 连续追加同向、反向、自环与空边
	calls := []map[string]any{
		{"from_server": "s1", "from_item": "a", "to_server": "s2", "to_item": "b"},
		{"from_server": "s1", "from_item": "a", "to_server": "s2", "to_item": "b"},
		{"from_server": "s2", "from_item": "b", "to_server": "s1", "to_item": "a"},
		{"from_server": "s1", "from_item": "a", "to_server": "s1", "to_item": "a"},
		{"from_server": "", "from_item": "", "to_server": "", "to_item": ""},
	}
	for _, args := range calls {
		if _, err := cmdLinkSwitch(ctx, 1, args); err != nil {
			t.Fatalf("cmdLinkSwitch 失败: %v", err)
		}
	}

	b, err := os.ReadFile(linkFile())
	if err != nil {
		t.Fatal(err)
	}
	var ls []link
	if err := json.Unmarshal(b, &ls); err != nil {
		t.Fatal(err)
	}
	if len(ls) != 1 {
		t.Fatalf("去重后应只保留 1 条换源边，实得 %d: %+v", len(ls), ls)
	}

	// 验证 mergeLinked 正确合并且取进度最远者
	e1 := HistoryEntry{ContinueEntry: ContinueEntry{ServerID: "s1", Ref: json.RawMessage(`{"item":{"id":"a"}}`), Position: 10, Duration: 100}}
	e2 := HistoryEntry{ContinueEntry: ContinueEntry{ServerID: "s2", Ref: json.RawMessage(`{"item":{"id":"b"}}`), Position: 45, Duration: 100}}
	merged := mergeLinked([]HistoryEntry{e1, e2})
	if len(merged) != 1 || merged[0].ServerID != "s2" {
		t.Fatalf("mergeLinked 应合并为进度更远的 s2，实得: %+v", merged)
	}

	// 损坏备份留痕
	if err := os.WriteFile(linkFile(), []byte("{bad"), 0o644); err != nil {
		t.Fatal(err)
	}
	merged = mergeLinked([]HistoryEntry{e1, e2})
	if len(merged) != 2 {
		t.Fatalf("链路损坏重置后应返回未合并的两条，实得: %+v", merged)
	}
	assertHasBadBackup(t, dir, "source_links.json.bad.")
}

func TestSourceLinks_ConcurrentReadWrite(t *testing.T) {
	dir := t.TempDir()
	paths.SetRoot(dir)
	ctx := context.Background()

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		i := i
		wg.Add(2)
		go func() {
			defer wg.Done()
			for j := 0; j < 10; j++ {
				_, _ = cmdLinkSwitch(ctx, 1, map[string]any{
					"from_server": "s1", "from_item": fmt.Sprintf("a%d", i),
					"to_server": "s2", "to_item": fmt.Sprintf("b%d", i),
				})
			}
		}()
		go func() {
			defer wg.Done()
			for j := 0; j < 10; j++ {
				_ = mergeLinked([]HistoryEntry{
					{ContinueEntry: ContinueEntry{ServerID: "s1", Ref: json.RawMessage(`{"item":{"id":"a0"}}`), Position: 1, Duration: 10}},
				})
			}
		}()
	}
	wg.Wait()

	favMu.Lock()
	ls := loadLinksLocked()
	favMu.Unlock()
	if len(ls) != 8 {
		t.Fatalf("并发去重写入后应恰好有 8 条边，实得 %d: %+v", len(ls), ls)
	}
}

func assertHasBadBackup(t *testing.T, dir, substr string) {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range entries {
		if strings.Contains(e.Name(), substr) {
			return
		}
	}
	t.Fatalf("未找到含 %q 的备份文件，目录内容: %v", substr, entries)
}
