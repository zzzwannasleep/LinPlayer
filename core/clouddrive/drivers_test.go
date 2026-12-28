package clouddrive_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/clouddrive/drivers/aliyun"
	"linplayer/core/clouddrive/drivers/baidu"
	"linplayer/core/clouddrive/drivers/cloud139"
	"linplayer/core/clouddrive/drivers/cloud189"
	"linplayer/core/clouddrive/drivers/openlist"
	"linplayer/core/clouddrive/drivers/overseas"
	"linplayer/core/clouddrive/drivers/pan115"
	"linplayer/core/clouddrive/drivers/pan123"
	"linplayer/core/clouddrive/drivers/pikpak"
	"linplayer/core/clouddrive/drivers/quark"
	"linplayer/core/clouddrive/drivers/thunder"
	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

func TestOpenListDriver(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/auth/login":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 200, "data": map[string]string{"token": "ol-tok-1"},
			})
		case "/api/fs/list":
			if r.Header.Get("Authorization") != "ol-tok-1" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 200,
				"data": map[string]any{
					"content": []map[string]any{
						{"name": "Movies", "is_dir": true, "size": 0},
						{"name": "demo.mkv", "is_dir": false, "size": 1024, "sign": "abc"},
					},
				},
			})
		case "/api/fs/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 200,
				"data": map[string]any{
					"name":    "demo.mkv",
					"raw_url": "https://cdn.example.com/demo.mkv",
					"header":  map[string]string{"X-Custom": "pass"},
				},
			})
		}
	}))
	defer srv.Close()

	d := openlist.New(nil)
	ctx := context.Background()
	res, err := d.LoginPassword(ctx, srv.Client(), srv.URL, "admin", "secret", nil)
	if err != nil {
		t.Fatalf("LoginPassword failed: %v", err)
	}
	s := &source.Server{ID: res.ServerID, BaseURL: res.BaseURL, Token: &res.Token}
	nodes, err := d.ListDir(ctx, srv.Client(), s, "/")
	if err != nil || len(nodes) != 2 {
		t.Fatalf("ListDir got %d nodes, err=%v", len(nodes), err)
	}
	rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[1], "")
	if err != nil {
		t.Fatalf("ResolvePlay failed: %v", err)
	}
	if rp.URL != "https://cdn.example.com/demo.mkv" || rp.HTTPHeaders["X-Custom"] != "pass" {
		t.Fatalf("unexpected ResolvedPlay: %+v", rp)
	}
}

func TestPan115Driver(t *testing.T) {
	var fail405 atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if fail405.Load() {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		switch {
		case strings.HasPrefix(r.URL.Path, "/api/1.0/tv/1.0/token"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"state": 1,
				"data":  map[string]any{"uid": "u115", "time": 100, "sign": "sig", "qrcode": "https://115.com/qr/u115"},
			})
		case strings.HasPrefix(r.URL.Path, "/files/download"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"state":    true,
				"file_url": "https://cdn.115.com/video.mp4",
			})
		case strings.HasPrefix(r.URL.Path, "/files"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"state": true,
				"data": []map[string]any{
					{"fid": "f1", "n": "movie.mp4", "s": 2048, "pc": "pc123"},
				},
			})
		}
	}))
	defer srv.Close()

	d := pan115.New(nil)
	d.QRCodeAPIBase = srv.URL
	d.PassportAPIBase = srv.URL
	d.WebAPIBase = srv.URL
	d.ProAPIBase = srv.URL
	d.SetRateLimiter(drv.NewRateLimiter(drv.RateLimitConfig{
		MinDelay:         1 * time.Millisecond,
		CircuitThreshold: 1,
		CircuitCooldown:  30 * time.Second,
	}))

	ctx := context.Background()
	qr, err := d.StartQR(ctx, srv.Client(), "tv")
	if err != nil || qr.State["qr_client"] != "tv" {
		t.Fatalf("StartQR tv failed: %+v, err=%v", qr, err)
	}

	res, err := d.LoginCookie(ctx, srv.Client(), "UID=123_A_1; CID=c1; SEID=s1", "My115", map[string]string{"qr_client": "tv"})
	if err != nil {
		t.Fatalf("LoginCookie failed: %v", err)
	}
	s := &source.Server{ID: res.ServerID, Extra: res.Extra}
	nodes, err := d.ListDir(ctx, srv.Client(), s, "0")
	if err != nil || len(nodes) != 1 {
		t.Fatalf("ListDir failed: %v", err)
	}
	rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[0], "")
	if err != nil {
		t.Fatalf("ResolvePlay failed: %v", err)
	}
	if rp.HTTPHeaders["Cookie"] == "" || !strings.Contains(rp.HTTPHeaders["User-Agent"], "115tv") {
		t.Fatalf("115 ResolvePlay missing matching UA/Cookie: %+v", rp.HTTPHeaders)
	}

	// Verify 405 immediately trips circuit breaker.
	fail405.Store(true)
	_, err = d.ListDir(ctx, srv.Client(), s, "0")
	if !errors.Is(err, drv.ErrCircuitOpen) {
		t.Fatalf("expected ErrCircuitOpen on 405, got %v", err)
	}
}

