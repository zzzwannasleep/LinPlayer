package subtitles

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf16"

	"linplayer/core/config"
)

// ---------- 1. PR #71 匹配、语种、时长与校验边界用例 ----------

func makeHits(names ...string) []SubtitleHit {
	out := make([]SubtitleHit, 0, len(names))
	for _, n := range names {
		out = append(out, SubtitleHit{Title: n, Ext: "ass", Action: ActionDownload})
	}
	return out
}

func checkEpisodeFilter(season int, names ...string) []string {
	hits := FilterEpisodes(makeHits(names...), season, 2, "示例剧集|Example Series", "[Group] Example Series [02].strm")
	out := make([]string, len(hits))
	for i, h := range hits {
		out[i] = h.Title
	}
	return out
}

func TestBilingualLanguageCodesKeepChinese(t *testing.T) {
	cases := [][2]string{
		{"zh&en", "中文+英语"},
		{"en&zh", "中文+英语"},
		{"en&zh-CN", "简中+英语"},
		{"ja&zh-HK", "繁中+日语"},
		{"zh-HK&ja", "繁中+日语"},
		{"zh-SG&en", "简中+英语"},
		{"zh&zh-CN&en", "简中+英语"},
	}
	for _, tc := range cases {
		h := SubtitleHit{Lang: tc[0], Action: ActionDownload}
		got := LangLabel(h.Lang, h.Title)
		if got != tc[1] {
			t.Fatalf("LangLabel(%q) = %q, want %q", tc[0], got, tc[1])
		}
		_, filters := FormatSummary(&h, "", false)
		if !filters[3] {
			t.Fatalf("expected bilingual filter true for %q (%q)", tc[0], got)
		}
	}
}

func TestMovieNameAndReleaseTags(t *testing.T) {
	if got := MovieFileTitle(`C:\Video\[Group] Example.Movie.42.2025.1080p.BluRay.mkv`); got != "Example Movie 42" {
		t.Fatalf("got %q", got)
	}
	if got := MovieFileTitle("Example 42.strm"); got != "Example 42" {
		t.Fatalf("got %q", got)
	}
	if got := MovieFileTitle("[Group] Example (2025) [HEVC].mp4"); got != "Example" {
		t.Fatalf("got %q", got)
	}
	if got := MovieFileTitle("https://example.org/private.mp4?key=xyz"); got != "" {
		t.Fatalf("got %q", got)
	}
	if got := MovieFileTitle("opaque-id"); got != "" {
		t.Fatalf("got %q", got)
	}
}

func TestMovieExcludesPreviewsAndTVButKeepsSequels(t *testing.T) {
	hits := makeHits(
		"Example S01E02",
		"Example - 02 [WEB]",
		"Example 第三季",
		"Example 第5集",
		"Example [03].ass",
		"Example 本PV.srt",
		"Example Trailer 2",
		"Example 预告片",
		"Example 42.srt",
		"Example II.ass",
		"Example 剧场版",
	)
	got := FilterKind(hits, true, false, "Example 42", "Example 42")
	want := []string{"Example 42.srt", "Example II.ass", "Example 剧场版"}
	if len(got) != len(want) {
		t.Fatalf("got %d hits (%v), want %v", len(got), got, want)
	}
	for i := range want {
		if got[i].Title != want[i] {
			t.Fatalf("got[%d] = %q, want %q", i, got[i].Title, want[i])
		}
	}
	epGot := FilterKind(got, false, true, "Example", "Example")
	if len(epGot) != 2 {
		t.Fatalf("episode filter should exclude 剧场版, got %d", len(epGot))
	}
}

func TestRejectUnrelatedLengthsOnlyWithReliableRuntime(t *testing.T) {
	var hits []SubtitleHit
	for _, ms := range []int64{52_000, 1_421_000, 0, 3_100_000, 5_000_000} {
		hits = append(hits, SubtitleHit{Title: fmt.Sprintf("%d.ass", ms), DurationMs: ms, Action: ActionDownload})
	}
	for _, sec := range []float64{0, 120} {
		res := PreferComplete(append([]SubtitleHit(nil), hits...), sec)
		if len(res) != 5 {
			t.Fatalf("sec=%v: got %d, want 5", sec, len(res))
		}
	}
	res := PreferComplete(hits, 3138)
	if len(res) != 2 || res[0].DurationMs != 3_100_000 || res[1].DurationMs != 0 {
		t.Fatalf("got durations %v", res)
	}
}

func TestStrictEpisodeFilter(t *testing.T) {
	bad := []string{
		"示例剧集 S02E02",
		"示例剧集 S01E07",
		"示例剧集S2 EP09",
		"示例剧集 第二季 02",
		"Example Series II 02",
		"Example Series - 11v2",
		"Example Series [02(NC Ver.)]",
		"示例剧集成品01.ass",
		"Example Series 2x02",
		"unrelated 02",
		"示例剧集 第12话",
	}
	if got := checkEpisodeFilter(1, bad...); len(got) != 0 {
		t.Fatalf("expected empty, got %v", got)
	}
	got2 := checkEpisodeFilter(2, "示例剧集 S02E02", "示例剧集 S01E02", "示例剧集 02")
	if len(got2) != 1 || got2[0] != "示例剧集 S02E02" {
		t.Fatalf("got %v", got2)
	}
}

