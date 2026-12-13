package uhd

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"linplayer/core/emby"
	"linplayer/core/paths"
)

func TestClientAuthAndStreamingAdapter(t *testing.T) {
	const testToken = "uhd_test_raw_token_001"
	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/api/v1/stream/login":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": map[string]any{
					"token":      testToken,
					"expires_at": "2026-12-31T23:59:59Z",
				},
			})
			return
		case r.Method == http.MethodPost && r.URL.Path == "/api/v1/stream/login/code":
			var body map[string]string
			_ = json.NewDecoder(r.Body).Decode(&body)
			if body["code"] != "04281753" {
				w.WriteHeader(400)
				_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "msg": "bad code"})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok":   true,
				"data": map[string]any{"token": testToken, "expires_at": "2026-12-31T23:59:59Z"},
			})
			return
		}

		// 所有已认证接口必须收到裸 Authorization（不能有 Bearer 前缀）
		auth := r.Header.Get("Authorization")
		if auth != testToken {
			w.WriteHeader(401)
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "msg": "unauthorized"})
			return
		}

		switch r.URL.Path {
		case "/api/v1/stream/playback/domains":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": []map[string]any{
					{"id": "dom-1", "name": "香港线路", "domain": srv.URL, "sort_order": 1},
				},
			})
		case "/api/v1/stream/playback/domains/dom-1/resolve":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok":   true,
				"data": map[string]any{"domain": srv.URL},
			})
		case "/api/v1/stream/library/collections":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": map[string]any{
					"items": []map[string]any{
						{"id": "col-1", "name": "4K 电影", "media_type": "movie", "poster_url": "/img/col1.webp", "item_count": 42},
					},
				},
			})
		case "/api/v1/stream/movies/mov-1":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": map[string]any{
					"id": "mov-1", "type": "movie", "title": "测试电影", "release_year": 2026,
					"rating": 86, "duration": 7200, "version_count": 1,
					"poster_url": "/img/m1.jpg", "fanart_url": "/img/m1_bg.jpg",
					"genres":     []map[string]any{{"id": 18, "name": "剧情", "slugs": []string{"drama"}}},
					"user_state": map[string]any{"played": false, "favorite": true, "position_ms": 120000, "progress_pct": 1.6},
				},
			})
		case "/api/v1/stream/media/mov-1/credits":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok":   true,
				"data": map[string]any{"items": []any{}, "next_cursor": nil},
			})
		case "/api/v1/stream/movies/mov-1/assets":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": map[string]any{
					"videos": []map[string]any{
						{
							"asset_id": "ast-1", "media_id": "mov-1", "name": "test.mkv", "display_name": "4K DV",
							"container": "mkv", "duration": 7200, "file_size": 10737418240, "bit_rate": 20000000,
							"width": 3840, "height": 2160, "resolution": 2160, "encoding": "hevc",
							"frame_rate": "24000/1001", "video_range": "HDR",
							"dolby_vision": map[string]any{"profile": 8, "rpu_present": true, "el_present": false, "bl_present": true},
							"audio_tracks": []map[string]any{
								{"index": 1, "language": "zh", "codec_name": "eac3", "channels": 6, "is_default": true},
							},
							"subtitle_tracks": []any{},
							"play_url":        "/play/video/ast-1",
							"download_url":    "/download/video/ast-1",
						},
					},
					"subtitles": []map[string]any{
						{
							"asset_id": "sub-1", "media_id": "mov-1", "languages": []string{"zh-Hans"},
							"display_name": "简体中文", "name": "zh.ass", "format": "ass",
							"play_url": "/play/subtitle/sub-1", "download_url": "/download/subtitle/sub-1",
						},
					},
				},
			})
		case "/api/v2/team":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok": true,
				"data": map[string]any{
					"expires_at": "2027-01-01T00:00:00Z", "member_count": 3, "member_limit": 10,
					"traffic_limit_bytes": 1099511627776, "traffic_used_bytes": 107374182400, "renew_day": 1,
					"settings": map[string]any{"active_video_delivery_limit": 4, "allow_download": true},
				},
			})
		default:
			w.WriteHeader(404)
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "msg": "not found"})
		}
	}))
	defer srv.Close()

	c := &Client{httpClient: srv.Client()}
	ctx := context.Background()

	// 1. 密码登录 & 8 位登录码（保留前导 0）
	lr, err := c.Login(ctx, srv.URL, "alice", "secret")
	if err != nil || lr.Token != testToken {
		t.Fatalf("login failed: %v", err)
	}
	lr2, err := c.LoginCode(ctx, srv.URL, "04281753")
	if err != nil || lr2.Token != testToken {
		t.Fatalf("loginCode failed: %v", err)
	}

	// 2. 浏览器授权 URL（支持留空自动使用官方默认入口）
	defBase, err := NormBase("")
	if err != nil || defBase != DefaultBaseURL {
		t.Fatalf("NormBase empty unexpected: %s err=%v", defBase, err)
	}
	defAuthURL, _, err := BuildAuthorizeURL("", "", "")
	if err != nil || !strings.HasPrefix(defAuthURL, DefaultBaseURL+"/authorize?") {
		t.Fatalf("default BuildAuthorizeURL invalid: url=%s err=%v", defAuthURL, err)
	}
	authURL, state, err := BuildAuthorizeURL(srv.URL, "uhdnow://linplayer/auth", "LinPlayer")
	if err != nil || !strings.Contains(authURL, "/authorize?") || len(state) < 32 {
		t.Fatalf("BuildAuthorizeURL invalid: url=%s state=%s err=%v", authURL, state, err)
	}

	// 3. Emby 适配层验证（Views / Detail / MediaVersions / ResolveStream）
	ad := &Adapter{client: c, meta: map[string]itemMeta{}, cursors: map[string]map[int]string{}, genreNames: map[string][]string{}}
	sess := &emby.Session{Server: srv.URL, Token: testToken, UserID: "u1", SourceKind: "uhd"}

	views, err := ad.Views(ctx, sess)
	if err != nil || len(views) != 1 || views[0].PosterURL != srv.URL+"/img/col1.webp" {
		t.Fatalf("Views unexpected: %+v err=%v", views, err)
	}
	det, err := ad.Detail(ctx, sess, "mov-1", false)
	if err != nil || det.Name != "测试电影" || !det.IsFavorite || det.Rating == nil || *det.Rating != 8.6 {
		t.Fatalf("Detail unexpected: %+v err=%v", det, err)
	}
	vers, err := ad.MediaVersions(ctx, sess, "mov-1", "")
	if err != nil || len(vers) != 1 || len(vers[0].Streams) != 3 {
		t.Fatalf("MediaVersions unexpected: %+v err=%v", vers, err)
	}
	target, err := ad.ResolveStream(ctx, sess, "mov-1", "", "")
	if err != nil || !target.IsDolbyVision || len(target.ExternalSubs) != 1 || target.UHDAssetID != "ast-1" {
		t.Fatalf("ResolveStream unexpected: %+v err=%v", target, err)
	}

	// 4. 团队管理 v2 验证
	ov, err := c.TeamOverview(ctx, srv.URL, testToken)
	if err != nil || ov.MemberCount != 3 || !ov.Settings.AllowDownload {
		t.Fatalf("TeamOverview unexpected: %+v err=%v", ov, err)
	}

	// 5. 同看快照（含布尔值 intent 与 ack）解析验证
	rawSnap := `{"type":"snapshot","room":{"id":"r1","invite":"04281736","host_id":"u1","max_members":10,"locked":false,"members":[{"user_id":"u1","name":"alice","online":true,"status":"ready"}],"media":{"item_type":"movie","item_id":"mov-1","asset_id":"ast-1"},"phase":"playing","position_ms":12000,"server_ms":1796633549403,"rate":1.25,"intent":true,"control":"play","epoch":1,"term":1,"revision":2}}`
	wm := &WatchPartyManager{selfUserID: "u1"}
	wm.handleServerMessage(rawSnap)
	snap := wm.Snapshot()
	if snap == nil || !snap.Intent || !snap.IsHost || snap.Revision != 2 || snap.Media == nil || snap.Media.AssetID != "ast-1" {
		t.Fatalf("WatchParty snapshot parse failed: %+v", snap)
	}
}