func TestQuarkAndUCDrivers(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/1/clouddrive/file/sort":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 200,
				"data": map[string]any{
					"list": []map[string]any{
						{"fid": "q1", "file_name": "ep01.mkv", "size": 5000, "dir": false},
					},
				},
			})
		case "/1/clouddrive/file/download":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 200,
				"data": []map[string]any{
					{"fid": "q1", "file_name": "ep01.mkv", "download_url": "https://dl.quark.cn/ep01.mkv"},
				},
			})
		}
	}))
	defer srv.Close()

	for _, d := range []*quark.Driver{quark.NewQuark(nil), quark.NewUC(nil)} {
		d.Cfg.APIBase = srv.URL
		d.Cfg.QRAPIBase = srv.URL
		ctx := context.Background()
		res, err := d.LoginCookie(ctx, srv.Client(), "__puus=secret123", "", nil)
		if err != nil {
			t.Fatalf("%s LoginCookie failed: %v", d.Kind(), err)
		}
		s := &source.Server{ID: res.ServerID, Extra: res.Extra}
		nodes, err := d.ListDir(ctx, srv.Client(), s, "0")
		if err != nil || len(nodes) != 1 {
			t.Fatalf("%s ListDir failed: %v", d.Kind(), err)
		}
		rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[0], "")
		if err != nil {
			t.Fatalf("%s ResolvePlay failed: %v", d.Kind(), err)
		}
		if rp.HTTPHeaders["Cookie"] != "__puus=secret123" || rp.HTTPHeaders["Referer"] == "" || rp.HTTPHeaders["User-Agent"] == "" {
			t.Fatalf("%s ResolvePlay missing required headers: %+v", d.Kind(), rp.HTTPHeaders)
		}
	}
}

func TestAliyunDriverRotationAndSpaces(t *testing.T) {
	var tokenCalls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/v2/account/token":
			tokenCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"access_token":  "at-fresh",
				"refresh_token": "rt-rotated",
			})
		case "/v2/user/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"user_id":           "ali1",
				"nick_name":         "Tester",
				"resource_drive_id": "res-drv",
				"backup_drive_id":   "bak-drv",
			})
		case "/adrive/v3/file/list":
			if r.Header.Get("Authorization") != "Bearer at-fresh" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"items": []map[string]any{
					{"file_id": "af1", "name": "4k.mp4", "type": "file", "size": 9999},
				},
			})
		case "/v2/file/get_download_url":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"url": "https://cdn.alipan.com/4k.mp4",
			})
		}
	}))
	defer srv.Close()

	var persistedRT string
	d := aliyun.New(func(_ string, updates map[string]string) error {
		if rt := updates["refresh_token"]; rt != "" {
			persistedRT = rt
		}
		return nil
	})
	d.APIBase = srv.URL
	d.AuthBase = srv.URL

	ctx := context.Background()
	s := &source.Server{
		ID: "aliyun://ali1",
		Extra: map[string]string{
			"access_token":      "at-expired",
			"refresh_token":     "rt-initial",
			"resource_drive_id": "res-drv",
			"backup_drive_id":   "bak-drv",
			"drive_id":          "res-drv",
		},
	}

	nodes, err := d.ListDir(ctx, srv.Client(), s, "root")
	if err != nil || len(nodes) != 1 {
		t.Fatalf("Aliyun ListDir with 401 refresh failed: %v", err)
	}
	if persistedRT != "rt-rotated" || tokenCalls.Load() != 1 {
		t.Fatalf("expected single rotation to rt-rotated, got %q (%d calls)", persistedRT, tokenCalls.Load())
	}

	spaces, err := d.ListSpaces(ctx, srv.Client(), s)
	if err != nil || len(spaces) != 2 {
		t.Fatalf("expected 2 spaces (resource+backup), got %+v, err=%v", spaces, err)
	}
	upd, err := d.SetSpace(ctx, s, "bak-drv")
	if err != nil || upd["drive_id"] != "bak-drv" {
		t.Fatalf("SetSpace failed: %+v, err=%v", upd, err)
	}

	rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[0], "")
	if err != nil || rp.URL != "https://cdn.alipan.com/4k.mp4" {
		t.Fatalf("ResolvePlay failed: %+v, err=%v", rp, err)
	}
}

