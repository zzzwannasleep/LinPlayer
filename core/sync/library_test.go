package sync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"linplayer/core/config"
	"linplayer/core/paths"
)

// 开播提醒(D366):只提醒刚开播的、每集只提醒一次;按周放送的看今天是不是放送日、过没过放送时刻。
func TestDueEntries(t *testing.T) {
	now := time.Date(2026, 9, 20, 21, 0, 0, 0, time.Local) // 周日
	ptr := func(s string) *string { return &s }
	iptr := func(i int) *int { return &i }
	id := int64(9)
	entries := []CalendarEntry{
		{Title: "刚播", AirDate: ptr(now.Add(-time.Hour).Format(time.RFC3339)), TMDBID: &id, Season: iptr(1), Episode: iptr(3)},
		{Title: "前天播的", AirDate: ptr(now.Add(-48 * time.Hour).Format(time.RFC3339))},
		{Title: "还没播", AirDate: ptr(now.Add(time.Hour).Format(time.RFC3339))},
		{Title: "周日 20 点档", Weekday: iptr(7), BroadcastAt: ptr(time.Date(2026, 1, 4, 20, 0, 0, 0, time.Local).UTC().Format(time.RFC3339))},
		{Title: "周日 23 点档", Weekday: iptr(7), BroadcastAt: ptr(time.Date(2026, 1, 4, 23, 0, 0, 0, time.Local).UTC().Format(time.RFC3339))},
		{Title: "周一的", Weekday: iptr(1)},
	}
	seen := map[string]int64{}
	got := dueEntries(entries, now, 24*time.Hour, seen)
	names := map[string]bool{}
	for _, e := range got {
		names[e.Title] = true
	}
	if len(got) != 2 || !names["刚播"] || !names["周日 20 点档"] {
		t.Fatalf("应只提醒「刚播」和「周日 20 点档」,得到 %v", names)
	}
	if again := dueEntries(entries, now.Add(10*time.Minute), 24*time.Hour, seen); len(again) != 0 {
		t.Fatalf("同一集不该提醒第二次: %v", again)
	}
}

// 解锁凭据不落盘 = 用户每次开应用都得重输一遍订单号,而爱发电订单号是 20 多位。
// 这条链路没有报错通道:写失败时界面照样显示「已解锁」,下次启动才暴露。
func TestUnlockCalendar_凭据要落盘(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}

	unlockCalendar("202609201234567890")

	// 从磁盘重新读:只改内存里那份的话,用户重启后又是上锁状态
	c, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	if got := c.PrefsOf().CalendarUnlockOrder; got != "202609201234567890" {
		t.Fatalf("解锁凭据没落盘,读回来是 %q", got)
	}
}

// ★ 投递失败时绝不能把条目标记为已通知，否则会永久吞掉开播提醒。
func TestCalendarDueWithDeliver_失败不标记已通知(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	uid := "5566"
	if err := Save("bangumi", &Account{Service: "bangumi", AccessToken: "bgm-tok", UserID: &uid}); err != nil {
		t.Fatal(err)
	}

	now := time.Now()
	wd := int(now.Weekday())
	if wd == 0 {
		wd = 7
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v0/users/5566/collections":
			_, _ = w.Write([]byte(`{"total":1,"data":[{"subject_id":200}]}`))
		case "/calendar":
			_, _ = w.Write([]byte(fmt.Sprintf(`[{"weekday":{"id":%d},"items":[{"id":200,"name_cn":"测试番"}]}]`, wd)))
		default:
			w.WriteHeader(404)
		}
	}))
	defer srv.Close()
	defer setBangumiBaseForTest(srv.URL)()

	// 1) 损坏的 calendar_notified.json 应被备份为 .bad.<ts> 并从空表恢复
	if err := os.WriteFile(notifiedPath(), []byte("{bad-json"), 0o644); err != nil {
		t.Fatal(err)
	}

	// 2) 首次投递失败 → 返回错误且不写入已通知
	_, err := calendarDueWithDeliver(context.Background(), func(entries []CalendarEntry) error {
		if len(entries) != 1 || entries[0].Title != "测试番" {
			t.Fatalf("待投递条目不对: %+v", entries)
		}
		return errors.New("notify permission denied")
	})
	if err == nil {
		t.Fatal("投递失败应返回错误")
	}
	matches, _ := filepath.Glob(notifiedPath() + ".bad.*")
	if len(matches) == 0 {
		t.Fatal("损坏的 calendar_notified.json 应当被备份为 .bad.<ts>")
	}

	// 3) 再次调用投递成功 → 仍然能收到同一条提醒
	var delivered int
	due, err := calendarDueWithDeliver(context.Background(), func(entries []CalendarEntry) error {
		delivered = len(entries)
		return nil
	})
	if err != nil || delivered != 1 || len(due) != 1 {
		t.Fatalf("重试投递应成功发出 1 条提醒: due=%+v delivered=%d err=%v", due, delivered, err)
	}

	// 4) 第三次调用 → 已标记通知，不再重复发送
	due3, err := calendarDueWithDeliver(context.Background(), func(entries []CalendarEntry) error {
		t.Fatalf("已通知条目不应重复投递: %+v", entries)
		return nil
	})
	if err != nil || len(due3) != 0 {
		t.Fatalf("已通知条目应返回空: due=%+v err=%v", due3, err)
	}

	// 验证落盘 JSON 合法
	raw, err := os.ReadFile(notifiedPath())
	if err != nil {
		t.Fatal(err)
	}
	var nf notifiedFile
	if err := json.Unmarshal(raw, &nf); err != nil || !strings.Contains(string(raw), "bgm200@") {
		t.Fatalf("calendar_notified.json 内容异常: %s err=%v", string(raw), err)
	}
}
