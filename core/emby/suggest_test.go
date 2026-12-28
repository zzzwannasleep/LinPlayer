package emby

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
)

func TestCleanSuggestTitle(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{"庆余年", "庆余年"},
		{"庆余年第二季", "庆余年第二季"},
		{"庆余年第3季免费全集", "庆余年第3季"},
		{"流浪地球2免费", "流浪地球2"},
		{"甄嬛传76集全免费观看电视剧", "甄嬛传"},
		{"甄嬛传76集全爱奇艺免费", "甄嬛传"},
		{"肖申克的救赎电影完整版中文", "肖申克的救赎"},
		{"Interstellar", "Interstellar"},
		{"复仇者联盟4：终局之战", "复仇者联盟4：终局之战"},
		{"免费", "免费"},
	}
	for _, tc := range cases {
		if got := cleanSuggestTitle(tc.in); got != tc.want {
			t.Errorf("cleanSuggestTitle(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestSearchSuggest_ParseCleanDedupAndCache(t *testing.T) {
	defaultSuggestCache.clear()
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		if got := r.URL.Query().Get("key"); got != "qyn" {
			t.Errorf("unexpected key param: %q", got)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"code": "A00000",
			"data": []map[string]any{
				{"name": "庆余年"},
				{"name": "庆余年第二季"},
				{"name": "庆余年免费"},
				{"name": "庆余年第3季免费全集"},
				{"name": "请以你的名字呼唤我"},
			},
		})
	}))
	defer srv.Close()

	origBase := iqiyiSuggestBase
	iqiyiSuggestBase = srv.URL + "/?if=pcw&key="
	defer func() { iqiyiSuggestBase = origBase }()

	c := &Client{HTTP: srv.Client()}
	got := c.SearchSuggest(context.Background(), "qyn", 8)
	want := []string{"庆余年", "庆余年第二季", "庆余年第3季", "请以你的名字呼唤我"}
	if len(got) != len(want) {
		t.Fatalf("got %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("got[%d]=%q, want %q", i, got[i], want[i])
		}
	}

	// 二次调用相同词（含大小写差异）应命中缓存，不再请求上游
	got2 := c.SearchSuggest(context.Background(), "QYN", 2)
	if len(got2) != 2 || got2[0] != "庆余年" || got2[1] != "庆余年第二季" {
		t.Fatalf("cached limit slice mismatch: %v", got2)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 1 upstream hit due to cache, got %d", hits.Load())
	}
}

func TestSearchSuggest_EmptyAndUpstreamError(t *testing.T) {
	defaultSuggestCache.clear()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer srv.Close()

	origBase := iqiyiSuggestBase
	iqiyiSuggestBase = srv.URL + "/?if=pcw&key="
	defer func() { iqiyiSuggestBase = origBase }()

	c := &Client{HTTP: srv.Client()}
	if got := c.SearchSuggest(context.Background(), "   ", 8); len(got) != 0 {
		t.Fatalf("expected empty for blank query, got %v", got)
	}
	if got := c.SearchSuggest(context.Background(), "z", 8); len(got) != 0 {
		t.Fatalf("expected graceful empty slice on 503, got %v", got)
	}
}