func TestAliyunPollQR_BizExtBase64(t *testing.T) {
	bizJSON := `{"pds_login_result":{"refreshToken":"rt-from-bizext","accessToken":"at-from-bizext","userId":"u-biz","nickName":"AliUser"}}`
	bizB64 := base64.StdEncoding.EncodeToString([]byte(bizJSON))
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/newlogin/qrcode/query.do":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"content": map[string]any{
					"data": map[string]any{
						"qrCodeStatus": "CONFIRMED",
						"bizExt":       bizB64,
					},
				},
			})
		case "/v2/user/get":
			if r.Header.Get("Authorization") != "Bearer at-from-bizext" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"user_id":           "u-biz",
				"nick_name":         "AliUser",
				"resource_drive_id": "res-biz",
			})
		}
	}))
	defer srv.Close()

	d := aliyun.New(nil)
	d.TVQRBase = srv.URL
	d.APIBase = srv.URL
	d.AuthBase = srv.URL

	res, err := d.PollQR(context.Background(), srv.Client(), map[string]string{"t": "1", "ck": "ck1"})
	if err != nil {
		t.Fatalf("PollQR err: %v", err)
	}
	if res.Status != drv.QRStatusConfirmed || res.Login == nil {
		t.Fatalf("expected confirmed login, got %+v", res)
	}
	if res.Login.Extra["refresh_token"] != "rt-from-bizext" || res.Login.Extra["drive_id"] != "res-biz" {
		t.Fatalf("unexpected login extra: %+v", res.Login.Extra)
	}
}

func TestBaiduDriver(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/list":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"errno": 0,
				"list": []map[string]any{
					{"fs_id": 1001, "path": "/film.mkv", "server_filename": "film.mkv", "size": 4096, "isdir": 0},
				},
			})
		case "/rest/2.0/xpan/multimedia":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"errno": 0,
				"list": []map[string]any{
					{"filename": "film.mkv", "dlink": "https://d.pcs.baidu.com/file/1001"},
				},
			})
		}
	}))
	defer srv.Close()

	d := baidu.New(nil)
	d.PanBase = srv.URL
	ctx := context.Background()
	res, err := d.LoginCookie(ctx, srv.Client(), "BDUSS=abc; STOKEN=def", "", nil)
	if err != nil {
		t.Fatalf("Baidu LoginCookie failed: %v", err)
	}
	s := &source.Server{ID: res.ServerID, Extra: res.Extra}
	nodes, err := d.ListDir(ctx, srv.Client(), s, "/")
	if err != nil || len(nodes) != 1 {
		t.Fatalf("Baidu ListDir failed: %v", err)
	}
	rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[0], "")
	if err != nil {
		t.Fatalf("Baidu ResolvePlay failed: %v", err)
	}
	if rp.HTTPHeaders["User-Agent"] != "pan.baidu.com" {
		t.Fatalf("Baidu missing pan.baidu.com UA: %+v", rp.HTTPHeaders)
	}
}

func TestPan123Driver(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/b/api/user/sign_in":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 200, "data": map[string]string{"token": "jwt-123"},
			})
		case "/b/api/file/list/new":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 0,
				"data": map[string]any{
					"InfoList": []map[string]any{
						{"FileId": 77, "FileName": "anime.mp4", "Type": 0, "Size": 1000, "Etag": "md5x", "S3KeyFlag": "k1"},
					},
				},
			})
		case "/b/api/file/download_info":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 0, "data": map[string]string{"DownloadUrl": "https://cdn.123pan.com/anime.mp4"},
			})
		}
	}))
	defer srv.Close()

	d := pan123.New(nil)
	d.APIBase = srv.URL
	ctx := context.Background()
	res, err := d.LoginPassword(ctx, srv.Client(), "", "13800138000", "pass", nil)
	if err != nil {
		t.Fatalf("123pan LoginPassword failed: %v", err)
	}
	s := &source.Server{ID: res.ServerID, Extra: res.Extra}
	nodes, err := d.ListDir(ctx, srv.Client(), s, "0")
	if err != nil || len(nodes) != 1 {
		t.Fatalf("123pan ListDir failed: %v", err)
	}
	rp, err := d.ResolvePlay(ctx, srv.Client(), s, nodes[0], "")
	if err != nil || rp.URL != "https://cdn.123pan.com/anime.mp4" {
		t.Fatalf("123pan ResolvePlay failed: %+v, err=%v", rp, err)
	}
}