func TestNumericTitlesAreNotEpisodeNumbers(t *testing.T) {
	titles := "示例|86"
	hits := FilterEpisodes(makeHits("86 - 02.ass", "[Group] 86 03.ass", "86 S02E02.ass"), 1, 2, titles, "86 - 02.mkv")
	if len(hits) != 1 || hits[0].Title != "86 - 02.ass" {
		t.Fatalf("got %v", hits)
	}
	if got := FormatHeading(&hits[0], "示例 S01E02", titles); got != "第 02 集  示例" {
		t.Fatalf("heading = %q", got)
	}
	if empty := FilterEpisodes(hits, 1, 86, titles, "86 - 02.mkv"); len(empty) != 0 {
		t.Fatalf("expected empty for ep 86, got %v", empty)
	}
	if _, ep, _, ok := SeasonEpisode("[Group] 86 03.ass", titles, true); !ok || ep != 3 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
	if _, ep, _, ok := SeasonEpisode("86 [02].ass", titles, true); !ok || ep != 2 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
	if _, ep, _, ok := SeasonEpisode("86 S01E04.ass", titles, true); !ok || ep != 4 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
	if _, _, _, ok := SeasonEpisode("86.ass", titles, true); ok {
		t.Fatalf("expected no episode for 86.ass")
	}
}

func TestTitleSeparatorsDoNotTurnNumbersIntoEpisodes(t *testing.T) {
	for _, name := range []string{
		"Station.19.02.ass",
		"Station_19_02.ass",
		"[Group] Station - 19 - 02.ass",
	} {
		hits := FilterEpisodes(makeHits(name, "Station.19.03.ass"), 1, 2, "Station|Station 19", "Station.19.02.mkv")
		if len(hits) != 1 || hits[0].Title != name {
			t.Fatalf("%q: got %v", name, hits)
		}
		if got := FormatHeading(&hits[0], "Station 19 S01E02", "Station 19"); got != "第 02 集  Station 19" {
			t.Fatalf("%q heading = %q", name, got)
		}
		if empty := FilterEpisodes(hits, 1, 19, "Station 19", "Station.19.02.mkv"); len(empty) != 0 {
			t.Fatalf("%q: expected empty for ep 19", name)
		}
	}
}

func TestExplicitSeasonWinsOverRomanTitle(t *testing.T) {
	hits := FilterEpisodes(
		makeHits("Lupin III S01E02.ass", "Lupin III S03E02.ass", "Lupin III S01E03.ass"),
		1, 2, "Lupin III", "Lupin III S01E02.mkv",
	)
	if len(hits) != 1 || hits[0].Title != "Lupin III S01E02.ass" {
		t.Fatalf("got %v", hits)
	}
	if got := FormatHeading(&hits[0], "Lupin III S01E02", "Lupin III"); got != "S01E02  Lupin III" {
		t.Fatalf("heading = %q", got)
	}
	if s, ep, hasS, hasEp := SeasonEpisode("Lupin III 1x02.ass", "Lupin", true); !hasS || s != 1 || !hasEp || ep != 2 {
		t.Fatalf("got (%d,%d,%v,%v)", s, ep, hasS, hasEp)
	}
	if _, ep, hasS, hasEp := SeasonEpisode("Lupin III 02.ass", "Lupin III", true); hasS || !hasEp || ep != 2 {
		t.Fatalf("expected no season and ep=2, got hasS=%v ep=%d", hasS, ep)
	}
	if s, ep, hasS, hasEp := SeasonEpisode("Show II 02.ass", "Show", true); !hasS || s != 2 || !hasEp || ep != 2 {
		t.Fatalf("got (%d,%d,%v,%v)", s, ep, hasS, hasEp)
	}
}

func TestBracketedYearDoesNotHideEpisode(t *testing.T) {
	hits := FilterEpisodes(makeHits("Show [2024] [02].ass", "Show [2024] [03].ass"), 1, 2, "Show", "Show [2024] [02].mkv")
	if len(hits) != 1 || hits[0].Title != "Show [2024] [02].ass" {
		t.Fatalf("got %v", hits)
	}
	if _, ep, _, ok := SeasonEpisode("Show [2024][1000].srt", "Show", false); !ok || ep != 1000 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
	if _, ep, _, ok := SeasonEpisode("Show [2024].srt", "Show", true); !ok || ep != 2024 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
	if _, ep, _, ok := SeasonEpisode("Show [2024] [02] S01E03.ass", "Show", true); !ok || ep != 3 {
		t.Fatalf("got ep=%d ok=%v", ep, ok)
	}
}

