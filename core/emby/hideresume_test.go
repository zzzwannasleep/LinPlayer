package emby

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"linplayer/core/paths"
)

// 「取消观看记录」只能打 HideFromResume。误打成 PlayedItems 的话,
// 用户说的「不想看也不想标已看」就变成了标已看。
func Test取消观看记录_只藏不标已看(t *testing.T) {
	paths.SetRoot(t.TempDir())
	resetHiddenResumeForTest()

	var method, path, query string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		method, path, query = r.Method, r.URL.Path, r.URL.RawQuery
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	s := &Session{Server: srv.URL, UserID: "u1"}
	if err := NewClient("test").HideResume(context.Background(), s, "it-9", true); err != nil {
		t.Fatalf("出错:%v", err)
	}
	if method != http.MethodPost || path != "/Users/u1/Items/it-9/HideFromResume" || query != "Hide=true" {
		t.Fatalf("端点不对:%s %s?%s", method, path, query)
	}
	_ = NewClient("test").HideResume(context.Background(), s, "it-9", false)
	if query != "Hide=false" {
		t.Fatalf("放回去要带 Hide=false:%s", query)
	}
}

func Test取消观看记录_连带隐藏剧集NextUp且重播恢复(t *testing.T) {
	paths.SetRoot(t.TempDir())
	resetHiddenResumeForTest()

	var hiddenPaths []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/Users/u1/Items/Resume":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Items": []map[string]any{
					{"Id": "ep-1", "Name": "第1集", "Type": "Episode", "SeriesId": "ser-1", "SeriesName": "剧A"},
					{"Id": "mv-1", "Name": "电影B", "Type": "Movie"},
				},
			})
		case r.URL.Path == "/Shows/NextUp":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Items": []map[string]any{
					{"Id": "ep-2", "Name": "第2集", "Type": "Episode", "SeriesId": "ser-1", "SeriesName": "剧A"},
					{"Id": "ep-9", "Name": "第1集", "Type": "Episode", "SeriesId": "ser-2", "SeriesName": "剧C"},
				},
			})
		case r.Method == http.MethodPost && len(r.URL.Path) > 0:
			hiddenPaths = append(hiddenPaths, r.URL.Path+"?"+r.URL.RawQuery)
			w.WriteHeader(http.StatusOK)
		default:
			w.WriteHeader(http.StatusOK)
		}
	}))
	defer srv.Close()

	c := NewClient("test")
	s := &Session{Server: srv.URL, UserID: "u1"}

	// 先拉一次，让核心层记住 ep-1 -> ser-1
	res, err := c.Resume(context.Background(), s, 20)
	if err != nil || len(res) != 2 {
		t.Fatalf("初始 Resume 异常: %v %+v", err, res)
	}

	// 只传 ep-1（模拟旧端不传 series_id），应同时对 ep-1 与 ser-1 打 HideFromResume，且从 Resume 和 NextUp 彻底移除
	if err := c.HideResume(context.Background(), s, "ep-1", true); err != nil {
		t.Fatalf("HideResume 失败: %v", err)
	}
	if len(hiddenPaths) != 2 ||
		hiddenPaths[0] != "/Users/u1/Items/ep-1/HideFromResume?Hide=true" ||
		hiddenPaths[1] != "/Users/u1/Items/ser-1/HideFromResume?Hide=true" {
		t.Fatalf("期望同时隐藏单集与剧集，实际请求: %v", hiddenPaths)
	}

	resAfter, _ := c.Resume(context.Background(), s, 20)
	if len(resAfter) != 1 || resAfter[0].ID != "mv-1" {
		t.Fatalf("ep-1 应已从 Resume 移除，实际: %+v", resAfter)
	}
	nextAfter, _ := c.NextUp(context.Background(), s, 20)
	if len(nextAfter) != 1 || nextAfter[0].ID != "ep-9" {
		t.Fatalf("ser-1 的下一集 ep-2 也应从 NextUp 移除，避免跑到合并列表末尾，实际: %+v", nextAfter)
	}

	// 重新起播 ep-1 后，应自动解除隐藏
	if err := c.ReportStart(context.Background(), s, &PlaybackTarget{ItemID: "ep-1", PlaySessionID: "ps1", PlayMethod: "DirectStream"}, 10); err != nil {
		t.Fatalf("ReportStart 失败: %v", err)
	}
	resReplay, _ := c.Resume(context.Background(), s, 20)
	if len(resReplay) != 2 {
		t.Fatalf("重播后应自动恢复显示，实际: %+v", resReplay)
	}
}