func TestCloud189And139Drivers(t *testing.T) {
	srv189 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/open/family/manage/getFamilyList.action":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"familyInfoResp": []map[string]any{{"familyId": 9001, "remarkName": "我家"}},
			})
		case "/api/open/file/listFiles.action", "/api/open/family/file/listFiles.action":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"res_code": 0,
				"fileListAO": map[string]any{
					"fileList": []map[string]any{{"id": "189f1", "name": "v.mp4", "size": 512}},
				},
			})
		case "/api/open/family/file/getFileDownloadUrl.action":
			if r.URL.Query().Get("familyId") != "9001" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"res_code": 0, "fileDownloadUrl": "https://cdn.189.cn/v.mp4",
			})
		}
	}))
	defer srv189.Close()

	d189 := cloud189.New(nil)
	d189.APIBase = srv189.URL
	ctx := context.Background()
	res189, err := d189.LoginCookie(ctx, srv189.Client(), "SSON=xyz", "", nil)
	if err != nil {
		t.Fatalf("cloud189 LoginCookie failed: %v", err)
	}
	s189 := &source.Server{ID: res189.ServerID, Extra: res189.Extra}
	spaces, err := d189.ListSpaces(ctx, srv189.Client(), s189)
	if err != nil || len(spaces) != 2 {
		t.Fatalf("cloud189 ListSpaces failed: %+v, err=%v", spaces, err)
	}
	upd, _ := d189.SetSpace(ctx, s189, "9001")
	s189.Extra["family_id"] = upd["family_id"]
	nodes, err := d189.ListDir(ctx, srv189.Client(), s189, "")
	if err != nil || len(nodes) != 1 {
		t.Fatalf("cloud189 family ListDir failed: %v", err)
	}
	rp, err := d189.ResolvePlay(ctx, srv189.Client(), s189, nodes[0], "")
	if err != nil || rp.URL != "https://cdn.189.cn/v.mp4" {
		t.Fatalf("cloud189 family ResolvePlay failed: %+v, err=%v", rp, err)
	}

	// Cloud 139 SMS + signed headers + family spaces
	srv139 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/hcy/auth/sms/send":
			_ = json.NewEncoder(w).Encode(map[string]any{"data": map[string]any{"sessionId": "sms1", "cooldown": 60}})
		case "/hcy/auth/sms/login":
			_ = json.NewEncoder(w).Encode(map[string]any{"data": map[string]any{"authorization": "Basic 139tok", "account": "1390000"}})
		case "/hcy/family/list":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{"cloudList": []map[string]any{{"cloudID": "fam139", "cloudName": "家庭空间"}}},
			})
		case "/hcy/family/file/list":
			if r.Header.Get("mcloud-sign") == "" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": "0000",
				"data": map[string]any{"items": []map[string]any{{"fileId": "f139", "name": "a.mp4", "type": "file", "size": 100}}},
			})
		case "/hcy/family/file/getDownloadUrl":
			_ = json.NewEncoder(w).Encode(map[string]any{"code": "0000", "data": map[string]string{"url": "https://cdn.139.com/a.mp4"}})
		}
	}))
	defer srv139.Close()

	d139 := cloud139.New(nil)
	d139.APIBase = srv139.URL
	d139.AuthBase = srv139.URL
	sms, err := d139.SendSMS(ctx, srv139.Client(), "13900001111")
	if err != nil || sms.SessionID != "sms1" {
		t.Fatalf("cloud139 SendSMS failed: %+v, err=%v", sms, err)
	}
	res139, err := d139.LoginSMS(ctx, srv139.Client(), sms.SessionID, "13900001111", "123456", sms.State)
	if err != nil {
		t.Fatalf("cloud139 LoginSMS failed: %v", err)
	}
	s139 := &source.Server{ID: res139.ServerID, Extra: res139.Extra}
	sp139, err := d139.ListSpaces(ctx, srv139.Client(), s139)
	if err != nil || len(sp139) != 2 {
		t.Fatalf("cloud139 ListSpaces failed: %+v, err=%v", sp139, err)
	}
	u139, _ := d139.SetSpace(ctx, s139, "fam139")
	s139.Extra["cloud_id"] = u139["cloud_id"]
	n139, err := d139.ListDir(ctx, srv139.Client(), s139, "/")
	if err != nil || len(n139) != 1 {
		t.Fatalf("cloud139 ListDir failed: %v", err)
	}
	rp139, err := d139.ResolvePlay(ctx, srv139.Client(), s139, n139[0], "")
	if err != nil || rp139.URL != "https://cdn.139.com/a.mp4" {
		t.Fatalf("cloud139 ResolvePlay failed: %+v, err=%v", rp139, err)
	}
}