func TestPreviewWordsInTitleAliasesAreNotTrailerTags(t *testing.T) {
	aliases := "示例电影|Trailer Park Boys: The Movie"
	full := "Trailer.Park.Boys.The.Movie.2006.ass"
	hits := FilterKind(makeHits(
		full,
		"Trailer.Park.Boys.The.Movie.2006.Trailer.ass",
		"Trailer Park Boys The Movie Teaser 2.srt",
		"Other.Trailer.ass",
		"示例电影 预告片.srt",
	), true, false, "示例电影", aliases)
	if len(hits) != 1 || hits[0].Title != full {
		t.Fatalf("got %v", hits)
	}
}

func TestFourDigitEpisodeFilenames(t *testing.T) {
	for _, name := range []string{
		"One Piece 1000.ass",
		"One Piece [1000].ass",
		"One Piece 第1000集.srt",
		"One Piece 1x1000.ass",
		"One Piece S01E1000.ass",
		"One.Piece.2024.1000.ass",
	} {
		hits := FilterEpisodes(makeHits(name, "One Piece 1001.ass", "One Piece S02E1000.srt"), 1, 1000, "One Piece", "")
		if len(hits) != 1 || hits[0].Title != name {
			t.Fatalf("%q: got %v", name, hits)
		}
		if h := FormatHeading(&hits[0], "One Piece S01E1000", "One Piece"); !strings.Contains(h, "1000") {
			t.Fatalf("%q heading = %q", name, h)
		}
	}
	if got := FileTitle("One.Piece.[1000].mkv"); got != "One Piece" {
		t.Fatalf("FileTitle = %q", got)
	}
	if _, _, _, ok := SeasonEpisode("Show.1080p.ass", "Show", true); ok {
		t.Fatalf("1080p should not be parsed as episode")
	}
}

func TestRankAndResultSummary(t *testing.T) {
	r := checkEpisodeFilter(
		1,
		"示例剧集 第2集",
		"示例剧集 S01E02",
		"[Group] Example Series [02].JPSC.ass",
		"Example Series [02v2]",
		"示例剧集 1080p",
	)
	if len(r) != 4 || !strings.HasSuffix(r[0], ".JPSC.ass") {
		t.Fatalf("got %v", r)
	}
	if got := FileTitle("[Group] Example Series ~Example~ [02][HEVC].strm"); got != "Example Series" {
		t.Fatalf("FileTitle = %q", got)
	}

	h := SubtitleHit{Title: "[Team] Example.S02E04.en.srt", Ext: "srt", DurationMs: 1422000, Action: ActionDownload}
	if got := FormatHeading(&h, "示例剧集 S01E02", "示例剧集"); got != "S02E04  示例剧集" {
		t.Fatalf("heading = %q", got)
	}
	if sum, _ := FormatSummary(&h, "", false); sum != "英语 · SRT · 23:42" {
		t.Fatalf("summary = %q", sum)
	}
	h.DurationMs = 0
	if sum, _ := FormatSummary(&h, "", true); sum != "英语 · SRT · 时长未知" {
		t.Fatalf("movie unknown summary = %q", sum)
	}
	if sum, _ := FormatSummary(&h, "", false); sum != "英语 · SRT" {
		t.Fatalf("tv unknown summary = %q", sum)
	}
}

func TestValidateCuesUTF8AndUTF16BOM(t *testing.T) {
	cases := []struct {
		sample string
		valid  bool
	}{
		{"1\n00:00:00,000 --> 00:00:04,000\n示例\n", true},
		{"[Events]\nDialogue: 0,0:00:00.00,0:00:04.00,Default,,0,0,0,,示例", true},
		{"<html>无字幕</html>", false},
		{"<html><!-- cached error --><body>Unavailable</body></html>", false},
		{"Dialogue: sign in", false},
		{"00:00:00,000 --> error", false},
		{"\uFEFF00:00:01,000 --> 00:00:03,000\r\nTest", true},
		{"WEBVTT\n\n00:01.000 --> 00:04.000 align:start\nTest", true},
		{"Dialogue: Marked=0,0:00:00.00,0:00:04.00,Default,,0,0,0,,Hi", true},
	}
	for _, tc := range cases {
		if got := HasValidCues([]byte(tc.sample)); got != tc.valid {
			t.Fatalf("UTF-8 HasValidCues(%q) = %v, want %v", tc.sample, got, tc.valid)
		}
		units := append([]uint16{0xFEFF}, utf16.Encode([]rune(tc.sample))...)
		le := make([]byte, len(units)*2)
		be := make([]byte, len(units)*2)
		for i, u := range units {
			binary.LittleEndian.PutUint16(le[i*2:], u)
			binary.BigEndian.PutUint16(be[i*2:], u)
		}
		if got := HasValidCues(le); got != tc.valid {
			t.Fatalf("UTF-16LE HasValidCues(%q) = %v, want %v", tc.sample, got, tc.valid)
		}
		if got := HasValidCues(be); got != tc.valid {
			t.Fatalf("UTF-16BE HasValidCues(%q) = %v, want %v", tc.sample, got, tc.valid)
		}
	}
}