func TestUHDHideResume(t *testing.T) {
	paths.SetRoot(t.TempDir())
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/api/v1/stream/me/playback-states" {
			_, _ = w.Write([]byte(`{"ok":true,"data":{
				"resume":[{"item_type":"episode","item_id":"ep-1","media_id":"tv-1","title":"第1集","series_title":"剧A","season_number":1,"episode_number":1,"duration":1800,"position_ms":600000,"progress_pct":33}],
				"next_up":[{"item_type":"episode","item_id":"ep-2","media_id":"tv-1","title":"第2集","series_title":"剧A","season_number":1,"episode_number":2,"duration":1800,"position_ms":0,"progress_pct":0},
				           {"item_type":"movie","item_id":"mv-2","media_id":"mv-2","title":"电影B","duration":7200,"position_ms":0,"progress_pct":0}]
			}}`))
			return
		}
		http.Error(w, "unexpected path: "+r.URL.Path, http.StatusNotFound)
	}))
	defer srv.Close()

	ad := &Adapter{client: NewClient(), meta: map[string]itemMeta{}, cursors: map[string]map[int]string{}, genreNames: map[string][]string{}}
	emby.RegisterBackend("uhd", ad)
	ec := emby.NewClient("test")
	sess := &emby.Session{Server: srv.URL, Token: "tok", UserID: "u1", SourceKind: "uhd"}
	ctx := context.Background()

	res, err := ec.Resume(ctx, sess, 20)
	if err != nil || len(res) != 1 || res[0].ID != "ep-1" {
		t.Fatalf("UHD Resume unexpected: %+v err=%v", res, err)
	}
	if err := ec.HideResumeItem(ctx, sess, "ep-1", "", true); err != nil {
		t.Fatalf("UHD HideResumeItem failed: %v", err)
	}
	resAfter, err := ec.Resume(ctx, sess, 20)
	if err != nil || len(resAfter) != 0 {
		t.Fatalf("UHD Resume should be empty after hide, got: %+v err=%v", resAfter, err)
	}
	nextAfter, err := ec.NextUp(ctx, sess, 20)
	if err != nil || len(nextAfter) != 1 || nextAfter[0].ID != "mv-2" {
		t.Fatalf("UHD NextUp should hide tv-1 episode too, got: %+v err=%v", nextAfter, err)
	}
}