func TestThunderPikPakOverseasDrivers(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/v1/auth/signin":
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "at1", "refresh_token": "rt1", "sub": "u1"})
		case r.URL.Path == "/drive/v1/files":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"files": []map[string]any{{"id": "id1", "kind": "drive#file", "name": "clip.mp4", "size": "2048"}},
			})
		case r.URL.Path == "/drive/v1/files/id1":
			_ = json.NewEncoder(w).Encode(map[string]any{"name": "clip.mp4", "web_content_link": "https://cdn.example.com/clip.mp4"})
		case r.URL.Path == "/alist/onedrive/token" || r.URL.Path == "/alist/google/token":
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "at-ov", "refresh_token": "rt-ov"})
		case r.URL.Path == "/me/drive/root/children":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"value": []map[string]any{{"id": "od1", "name": "od.mkv", "size": 300}},
			})
		case r.URL.Path == "/me/drive/items/od1":
			_ = json.NewEncoder(w).Encode(map[string]any{"name": "od.mkv", "@microsoft.graph.downloadUrl": "https://od.cdn/od.mkv"})
		case r.URL.Path == "/drive/v3/files":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"files": []map[string]any{{"id": "gd1", "name": "gd.mkv", "mimeType": "video/x-matroska", "size": "400"}},
			})
		}
	}))
	defer srv.Close()

	ctx := context.Background()

	// Thunder
	th := thunder.New(nil)
	th.APIBase = srv.URL
	th.AuthBase = srv.URL
	tr, err := th.LoginPassword(ctx, srv.Client(), "", "u", "p", nil)
	if err != nil {
		t.Fatalf("Thunder login failed: %v", err)
	}
	ts := &source.Server{ID: tr.ServerID, Extra: tr.Extra}
	tn, err := th.ListDir(ctx, srv.Client(), ts, "")
	if err != nil || len(tn) != 1 {
		t.Fatalf("Thunder ListDir failed: %v", err)
	}
	trp, err := th.ResolvePlay(ctx, srv.Client(), ts, tn[0], "")
	if err != nil || trp.URL != "https://cdn.example.com/clip.mp4" {
		t.Fatalf("Thunder ResolvePlay failed: %v", err)
	}

	// PikPak
	pp := pikpak.New(nil)
	pp.APIBase = srv.URL
	pp.AuthBase = srv.URL
	pr, err := pp.LoginPassword(ctx, srv.Client(), "", "u@p.com", "p", nil)
	if err != nil {
		t.Fatalf("PikPak login failed: %v", err)
	}
	ps := &source.Server{ID: pr.ServerID, Extra: pr.Extra}
	pn, err := pp.ListDir(ctx, srv.Client(), ps, "")
	if err != nil || len(pn) != 1 {
		t.Fatalf("PikPak ListDir failed: %v", err)
	}
	prp, err := pp.ResolvePlay(ctx, srv.Client(), ps, pn[0], "")
	if err != nil || prp.URL != "https://cdn.example.com/clip.mp4" {
		t.Fatalf("PikPak ResolvePlay failed: %v", err)
	}

	// OneDrive
	od := overseas.NewOneDrive(nil)
	od.GraphBase = srv.URL
	odr, err := od.LoginToken(ctx, srv.Client(), "rt1", srv.URL, "MyOD")
	if err != nil {
		t.Fatalf("OneDrive LoginToken failed: %v", err)
	}
	ods := &source.Server{ID: odr.ServerID, Extra: odr.Extra}
	odn, err := od.ListDir(ctx, srv.Client(), ods, "")
	if err != nil || len(odn) != 1 {
		t.Fatalf("OneDrive ListDir failed: %v", err)
	}
	odrp, err := od.ResolvePlay(ctx, srv.Client(), ods, odn[0], "")
	if err != nil || odrp.URL != "https://od.cdn/od.mkv" {
		t.Fatalf("OneDrive ResolvePlay failed: %v", err)
	}

	// Google Drive
	gd := overseas.NewGDrive(nil)
	gd.GDriveBase = srv.URL
	gdr, err := gd.LoginToken(ctx, srv.Client(), "rt1", srv.URL, "MyGD")
	if err != nil {
		t.Fatalf("GDrive LoginToken failed: %v", err)
	}
	gds := &source.Server{ID: gdr.ServerID, Extra: gdr.Extra}
	gdn, err := gd.ListDir(ctx, srv.Client(), gds, "")
	if err != nil || len(gdn) != 1 {
		t.Fatalf("GDrive ListDir failed: %v", err)
	}
	gdrp, err := gd.ResolvePlay(ctx, srv.Client(), gds, gdn[0], "")
	if err != nil || gdrp.HTTPHeaders["Authorization"] != "Bearer at-ov" {
		t.Fatalf("GDrive ResolvePlay failed: %+v, err=%v", gdrp, err)
	}
}

