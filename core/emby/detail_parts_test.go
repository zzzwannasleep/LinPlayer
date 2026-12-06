package emby

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestDetail_MultiPartMovieLoadsAdditionalParts(t *testing.T) {
	var partsHits int
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/Users/u1/Items/m1":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Id":           "m1",
				"Name":         "指环王：王者无敌",
				"Type":         "Movie",
				"PartCount":    2,
				"RunTimeTicks": int64(7200) * 1e7,
				"UserData": map[string]any{
					"PlaybackPositionTicks": int64(300) * 1e7,
					"Played":                false,
				},
			})
		case "/Videos/m1/AdditionalParts":
			partsHits++
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Items": []map[string]any{
					{
						"Id":           "m1_cd2",
						"Name":         "指环王：王者无敌 - CD2",
						"Type":         "Movie",
						"RunTimeTicks": int64(7500) * 1e7,
						"UserData": map[string]any{
							"PlaybackPositionTicks": int64(0),
							"Played":                false,
						},
					},
				},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	c := NewClient("2.0.0-test")
	s := &Session{Server: srv.URL, Token: "tok", UserID: "u1"}
	d, err := c.Detail(context.Background(), s, "m1", true)
	if err != nil {
		t.Fatalf("Detail 失败: %v", err)
	}
	if partsHits != 1 {
		t.Fatalf("期望拉取 1 次 AdditionalParts, 实得 %d", partsHits)
	}
	if d.PartCount != 2 {
		t.Fatalf("PartCount 应为 2, 实得 %d", d.PartCount)
	}
	if len(d.AdditionalParts) != 2 {
		t.Fatalf("AdditionalParts 应含 CD1+CD2 共 2 项, 实得 %d", len(d.AdditionalParts))
	}
	if d.AdditionalParts[0].ID != "m1" || d.AdditionalParts[1].ID != "m1_cd2" {
		t.Fatalf("分段 ID 顺序不对: %+v", d.AdditionalParts)
	}
	if d.AdditionalParts[0].EpisodeNo == nil || *d.AdditionalParts[0].EpisodeNo != 1 ||
		d.AdditionalParts[1].EpisodeNo == nil || *d.AdditionalParts[1].EpisodeNo != 2 {
		t.Fatalf("分段序号应为 1, 2: %+v", d.AdditionalParts)
	}
}

func TestDetail_SinglePartMovieSkipsAdditionalPartsRequest(t *testing.T) {
	var partsHits int
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/Videos/m2/AdditionalParts" {
			partsHits++
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"Id":        "m2",
			"Name":      "单文件电影",
			"Type":      "Movie",
			"PartCount": 1,
		})
	}))
	defer srv.Close()

	c := NewClient("2.0.0-test")
	s := &Session{Server: srv.URL, Token: "tok", UserID: "u1"}
	d, err := c.Detail(context.Background(), s, "m2", true)
	if err != nil {
		t.Fatalf("Detail 失败: %v", err)
	}
	if partsHits != 0 {
		t.Fatalf("单文件电影不应请求 AdditionalParts, 实得 %d 次", partsHits)
	}
	if len(d.AdditionalParts) != 0 {
		t.Fatalf("单文件电影 AdditionalParts 应为空, 实得 %d", len(d.AdditionalParts))
	}
}