// ---------- 2. BMP 解码转 PNG Data URI 测试 (24bpp / 8bpp / 1bpp + 正负高度) ----------

func makeTestBMP24(w, h int, topDown bool, px color.RGBA) []byte {
	rowStride := ((w*24 + 31) / 32) * 4
	pixSize := rowStride * h
	fileSize := 54 + pixSize
	buf := make([]byte, fileSize)
	buf[0], buf[1] = 'B', 'M'
	binary.LittleEndian.PutUint32(buf[2:6], uint32(fileSize))
	binary.LittleEndian.PutUint32(buf[10:14], 54)
	binary.LittleEndian.PutUint32(buf[14:18], 40)
	binary.LittleEndian.PutUint32(buf[18:22], uint32(w))
	heightVal := int32(h)
	if topDown {
		heightVal = -heightVal
	}
	binary.LittleEndian.PutUint32(buf[22:26], uint32(heightVal))
	binary.LittleEndian.PutUint16(buf[26:28], 1)
	binary.LittleEndian.PutUint16(buf[28:30], 24)
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			off := 54 + y*rowStride + x*3
			buf[off] = px.B
			buf[off+1] = px.G
			buf[off+2] = px.R
		}
	}
	return buf
}

func makeTestBMP8(w, h int) []byte {
	rowStride := ((w*8 + 31) / 32) * 4
	paletteSize := 2 * 4
	pixOff := 54 + paletteSize
	buf := make([]byte, pixOff+rowStride*h)
	buf[0], buf[1] = 'B', 'M'
	binary.LittleEndian.PutUint32(buf[2:6], uint32(len(buf)))
	binary.LittleEndian.PutUint32(buf[10:14], uint32(pixOff))
	binary.LittleEndian.PutUint32(buf[14:18], 40)
	binary.LittleEndian.PutUint32(buf[18:22], uint32(w))
	binary.LittleEndian.PutUint32(buf[22:26], uint32(h))
	binary.LittleEndian.PutUint16(buf[26:28], 1)
	binary.LittleEndian.PutUint16(buf[28:30], 8)
	binary.LittleEndian.PutUint32(buf[46:50], 2)
	// Palette[0] = red (BGR=0,0,255), Palette[1] = green (BGR=0,255,0)
	buf[54+2] = 0xff
	buf[54+4+1] = 0xff
	// bottom-up: row 0 in file is bottom row (y=h-1)
	buf[pixOff] = 1
	return buf
}

func makeTestBMP1(w, h int) []byte {
	rowStride := ((w*1 + 31) / 32) * 4
	pixOff := 54 + 2*4
	buf := make([]byte, pixOff+rowStride*h)
	buf[0], buf[1] = 'B', 'M'
	binary.LittleEndian.PutUint32(buf[2:6], uint32(len(buf)))
	binary.LittleEndian.PutUint32(buf[10:14], uint32(pixOff))
	binary.LittleEndian.PutUint32(buf[14:18], 40)
	binary.LittleEndian.PutUint32(buf[18:22], uint32(w))
	binary.LittleEndian.PutUint32(buf[22:26], uint32(h))
	binary.LittleEndian.PutUint16(buf[26:28], 1)
	binary.LittleEndian.PutUint16(buf[28:30], 1)
	binary.LittleEndian.PutUint32(buf[46:50], 2)
	// Palette[0]=black, Palette[1]=white
	buf[54+4], buf[54+5], buf[54+6] = 0xff, 0xff, 0xff
	buf[pixOff] = 0x80 // bit 7 set -> x=0 is white on bottom row
	return buf
}

func TestBMPToPNGDataURI(t *testing.T) {
	for _, tc := range []struct {
		name string
		data []byte
	}{
		{"24bpp-bottom-up", makeTestBMP24(3, 2, false, color.RGBA{R: 10, G: 20, B: 30, A: 255})},
		{"24bpp-top-down", makeTestBMP24(3, 2, true, color.RGBA{R: 100, G: 150, B: 200, A: 255})},
		{"8bpp-palette", makeTestBMP8(2, 2)},
		{"1bpp-palette", makeTestBMP1(4, 2)},
	} {
		uri, err := BMPToPNGDataURI(tc.data)
		if err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		if !strings.HasPrefix(uri, "data:image/png;base64,") {
			t.Fatalf("%s: unexpected prefix %q", tc.name, uri[:30])
		}
		rawPNG, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(uri, "data:image/png;base64,"))
		if err != nil {
			t.Fatalf("%s: base64 decode: %v", tc.name, err)
		}
		if _, err := png.Decode(bytes.NewReader(rawPNG)); err != nil {
			t.Fatalf("%s: png.Decode: %v", tc.name, err)
		}
	}
}