func TestSanitizeCookieAndQuarkDownloadRotation(t *testing.T) {
	cleaned := drv.SanitizeCookie("Cookie: __puus=old_val;\r\n __pus=keep_me")
	if drv.ExtractCookieKey(cleaned, "__puus") != "old_val" || drv.ExtractCookieKey(cleaned, "__pus") != "keep_me" {
		t.Fatalf("SanitizeCookie failed: %q", cleaned)
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/1/clouddrive/file/sort":
			w.Header().Add("Set-Cookie", "__puus=rotated_on_login; Path=/")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 200,
				"data":   map[string]any{"list": []map[string]any{}},
			})
		case "/1/clouddrive/file/download":
			w.Header().Add("Set-Cookie", "__puus=rotated_on_download; Path=/")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 200,
				"data": []map[string]any{
					{"fid": "q1", "file_name": "ep.mkv", "download_url": "https://dl.quark.cn/ep.mkv"},
				},
			})
		}
	}))
	defer srv.Close()

	d := quark.NewQuark(nil)
	d.Cfg.APIBase = srv.URL
	ctx := context.Background()

	res, err := d.LoginCookie(ctx, srv.Client(), "Cookie: __puus=initial; __pus=keep", "", nil)
	if err != nil {
		t.Fatalf("LoginCookie failed: %v", err)
	}
	if drv.ExtractCookieKey(res.Extra["cookie"], "__puus") != "rotated_on_login" {
		t.Fatalf("expected rotated __puus from LoginCookie probe, got %q", res.Extra["cookie"])
	}

	s := &source.Server{ID: res.ServerID, Extra: res.Extra}
	rp, err := d.ResolvePlay(ctx, srv.Client(), s, drv.FileNode{ID: "q1", Name: "ep.mkv"}, "")
	if err != nil {
		t.Fatalf("ResolvePlay failed: %v", err)
	}
	if drv.ExtractCookieKey(rp.HTTPHeaders["Cookie"], "__puus") != "rotated_on_download" {
		t.Fatalf("expected freshly rotated __puus in play Cookie, got %q", rp.HTTPHeaders["Cookie"])
	}
	if drv.ExtractCookieKey(s.Extra["cookie"], "__puus") != "rotated_on_download" {
		t.Fatalf("expected s.Extra[cookie] updated in memory, got %q", s.Extra["cookie"])
	}
}

