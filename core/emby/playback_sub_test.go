package emby

import (
	"strings"
	"testing"
)

func TestEmbeddedSubs_TextAndBitmapClassification(t *testing.T) {
	strPtr := func(s string) *string { return &s }
	boolPtr := func(b bool) *bool { return &b }
	i64Ptr := func(v int64) *int64 { return &v }

	s := &Session{
		Server: "https://emby.example.com",
		Token:  "tok123",
	}
	ms := rawMediaSource{
		ID:   strPtr("ms-01"),
		Name: strPtr("Movie.2025.2160p.WEB-DL.mkv"),
		MediaStreams: []rawMediaStream{
			{Type: strPtr("Video"), Codec: strPtr("hevc"), Index: i64Ptr(0)},
			// 外挂字幕不应进入 EmbeddedSubs
			{Type: strPtr("Subtitle"), Codec: strPtr("srt"), Index: i64Ptr(2), IsExternal: boolPtr(true), Language: strPtr("eng")},
			// 内封文本轨（无 DeliveryUrl，走标准端点兜底）
			{Type: strPtr("Subtitle"), Codec: strPtr("subrip"), Index: i64Ptr(3), IsExternal: boolPtr(false), Language: strPtr("eng"), Title: strPtr("English SDH")},
			// 内封 ASS（带服务端 DeliveryUrl）
			{Type: strPtr("Subtitle"), Codec: strPtr("ass"), Index: i64Ptr(4), IsExternal: boolPtr(false), Language: strPtr("jpn"), DeliveryURL: strPtr("/Videos/item1/ms-01/Subtitles/4/0/Stream.ass")},
			// 内封 PGS 图形轨
			{Type: strPtr("Subtitle"), Codec: strPtr("hdmv_pgs_subtitle"), Index: i64Ptr(5), IsExternal: boolPtr(false), Language: strPtr("eng")},
		},
	}

	got := embeddedSubs(s, ms, "item1", "ms-01")
	if len(got) != 3 {
		t.Fatalf("want 3 embedded subs, got %d: %#v", len(got), got)
	}
	if !got[0].IsText || got[0].IsBitmap || !strings.Contains(got[0].DeliveryURL, "/Videos/item1/ms-01/Subtitles/3/0/Stream.srt?api_key=tok123") {
		t.Fatalf("unexpected sub[0]: %#v", got[0])
	}
	if !got[1].IsText || !strings.Contains(got[1].DeliveryURL, "https://emby.example.com/Videos/item1/ms-01/Subtitles/4/0/Stream.ass?api_key=tok123") {
		t.Fatalf("unexpected sub[1]: %#v", got[1])
	}
	if !got[2].IsBitmap || got[2].IsText || got[2].DeliveryURL != "" {
		t.Fatalf("PGS bitmap track must be flagged IsBitmap=true with empty DeliveryURL: %#v", got[2])
	}
}