// ---------- 3. ZIP / RAR / 7z 解包与 Zip Slip 防护测试 ----------

func makeTestZip(t *testing.T, files map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, body := range files {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write([]byte(body)); err != nil {
			t.Fatal(err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestArchiveZipExtractAndZipSlipProtection(t *testing.T) {
	validSRT := "1\n00:00:01,000 --> 00:00:04,000\n你好世界\n"
	zipBytes := makeTestZip(t, map[string]string{
		"../../evil.srt":         validSRT,
		"__MACOSX/._hidden.srt":  validSRT,
		"readme.txt":             "not a subtitle",
		"broken.srt":             "<html>404</html>",
		"Show.S01E01.chs.srt":    validSRT,
		"Show.S01E02.chs.ass":    "[Events]\nDialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,第二集\n",
		"Show.S01E02.en.srt":     validSRT,
	})
	if got := DetectArchiveFormat("pack.bin", zipBytes); got != "zip" {
		t.Fatalf("DetectArchiveFormat = %q, want zip", got)
	}
	entries, err := ExtractArchiveSubtitles("zip", zipBytes)
	if err != nil {
		t.Fatalf("ExtractArchiveSubtitles: %v", err)
	}
	if len(entries) != 3 {
		t.Fatalf("expected 3 valid entries (ZipSlip/HTML/txt filtered), got %d", len(entries))
	}
	bestIdx, ordered := PickBestArchiveEntry(entries, 1, 2, "Show", "")
	if ordered[bestIdx].Name != "Show.S01E02.chs.ass" {
		t.Fatalf("expected Show.S01E02.chs.ass first, got %q", ordered[bestIdx].Name)
	}

	// 验证 RAR / 7z 魔数检测与防超大包
	if got := DetectArchiveFormat("a.bin", []byte{'R', 'a', 'r', '!', 0x1a, 0x07, 0x01, 0x00}); got != "rar" {
		t.Fatalf("rar magic detect failed: %q", got)
	}
	if got := DetectArchiveFormat("a.bin", []byte{'7', 'z', 0xbc, 0xaf, 0x27, 0x1c, 0x00}); got != "7z" {
		t.Fatalf("7z magic detect failed: %q", got)
	}
}

// ---------- 4. 六大字幕源 Mock 联调 + Cookie 持久化 + 去重/清理测试 ----------

func makeTempVideoFile(t *testing.T, size int) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "Sample.Movie.2025.mkv")
	data := make([]byte, size)
	for i := range data {
		data[i] = byte(i % 251)
	}
	if err := os.WriteFile(p, data, 0o644); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestAllSixProvidersWithMockServers(t *testing.T) {
	ctx := context.Background()
	validSRT := "1\n00:00:01,000 --> 00:00:04,000\n测试字幕\n"
	bmpBytes := makeTestBMP24(8, 4, false, color.RGBA{R: 12, G: 34, B: 56, A: 255})
	bmpDataURI := "data:image/bmp;base64," + base64.StdEncoding.EncodeToString(bmpBytes)

	// 1. Xunlei + Assrt + OpenSubtitles + Shooter mock server
	var srvURL string
	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/xunlei/oracle":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"code": 0,
				"data": []map[string]any{
					{
						"cid":       "ABC",
						"url":       srvURL + "/files/xl.srt",
						"ext":       "srt",
						"name":      "Example Show S01E02.chs.srt",
						"duration":  1420000,
						"languages": []string{"zh-CN", "en"},
					},
					{
						"cid":  "EVIL",
						"url":  "https://evil.example.com/bad.srt",
						"ext":  "srt",
						"name": "Example Show S01E02.evil.srt",
					},
				},
			})
		case strings.HasPrefix(r.URL.Path, "/xunlei/cid/"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"sublist": []map[string]any{
					{"scid": "1", "sname": "Example Show S01E02.cid.srt", "language": "简体", "surl": srvURL + "/files/xl_cid.srt"},
				},
			})
		case r.URL.Path == "/assrt/sub/search":
			if r.URL.Query().Get("token") == "" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 0,
				"sub": map[string]any{
					"subs": []map[string]any{
						{"id": 9527, "native_name": "Example Show S01E02 字幕包", "subtype": "ASS", "lang": map[string]any{"desc": "双语"}},
					},
				},
			})
		case r.URL.Path == "/assrt/sub/detail":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"status": 0,
				"sub": map[string]any{
					"subs": []map[string]any{
						{
							"id": 9527,
							"filelist": []map[string]any{
								{"f": "Example.Show.S01E02.chs.srt", "url": srvURL + "/files/assrt.srt", "s": "10KB"},
							},
						},
					},
				},
			})
		case r.URL.Path == "/os/login":
			_ = json.NewEncoder(w).Encode(map[string]any{"token": "jwt-123", "status": 200})
		case r.URL.Path == "/os/subtitles":
			if r.Header.Get("Api-Key") != "os-key" || !strings.HasPrefix(r.Header.Get("User-Agent"), "LinPlayer") {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": []map[string]any{
					{
						"id": "1",
						"attributes": map[string]any{
							"language":       "zh-cn",
							"download_count": 120,
							"release":        "Example.Show.S01E02.OS",
							"files":          []map[string]any{{"file_id": 7788, "file_name": "Example.Show.S01E02.srt"}},
						},
					},
				},
			})
		case r.URL.Path == "/os/download":
			w.Header().Set("X-Ratelimit-Remaining-Second", "4")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"link":      srvURL + "/files/os.srt",
				"remaining": 19,
			})
		case r.URL.Path == "/shooter":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"Delay": 0,
					"Desc":  "Sample.Movie.2025.shooter",
					"Files": []map[string]any{{"Ext": "srt", "Link": srvURL + "/files/shooter.srt"}},
				},
			})
		case r.URL.Path == "/files/os.srt":
			_, _ = w.Write([]byte("1\n00:00:02,000 --> 00:00:05,000\nOpenSubtitles 字幕\n"))
		case strings.HasPrefix(r.URL.Path, "/files/"):
			_, _ = w.Write([]byte(validSRT))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer apiSrv.Close()
	srvURL = apiSrv.URL
	parsedAPI, _ := url.Parse(apiSrv.URL)

	// 2. SubHD mock server (mirror1 returns 502, mirror2 succeeds with WeChat QR challenge -> verify -> download)
	subhdBad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer subhdBad.Close()

	var subhdGoodURL string
	subhdVerified := false
	subhdGood := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/search/"):
			_, _ = w.Write([]byte(`<a href="/d/mv123">Example Show</a>`))
		case r.URL.Path == "/d/mv123":
			_, _ = w.Write([]byte(`<a href="/a/sub456">Example Show S01E02 简英双语.srt</a>`))
		case r.URL.Path == "/api/sub/prepare-download":
			_ = json.NewEncoder(w).Encode(map[string]any{"success": true, "url": "/down/sub456"})
		case r.URL.Path == "/api/sub/down":
			if !subhdVerified {
				_ = json.NewEncoder(w).Encode(map[string]any{"success": false, "wechatRequired": true, "msg": "请先公众号验证"})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"success": true, "pass": true, "url": subhdGoodURL + "/dl/sub456.srt"})
		case r.URL.Path == "/api/wechat-gate/code":
			http.SetCookie(w, &http.Cookie{Name: "subhd_wechat", Value: "pending123", Path: "/"})
			_ = json.NewEncoder(w).Encode(map[string]any{"code": "294316"})
		case r.URL.Path == "/api/wechat-gate/status":
			subhdVerified = true
			http.SetCookie(w, &http.Cookie{Name: "subhd_session", Value: "ok123", Path: "/"})
			_ = json.NewEncoder(w).Encode(map[string]any{"verified": true})
		case r.URL.Path == "/public/images/wechat-qr.jpg":
			w.Header().Set("Content-Type", "image/bmp")
			_, _ = w.Write(bmpBytes)
		case r.URL.Path == "/dl/sub456.srt":
			_, _ = w.Write([]byte(validSRT))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer subhdGood.Close()
	subhdGoodURL = subhdGood.URL

	// 3. Zimuku mock server (404 WAF with BMP verifyimg -> verify hex -> cookie -> search/expand/download)
	var zimukuURL string
	zimukuSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if qHex := r.URL.Query().Get("security_verify_img"); qHex != "" {
			if qHex == hex.EncodeToString([]byte("ABCD")) {
				http.SetCookie(w, &http.Cookie{Name: "security_session_high_verify", Value: "verified_cookie", Path: "/"})
				_, _ = w.Write([]byte(`<script>YunSuoAutoJump();</script>`))
				return
			}
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`<html>网站访问认证页面<img class="verifyimg" src="` + bmpDataURI + `"/></html>`))
			return
		}
		if c, err := r.Cookie("security_session_high_verify"); err != nil || c.Value != "verified_cookie" {
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`<html>网站访问认证页面<img class="verifyimg" src="` + bmpDataURI + `"/></html>`))
			return
		}
		switch {
		case r.URL.Path == "/":
			_, _ = w.Write([]byte(`<html>Zimuku Home</html>`))
		case r.URL.Path == "/search":
			_, _ = w.Write([]byte(`<a href="/subs/888.html">Example Show</a>`))
		case r.URL.Path == "/subs/888.html":
			_, _ = w.Write([]byte(`<a href="/detail/999.html">Example Show S01E02.chs.srt</a>`))
		case r.URL.Path == "/detail/999.html":
			_, _ = w.Write([]byte(`<a href="/dld/999.html">下载</a>`))
		case r.URL.Path == "/dld/999.html":
			_, _ = w.Write([]byte(`<a href="` + zimukuURL + `/download/999.srt">线路1</a>`))
		case r.URL.Path == "/download/999.srt":
			_, _ = w.Write([]byte(validSRT))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer zimukuSrv.Close()
	zimukuURL = zimukuSrv.URL

	cacheDir := t.TempDir()
	svc := NewService(cacheDir)
	svc.xunleiSearchBase = apiSrv.URL + "/xunlei/oracle"
	svc.xunleiCIDBase = apiSrv.URL + "/xunlei/cid"
	svc.xunleiAllowedHost = parsedAPI.Hostname()
	svc.assrtBase = apiSrv.URL + "/assrt"
	svc.openSubtitlesBase = apiSrv.URL + "/os"
	svc.shooterURL = apiSrv.URL + "/shooter"
	svc.subHDMirrorsOverride = []string{subhdBad.URL, subhdGood.URL}
	svc.zimukuMirrorsOverride = []string{zimukuSrv.URL}

	cfg := config.DefaultOnlineSubPrefs()
	cfg.OpenSubtitlesAPIKey = "os-key"
	cfg.OpenSubtitlesUser = "u"
	cfg.OpenSubtitlesPass = "p"

	videoPath := makeTempVideoFile(t, 128*1024)

	// (a) 聚合搜索：并发命中 xunlei + assrt + opensubtitles + shooter
	allRes, err := svc.Search(ctx, cfg, SearchRequest{
		Source:     SourceAll,
		Query:      "Example Show S01E02",
		LocalPath:  videoPath,
		TMDBID:     "12345",
		Season:     1,
		Episode:    2,
		DurationMs: 1420000,
		SessionID:  "sess1",
	})
	if err != nil {
		t.Fatalf("Search all: %v", err)
	}
	seenSources := map[string]bool{}
	for _, h := range allRes.Hits {
		seenSources[h.Source] = true
	}
	for _, src := range []string{SourceXunlei, SourceAssrt, SourceOpenSubtitles, SourceShooter} {
		if !seenSources[src] {
			t.Fatalf("aggregate search missing source %q, got %v", src, seenSources)
		}
	}

	// (b) 下载 + 会话去重（第二次返回 duplicate）
	var xlHit, assrtHit, osHit SubtitleHit
	for _, h := range allRes.Hits {
		switch h.Source {
		case SourceXunlei:
			if xlHit.ID == "" {
				xlHit = h
			}
		case SourceAssrt:
			assrtHit = h
		case SourceOpenSubtitles:
			osHit = h
		}
	}
	dl1, err := svc.Download(ctx, cfg, DownloadRequest{Source: SourceXunlei, HitID: xlHit.ID, SessionID: "sess1"})
	if err != nil || dl1.Status != "ok" || dl1.LocalPath == "" {
		t.Fatalf("xunlei download: %+v err=%v", dl1, err)
	}
	dlDup, err := svc.Download(ctx, cfg, DownloadRequest{Source: SourceXunlei, HitID: xlHit.ID, SessionID: "sess1"})
	if err != nil || dlDup.Status != "duplicate" {
		t.Fatalf("expected duplicate, got %+v err=%v", dlDup, err)
	}

	// (c) Assrt 展开 filelist 单文件直链
	expAssrt, err := svc.Expand(ctx, cfg, ExpandRequest{Source: SourceAssrt, HitID: assrtHit.ID, SessionID: "sess1"})
	if err != nil || len(expAssrt.Hits) != 1 || expAssrt.Hits[0].Action != ActionDownload {
		t.Fatalf("assrt expand: %+v err=%v", expAssrt, err)
	}

	// (d) OpenSubtitles 下载 + 限流配额透出
	dlOS, err := svc.Download(ctx, cfg, DownloadRequest{Source: SourceOpenSubtitles, HitID: osHit.ID, SessionID: "sess_os"})
	if err != nil || dlOS.Status != "ok" || !strings.Contains(dlOS.Message, "19") {
		t.Fatalf("os download: %+v err=%v", dlOS, err)
	}

	// (e) SubHD 多镜像容灾 -> 展开 -> 公众号二维码 Challenge -> 提交验证码自动续跑下载
	shRes, err := svc.Search(ctx, cfg, SearchRequest{Source: SourceSubHD, Query: "Example Show", SessionID: "sess_sh"})
	if err != nil || len(shRes.Hits) != 1 {
		t.Fatalf("subhd search: %+v err=%v", shRes, err)
	}
	shExp, err := svc.Expand(ctx, cfg, ExpandRequest{Source: SourceSubHD, HitID: shRes.Hits[0].ID, SessionID: "sess_sh"})
	if err != nil || len(shExp.Hits) != 1 {
		t.Fatalf("subhd expand: %+v err=%v", shExp, err)
	}
	shDl, err := svc.Download(ctx, cfg, DownloadRequest{Source: SourceSubHD, HitID: shExp.Hits[0].ID, SessionID: "sess_sh"})
	if err != nil || shDl.Status != "challenge" || shDl.Challenge == nil || shDl.Challenge.Kind != ChallengeKindWechatQR {
		t.Fatalf("subhd challenge expected, got %+v err=%v", shDl, err)
	}
	if !strings.HasPrefix(shDl.Challenge.ImageDataURI, "data:image/png;base64,") {
		t.Fatalf("expected BMP QR converted to PNG Data URI, got %q", shDl.Challenge.ImageDataURI)
	}
	shVer, err := svc.VerifyChallenge(ctx, cfg, VerifyRequest{ChallengeID: shDl.Challenge.ChallengeID, Code: "123456"})
	if err != nil || !shVer.OK || shVer.LocalPath == "" {
		t.Fatalf("subhd verify expected auto-download, got %+v err=%v", shVer, err)
	}

	// (f) Zimuku WAF 图形验证码 -> 提交 hex -> 持久化 Cookie -> 新 Service 实例复用 Cookie 无感搜索下载
	zmkRes, err := svc.Search(ctx, cfg, SearchRequest{Source: SourceZimuku, Query: "Example Show", SessionID: "sess_zmk"})
	if err != nil || zmkRes.Challenge == nil || zmkRes.Challenge.Kind != ChallengeKindImageCaptcha {
		t.Fatalf("zimuku WAF challenge expected, got %+v err=%v", zmkRes, err)
	}
	if !strings.HasPrefix(zmkRes.Challenge.ImageDataURI, "data:image/png;base64,") {
		t.Fatalf("expected PNG Data URI, got %q", zmkRes.Challenge.ImageDataURI)
	}
	zmkVer, err := svc.VerifyChallenge(ctx, cfg, VerifyRequest{ChallengeID: zmkRes.Challenge.ChallengeID, Code: "ABCD"})
	if err != nil || !zmkVer.OK {
		t.Fatalf("zimuku verify failed: %+v err=%v", zmkVer, err)
	}

	// 重建 Service 实例验证 cookies.json 持久化生效
	svc2 := NewService(cacheDir)
	svc2.zimukuMirrorsOverride = []string{zimukuSrv.URL}
	zmkRes2, err := svc2.Search(ctx, cfg, SearchRequest{Source: SourceZimuku, Query: "Example Show", SessionID: "sess_zmk2"})
	if err != nil || zmkRes2.Challenge != nil || len(zmkRes2.Hits) != 1 {
		t.Fatalf("zimuku search after cookie reload: %+v err=%v", zmkRes2, err)
	}
	zmkExp, err := svc2.Expand(ctx, cfg, ExpandRequest{Source: SourceZimuku, HitID: zmkRes2.Hits[0].ID, SessionID: "sess_zmk2"})
	if err != nil || len(zmkExp.Hits) != 1 {
		t.Fatalf("zimuku expand: %+v err=%v", zmkExp, err)
	}
	zmkDl, err := svc2.Download(ctx, cfg, DownloadRequest{Source: SourceZimuku, HitID: zmkExp.Hits[0].ID, SessionID: "sess_zmk2"})
	if err != nil || zmkDl.Status != "ok" || zmkDl.LocalPath == "" {
		t.Fatalf("zimuku download: %+v err=%v", zmkDl, err)
	}

	// (g) SuggestZh 静默匹配中文
	sug, err := svc.SuggestZh(ctx, cfg, SuggestZhRequest{
		Query:      "Example Show S01E02",
		Season:     1,
		Episode:    2,
		DurationMs: 1420000,
		SessionID:  "sess_sug",
	})
	if err != nil || !sug.Found || sug.Hit == nil || !IsChineseLabel(sug.Hit.LangLabel) {
		t.Fatalf("SuggestZh: %+v err=%v", sug, err)
	}

	// (h) Cleanup 清理会话目录同时保留 cookies.json
	clean1 := svc.Cleanup(CleanupRequest{SessionID: "sess1"})
	if clean1.RemovedFiles < 1 {
		t.Fatalf("expected removed files >= 1, got %d", clean1.RemovedFiles)
	}
	_ = svc.Cleanup(CleanupRequest{})
	if _, err := os.Stat(filepath.Join(cacheDir, "cookies.json")); err != nil {
		t.Fatalf("cookies.json should be preserved across Cleanup: %v", err)
	}
}

func TestOnlineSubPrefsBackwardCompat(t *testing.T) {
	// 旧 config.json 没有 online_sub 字段时应返回默认 6 源且 auto_suggest_zh=false。
	p := config.ParsePrefs([]byte(`{"sub_enabled":true}`))
	osPrefs := p.OnlineSubOf()
	if len(osPrefs.EnabledSources) != 6 || osPrefs.AutoSuggestZh {
		t.Fatalf("unexpected default OnlineSubPrefs: %+v", osPrefs)
	}
}