func TestPaginationAndTrashedFiltering(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/adrive/v3/file/list":
			var req map[string]any
			_ = json.NewDecoder(r.Body).Decode(&req)
			if req["parent_file_id"] != "root" {
				t.Errorf("expected normalized root parent_file_id, got %v", req["parent_file_id"])
			}
			if req["marker"] == nil || req["marker"] == "" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"next_marker": "m2",
					"items":       []map[string]any{{"file_id": "a1", "name": "1.mkv", "type": "file", "size": 10}},
				})
			} else {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"next_marker": "",
					"items":       []map[string]any{{"file_id": "a2", "name": "2.mkv", "type": "file", "size": 20}},
				})
			}
		case "/b/api/file/list/new":
			next := r.URL.Query().Get("next")
			if next == "0" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"code": 0,
					"data": map[string]any{
						"Next": "c2",
						"InfoList": []map[string]any{
							{"FileId": 1, "FileName": "keep.mp4", "Type": 0, "Size": 10, "Trashed": 0},
							{"FileId": 2, "FileName": "deleted.mp4", "Type": 0, "Size": 10, "Trashed": 1},
						},
					},
				})
			} else {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"code": 0,
					"data": map[string]any{
						"Next":     "-1",
						"InfoList": []map[string]any{{"FileId": 3, "FileName": "page2.mp4", "Type": 0, "Size": 20, "Trashed": 0}},
					},
				})
			}
		case "/api/open/file/listFiles.action":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"res_code": 0,
				"fileListAO": map[string]any{
					"count": 1,
					"fileList": []map[string]any{
						{"id": "f1", "name": "clip.mp4", "size": 99, "lastOpTime": "2026-05-01 12:30:00"},
					},
				},
			})
		}
	}))
	defer srv.Close()

	ctx := context.Background()

	// Aliyun pagination + "0" -> "root"
	ali := aliyun.New(nil)
	ali.APIBase = srv.URL
	aliNodes, err := ali.ListDir(ctx, srv.Client(), &source.Server{
		ID:    "aliyun://p",
		Extra: map[string]string{"access_token": "at", "drive_id": "d1"},
	}, "0")
	if err != nil || len(aliNodes) != 2 {
		t.Fatalf("Aliyun paginated ListDir want 2 nodes, got %d, err=%v", len(aliNodes), err)
	}

	// 123Pan pagination + trashed filtering
	p123 := pan123.New(nil)
	p123.APIBase = srv.URL
	p123Nodes, err := p123.ListDir(ctx, srv.Client(), &source.Server{
		ID:    "123pan://p",
		Extra: map[string]string{"access_token": "tok"},
	}, "root")
	if err != nil || len(p123Nodes) != 2 {
		t.Fatalf("123pan paginated ListDir want 2 non-trashed nodes, got %d, err=%v", len(p123Nodes), err)
	}

	// Cloud189 ModTime parsing
	c189 := cloud189.New(nil)
	c189.APIBase = srv.URL
	c189Nodes, err := c189.ListDir(ctx, srv.Client(), &source.Server{
		ID:    "cloud189://p",
		Extra: map[string]string{"cookie": "SSON=ok"},
	}, "0")
	if err != nil || len(c189Nodes) != 1 || c189Nodes[0].ModTime == 0 {
		t.Fatalf("Cloud189 ModTime parse failed: %+v, err=%v", c189Nodes, err)
	}
}

func TestResolvePlayAutoRefreshAndTransientRetry(t *testing.T) {
	var openlistGetCalls atomic.Int32
	var baiduPlayCalls atomic.Int32
	var thunderCaptchaCalls atomic.Int32
	var gdriveRefreshCalls atomic.Int32
	var get502Calls atomic.Int32

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/auth/login":
			_ = json.NewEncoder(w).Encode(map[string]any{"code": 200, "data": map[string]string{"token": "ol-fresh"}})
		case "/api/fs/get":
			if openlistGetCalls.Add(1) == 1 || r.Header.Get("Authorization") != "ol-fresh" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 200,
				"data": map[string]any{"name": "ok.mkv", "raw_url": "https://cdn.example.com/ok.mkv"},
			})
		case "/alist/baidu/token":
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "bd-fresh", "refresh_token": "bd-rt2"})
		case "/rest/2.0/xpan/multimedia":
			if baiduPlayCalls.Add(1) == 1 {
				_ = json.NewEncoder(w).Encode(map[string]any{"errno": 111})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"errno": 0,
				"list":  []map[string]any{{"filename": "b.mkv", "dlink": "https://d.pcs.baidu.com/b"}},
			})
		case "/v1/auth/token":
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "th-fresh", "refresh_token": "th-rt2"})
		case "/v1/shield/captcha/init":
			thunderCaptchaCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"captcha_token": "cap-fresh"})
		case "/drive/v1/files/f1":
			if r.Header.Get("Authorization") != "Bearer th-fresh" || r.Header.Get("X-Captcha-Token") != "cap-fresh" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"name": "t.mp4", "web_content_link": "https://th.cdn/t.mp4"})
		case "/alist/google/token":
			gdriveRefreshCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "gd-fresh", "refresh_token": "gd-rt2", "expires_in": 3600})
		case "/flaky":
			if get502Calls.Add(1) == 1 {
				w.WriteHeader(http.StatusBadGateway)
				_, _ = w.Write([]byte("<html>502 Bad Gateway</html>"))
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
		}
	}))
	defer srv.Close()

	ctx := context.Background()

	// 1. OpenList ResolvePlay 401 -> auto relogin + retry
	ol := openlist.New(nil)
	user, pass, oldTok := "admin", "secret", "ol-expired"
	olSrv := &source.Server{ID: srv.URL, BaseURL: srv.URL, Username: &user, Password: &pass, Token: &oldTok}
	if rp, err := ol.ResolvePlay(ctx, srv.Client(), olSrv, drv.FileNode{ID: "/ok.mkv", Name: "ok.mkv"}, ""); err != nil || rp.URL != "https://cdn.example.com/ok.mkv" {
		t.Fatalf("OpenList ResolvePlay auto-relogin failed: %+v, err=%v", rp, err)
	}

	// 2. Baidu oplist ResolvePlay errno=111 -> auto refresh + retry
	bd := baidu.New(nil)
	bd.PanBase = srv.URL
	bdSrv := &source.Server{
		ID: "baidu://open",
		Extra: map[string]string{
			"auth_mode":       "oplist",
			"access_token":    "bd-expired",
			"refresh_token":   "bd-rt1",
			"auth_proxy_base": srv.URL,
		},
	}
	if rp, err := bd.ResolvePlay(ctx, srv.Client(), bdSrv, drv.FileNode{ID: "123", Name: "b.mkv"}, ""); err != nil || !strings.Contains(rp.URL, "access_token=bd-fresh") {
		t.Fatalf("Baidu oplist ResolvePlay refresh failed: %+v, err=%v", rp, err)
	}

	// 3. Thunder ResolvePlay 401 -> refresh token + captcha_token written to s.Extra -> retry succeeds
	th := thunder.New(nil)
	th.APIBase = srv.URL
	th.AuthBase = srv.URL
	thSrv := &source.Server{
		ID: "thunder://u1",
		Extra: map[string]string{
			"access_token":  "th-expired",
			"refresh_token": "th-rt1",
			"device_id":     "dev1",
		},
	}
	if rp, err := th.ResolvePlay(ctx, srv.Client(), thSrv, drv.FileNode{ID: "f1", Name: "t.mp4"}, ""); err != nil || rp.URL != "https://th.cdn/t.mp4" || thunderCaptchaCalls.Load() != 1 {
		t.Fatalf("Thunder ResolvePlay captcha refresh failed: %+v, err=%v, capCalls=%d", rp, err, thunderCaptchaCalls.Load())
	}

	// 4. Google Drive ResolvePlay proactive refresh when token_expires_at is expired
	gd := overseas.NewGDrive(nil)
	gd.GDriveBase = srv.URL
	gdSrv := &source.Server{
		ID: "gdrive://default",
		Extra: map[string]string{
			"access_token":     "gd-expired",
			"refresh_token":    "gd-rt1",
			"auth_proxy_base":  srv.URL,
			"token_expires_at": "1",
		},
	}
	if rp, err := gd.ResolvePlay(ctx, srv.Client(), gdSrv, drv.FileNode{ID: "gf1", Name: "g.mkv"}, ""); err != nil || rp.HTTPHeaders["Authorization"] != "Bearer gd-fresh" || gdriveRefreshCalls.Load() != 1 {
		t.Fatalf("GDrive proactive refresh failed: %+v, err=%v", rp, err)
	}

	// 5. Transient 502 on GET retries once and succeeds
	raw, status, _, err := drv.DoJSON(ctx, srv.Client(), http.MethodGet, srv.URL+"/flaky", nil, nil)
	if err != nil || status != http.StatusOK || !strings.Contains(string(raw), `"ok":true`) {
		t.Fatalf("GET 502 retry failed: status=%d raw=%s err=%v", status, raw, err)
	}

	// 6. Friendly Chinese error on HTML/non-JSON body
	if err := drv.UnmarshalJSON([]byte("<html>502 Bad Gateway</html>"), &map[string]any{}, "测试网盘"); err == nil || !strings.Contains(err.Error(), "响应格式异常") {
		t.Fatalf("expected friendly Chinese JSON error, got %v", err)
	}
}
