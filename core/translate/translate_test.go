package translate

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
)

func TestParseSubtitle_SRT_VTT_ASS_AndSmartStyleGuard(t *testing.T) {
	srt := `1
00:00:01,000 --> 00:00:03,500
<i>Winter is coming.</i>

2
00:00:04,000 --> 00:00:06,200
{\an8}Hold the door!

3
00:00:07,000 --> 00:00:08,000
♪ ♪
`
	doc, err := ParseSubtitle(srt, "srt")
	if err != nil {
		t.Fatalf("ParseSubtitle srt failed: %v", err)
	}
	if len(doc.Cues) != 3 {
		t.Fatalf("want 3 cues, got %d", len(doc.Cues))
	}
	if doc.Cues[0].Text != "Winter is coming." {
		t.Fatalf("HTML tag not stripped: %q", doc.Cues[0].Text)
	}
	if doc.Cues[1].PrefixTags != `{\an8}` {
		t.Fatalf("want {\\an8} preserved, got %q", doc.Cues[1].PrefixTags)
	}
	if !doc.Cues[2].SkipTranslate {
		t.Fatalf("music note cue should be skipped")
	}
	if doc.DetectedSrcLang != "eng" {
		t.Fatalf("want eng, got %q", doc.DetectedSrcLang)
	}
	if !ShouldApplyPresetStyle(doc, "eng", false) {
		t.Fatalf("plain non-Chinese SRT should apply preset style")
	}

	// 复杂多样式 ASS 在未开启 ForceStyle 时必须保留原样式
	complexASS := `[Script Info]
Title: Fancy FanSub
ScriptType: v4.00+
PlayResX: 1920
PlayResY: 1080

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Microsoft YaHei,60,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,20,1
Style: Sign,Microsoft YaHei,40,&H0000FFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,8,10,10,20,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Hello there
Dialogue: 0,0:00:02.00,0:00:04.00,Sign,,0,0,0,,{\pos(960,120)}Chapter 1
Dialogue: 0,0:00:03.00,0:00:05.00,Sign,,0,0,0,,{\p1}m 0 0 l 100 0 100 100 0 100{\p0}
`
	assDoc, err := ParseSubtitle(complexASS, "ass")
	if err != nil {
		t.Fatalf("ParseSubtitle ass failed: %v", err)
	}
	if !assDoc.HasComplexASS {
		t.Fatalf("expected HasComplexASS=true")
	}
	if !assDoc.Cues[2].SkipTranslate {
		t.Fatalf("vector drawing line should be skipped")
	}
	if ShouldApplyPresetStyle(assDoc, "eng", false) {
		t.Fatalf("complex ASS should NOT be overridden when ForceStyle=false")
	}
	if !ShouldApplyPresetStyle(assDoc, "eng", true) {
		t.Fatalf("complex ASS MUST be overridden when ForceStyle=true")
	}

	// 验证保留样式渲染不会破坏原有 [V4+ Styles]
	preserved := RenderASS(assDoc, map[int]string{1: "你好", 2: "第一章"}, RenderOptions{
		StylePreset:   1,
		LayoutOrder:   LayoutTransBottom,
		BilingualMode: ModeBilingual,
		ApplyPreset:   false,
	})
	if !strings.Contains(preserved, "Style: Sign,") || !strings.Contains(preserved, `{\pos(960,120)}Chapter 1\N第一章`) {
		t.Fatalf("preserved ASS lost style or positioning tag:\n%s", preserved)
	}
}

func TestRenderASS_FivePresetsAndTwoLayouts(t *testing.T) {
	doc, err := ParseSubtitle("1\n00:00:01,000 --> 00:00:04,000\nThe truth is out there.\n", "srt")
	if err != nil {
		t.Fatal(err)
	}
	trans := map[int]string{1: "真相就在那里。"}

	wantColorTokens := map[int][]string{
		1: {"&H004FD5FF", "&H00FFFFFF", "&H00000000"},
		2: {"&H00FFFFFF", "&H00000000"},
		3: {"&H00FFFFFF", "&H009D6BFF"},
	}

	for id := 1; id <= 3; id++ {
		// 方案 A：译文在下 72px (MarginV=10) · 原文在上 48px (MarginV=78)
		outA := RenderASS(doc, trans, RenderOptions{
			StylePreset:   id,
			LayoutOrder:   LayoutTransBottom,
			BilingualMode: ModeBilingual,
			ApplyPreset:   true,
			Title:         "Test",
		})
		for _, tok := range wantColorTokens[id] {
			if !strings.Contains(outA, tok) {
				t.Fatalf("style %d missing color %s:\n%s", id, tok, outA)
			}
		}
		if !strings.Contains(outA, "Style: Trans,Microsoft YaHei,72,") || !strings.Contains(outA, ",4,1\n") {
			t.Fatalf("style %d Layout A Trans should be 72px MarginV=4:\n%s", id, outA)
		}
		if !strings.Contains(outA, "Style: Orig,Segoe UI,56,") || !strings.Contains(outA, ",64,1\n") {
			t.Fatalf("style %d Layout A Orig should be 56px MarginV=64:\n%s", id, outA)
		}
		// 下层 Trans 必须先于上层 Orig 发射，防 libass 碰撞颠倒
		posTrans := strings.Index(outA, "Dialogue: 0,0:00:01.00,0:00:04.00,Trans,")
		posOrig := strings.Index(outA, "Dialogue: 0,0:00:01.00,0:00:04.00,Orig,")
		if posTrans < 0 || posOrig < 0 || posTrans > posOrig {
			t.Fatalf("style %d Layout A must emit bottom Trans before top Orig", id)
		}

		// 方案 B（默认）：译文在上 56px (MarginV=64) · 原文在下 72px (MarginV=4)
		outB := RenderASS(doc, trans, RenderOptions{
			StylePreset:   id,
			LayoutOrder:   LayoutTransTop,
			BilingualMode: ModeBilingual,
			ApplyPreset:   true,
		})
		if !strings.Contains(outB, "Style: Orig,Segoe UI,72,") || !strings.Contains(outB, "Style: Trans,Microsoft YaHei,56,") {
			t.Fatalf("style %d Layout B should have Orig 72px bottom and Trans 56px top:\n%s", id, outB)
		}
		posOrigB := strings.Index(outB, "Dialogue: 0,0:00:01.00,0:00:04.00,Orig,")
		posTransB := strings.Index(outB, "Dialogue: 0,0:00:01.00,0:00:04.00,Trans,")
		if posOrigB < 0 || posTransB < 0 || posOrigB > posTransB {
			t.Fatalf("style %d Layout B must emit bottom Orig before top Trans", id)
		}
	}
	outCustom := RenderASS(doc, trans, RenderOptions{
		StylePreset:   4,
		LayoutOrder:   LayoutTransTop,
		BilingualMode: ModeBilingual,
		ApplyPreset:   true,
		Title:         "Custom",
		CustomStyle: &CustomStyle{
			OrigFont:     "Consolas",
			TransFont:    "SimHei",
			OrigSize:     68,
			TransSize:    52,
			LineGap:      12,
			OrigColor:    "#FFE082",
			OrigOutline:  "#112233",
			TransColor:   "#E0F7FA",
			TransOutline: "#445566",
		},
	})
	if !strings.Contains(outCustom, "Style: Orig,Consolas,68,&H0082E0FF,&H000000FF,&H00332211,") {
		t.Fatalf("custom orig style mismatch:\n%s", outCustom)
	}
	if !strings.Contains(outCustom, "Style: Trans,SimHei,52,&H00FAF7E0,&H000000FF,&H00665544,") {
		t.Fatalf("custom trans style mismatch:\n%s", outCustom)
	}
}

func TestFlattenSingleLine(t *testing.T) {
	if got := flattenSingleLine("The following programme contains\nstrong language and adult humour."); got != "The following programme contains strong language and adult humour." {
		t.Fatalf("english flatten mismatch: %q", got)
	}
	if got := flattenSingleLine("以下节目包含\n粗口和成人幽默。"); got != "以下节目包含粗口和成人幽默。" {
		t.Fatalf("chinese flatten mismatch: %q", got)
	}
	if got := flattenSingleLine("- Hello\n- World"); got != "- Hello  - World" {
		t.Fatalf("dialogue speaker flatten mismatch: %q", got)
	}
	// RenderASS 输出不得含 \N
	doc := &Document{
		Format:          "srt",
		DetectedSrcLang: "eng",
		Cues: []Cue{
			{Index: 1, StartSec: 1, EndSec: 4, Text: "Line one\nLine two."},
		},
	}
	out := RenderASS(doc, map[int]string{1: "第一行\n第二行。"}, RenderOptions{
		StylePreset:   1,
		LayoutOrder:   LayoutTransTop,
		BilingualMode: ModeBilingual,
		ApplyPreset:   true,
	})
	if strings.Contains(out, `\N`) {
		t.Fatalf("RenderASS should flatten multi-line text without \\N:\n%s", out)
	}
	if !strings.Contains(out, "Line one Line two.") || !strings.Contains(out, "第一行第二行。") {
		t.Fatalf("RenderASS flattened lines missing:\n%s", out)
	}
	if !strings.Contains(out, "WrapStyle: 2\n") {
		t.Fatalf("RenderASS must set WrapStyle: 2 to forbid auto-wrapping:\n%s", out)
	}

	// 超长原文（例如 72px 英文双人对话 / ASR 长句）必须自动注入缩窄字号标签防止 WrapStyle: 2 下左右裁切
	longOrig := "- Oh, aye, yeah.  - Some of the mad stories he was coming out with, I thought you'd get a buzz."
	docLong := &Document{
		Format:          "srt",
		DetectedSrcLang: "eng",
		Cues: []Cue{
			{Index: 1, StartSec: 1, EndSec: 4, Text: longOrig},
			{Index: 2, StartSec: 5, EndSec: 7, Text: "Short line."},
		},
	}
	outLong := RenderASS(docLong, map[int]string{1: "哦，是吗，他讲的那些离谱故事可太有意思了。", 2: "短句。"}, RenderOptions{
		StylePreset:   1,
		LayoutOrder:   LayoutTransTop,
		BilingualMode: ModeBilingual,
		ApplyPreset:   true,
	})
	if !strings.Contains(outLong, `{\fs`) {
		t.Fatalf("expected long original line to receive {\\fs...} fit tag:\n%s", outLong)
	}
	if strings.Contains(outLong, `{\fs`+"48}") || !strings.Contains(outLong, "Dialogue: 0,0:00:05.00,0:00:07.00,Orig,,0,0,0,,Short line.\n") {
		t.Fatalf("short line should keep full style size without fit tag:\n%s", outLong)
	}
}

func TestEmbySubtitleFilename(t *testing.T) {
	cases := []struct {
		media, tgt, src string
		bi              bool
		fmt             string
		want            string
	}{
		{"Breaking.Bad.S01E01.1080p.BluRay.x264.mkv", "zh-CN", "eng", true, "ass", "Breaking.Bad.S01E01.1080p.BluRay.x264.chs_eng.ass"},
		{"Sousou.no.Frieren.S01E01.mp4", "zh-CN", "jpn", true, "ass", "Sousou.no.Frieren.S01E01.chs_jpn.ass"},
		{"Dune.Part.Two.2024.2160p.mkv", "zh-CN", "eng", false, "ass", "Dune.Part.Two.2024.2160p.chs.ass"},
		{"Dune.Part.Two.2024.2160p.strm", "zh-TW", "eng", true, "srt", "Dune.Part.Two.2024.2160p.cht_eng.srt"},
	}
	for _, tc := range cases {
		got := EmbySubtitleFilename(tc.media, tc.tgt, tc.src, tc.bi, tc.fmt)
		if got != tc.want {
			t.Fatalf("EmbySubtitleFilename(%q) = %q, want %q", tc.media, got, tc.want)
		}
	}
}

func TestClient_SplitRetryAndRateLimitBackoff(t *testing.T) {
	var calls int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			// 第 1 次模拟 429 限流
			w.Header().Set("Retry-After", "0")
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"error":{"message":"rate limited"}}`))
			return
		}
		var body struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		var payload struct {
			Items []BatchItem `json:"items"`
		}
		_ = json.Unmarshal([]byte(body.Messages[1].Content), &payload)

		// 当一次发 4 条时故意只回 3 条，触发自动二分拆批重试
		if len(payload.Items) > 2 {
			out := []map[string]any{
				{"id": payload.Items[0].ID, "t": "译文-" + payload.Items[0].Text},
			}
			b, _ := json.Marshal(out)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"model": "mock-model",
				"choices": []map[string]any{
					{"message": map[string]any{"content": string(b)}},
				},
			})
			return
		}
		out := make([]map[string]any, 0, len(payload.Items))
		for _, it := range payload.Items {
			out = append(out, map[string]any{"id": it.ID, "t": "译文-" + it.Text})
		}
		b, _ := json.Marshal(out)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"model": "mock-model",
			"choices": []map[string]any{
				{"message": map[string]any{"content": string(b)}},
			},
		})
	}))
	defer srv.Close()

	cli := &Client{HTTP: srv.Client()}
	cfg := Config{
		Provider: ProviderCustom,
		BaseURL:  srv.URL,
		APIKey:   "test-key",
		Model:    "mock-model",
	}
	res, err := cli.TranslateBatch(context.Background(), cfg, BatchRequest{
		TargetLang: "zh-CN",
		Items: []BatchItem{
			{ID: 1, Text: "A"},
			{ID: 2, Text: "B"},
			{ID: 3, Text: "C"},
			{ID: 4, Text: "D"},
		},
	})
	if err != nil {
		t.Fatalf("TranslateBatch failed: %v", err)
	}
	if len(res) != 4 || res[4] != "译文-D" {
		t.Fatalf("unexpected split result: %#v", res)
	}
	if atomic.LoadInt32(&calls) < 4 {
		t.Fatalf("expected 429 retry + split calls, got %d calls", calls)
	}
}

func TestScheduler_PriorityWindowAndCache(t *testing.T) {
	var firstBatchIDs []int
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		var payload struct {
			Items []BatchItem `json:"items"`
		}
		_ = json.Unmarshal([]byte(body.Messages[1].Content), &payload)
		if firstBatchIDs == nil {
			for _, it := range payload.Items {
				firstBatchIDs = append(firstBatchIDs, it.ID)
			}
		}
		out := make([]map[string]any, 0, len(payload.Items))
		for _, it := range payload.Items {
			out = append(out, map[string]any{"id": it.ID, "t": "中:" + it.Text})
		}
		b, _ := json.Marshal(out)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"model": "mock-model",
			"choices": []map[string]any{
				{"message": map[string]any{"content": string(b)}},
			},
		})
	}))
	defer srv.Close()

	doc := &Document{
		Format: "srt",
		Cues: []Cue{
			{Index: 1, StartSec: 1, EndSec: 5, Text: "Line 1"},
			{Index: 2, StartSec: 6, EndSec: 10, Text: "Line 2"},
			{Index: 3, StartSec: 100, EndSec: 110, Text: "Line 3"},
			{Index: 4, StartSec: 115, EndSec: 125, Text: "Line 4"},
			{Index: 5, StartSec: 500, EndSec: 510, Text: "Line 5"},
		},
	}

	cli := &Client{HTTP: srv.Client()}
	cfg := Config{Provider: ProviderCustom, BaseURL: srv.URL, APIKey: "k", Model: "mock", Concurrency: 2}
	res, err := RunSchedule(context.Background(), ScheduleOptions{
		Doc:         doc,
		Config:      cfg,
		StartPosSec: 105, // 当前播放到 105s，应最先翻译 Batch [3,4]
		MaxEndSec:   200, // 仅缓存到 200s，不应翻译 500s 的 Line 5
		Batch:       BatchConfig{MaxItemsPerBatch: 2},
		Client:      cli,
	})
	if err != nil {
		t.Fatalf("RunSchedule failed: %v", err)
	}
	if len(firstBatchIDs) == 0 || firstBatchIDs[0] != 3 {
		t.Fatalf("expected batch starting at cue 3 first, got %v", firstBatchIDs)
	}
	if res.Translated != 4 || res.Translations[5] != "" {
		t.Fatalf("MaxEndSec window not respected: translated=%d, line5=%q", res.Translated, res.Translations[5])
	}

	// 测试缓存落盘与读取
	tmpDir := t.TempDir()
	key := CacheKey(doc, "zh-CN", "")
	if err := SaveCachedTranslations(tmpDir, key, CachedTranslations{
		TargetLang:   "zh-CN",
		TotalCues:    4,
		Complete:     true,
		Translations: res.Translations,
	}); err != nil {
		t.Fatalf("SaveCachedTranslations failed: %v", err)
	}
	loaded, ok := LoadCachedTranslations(tmpDir, key)
	if !ok || !loaded.Complete || loaded.Translations[3] != "中:Line 3" {
		t.Fatalf("LoadCachedTranslations mismatch: ok=%v, loaded=%#v", ok, loaded)
	}
}

// TestLiveDeepSeekE2E 使用环境变量 LP_TEST_DS_API_URL / LP_TEST_DS_API_KEY 进行真实 DeepSeek 官方 API 端到端测试。
// 未设置环境变量时自动跳过，确保 Key 绝不硬编码进仓库。
func TestLiveDeepSeekE2E(t *testing.T) {
	apiKey := strings.TrimSpace(os.Getenv("LP_TEST_DS_API_KEY"))
	if apiKey == "" {
		t.Skip("未设置 LP_TEST_DS_API_KEY，跳过真实 DeepSeek API 端到端测试")
	}
	baseURL := strings.TrimSpace(os.Getenv("LP_TEST_DS_API_URL"))
	if baseURL == "" {
		baseURL = "https://api.deepseek.com"
	}
	model := strings.TrimSpace(os.Getenv("LP_TEST_DS_MODEL"))
	if model == "" {
		model = "deepseek-chat"
	}

	cfg := Config{
		Provider:      ProviderDeepSeek,
		BaseURL:       baseURL,
		APIKey:        apiKey,
		Model:         model,
		TargetLang:    "zh-CN",
		StylePreset:   1,
		LayoutOrder:   LayoutTransBottom,
		BilingualMode: ModeBilingual,
		Concurrency:   2,
		Glossary:      "Winterfell=临冬城\nNight's Watch=守夜人",
	}

	cli := NewClient()
	ctx := context.Background()

	// 1. 连通性实测
	tr, err := cli.TestConnection(ctx, cfg)
	if err != nil {
		t.Fatalf("DeepSeek TestConnection 失败: %v", err)
	}
	t.Logf("[LIVE] TestConnection OK: model=%s latency=%dms reply=%q", tr.Model, tr.LatencyMS, tr.Reply)

	// 2. 英文影视 SRT 真实调度翻译 + 术语表 + 滑窗上下文实测
	enSRT := `1
00:00:01,000 --> 00:00:04,200
Winter is coming, and we must return to Winterfell.

2
00:00:04,500 --> 00:00:08,000
The Night's Watch has guarded the Wall for thousands of years.

3
00:00:08,500 --> 00:00:11,800
Do you really believe the stories about the White Walkers?

4
00:00:12,000 --> 00:00:15,500
A man who passes the sentence should swing the sword.

5
00:00:16,000 --> 00:00:19,500
Tell your mother I will be back before the first snow falls.

6
00:00:20,000 --> 00:00:23,200
No matter what happens tonight, stay close to the gates of Winterfell.
`
	docEN, err := ParseSubtitle(enSRT, "srt")
	if err != nil {
		t.Fatalf("ParseSubtitle EN failed: %v", err)
	}
	var batchEvents int
	resEN, err := RunSchedule(ctx, ScheduleOptions{
		Doc:         docEN,
		Config:      cfg,
		MediaTitle:  "Game.of.Thrones.S01E01.1080p.BluRay.x264.mkv",
		StartPosSec: 0,
		Batch:       BatchConfig{MaxItemsPerBatch: 3, ContextLines: 3},
		Client:      cli,
		OnBatchDone: func(snapshot map[int]string, done, total int, firstReady bool) {
			batchEvents++
			t.Logf("[LIVE] EN batch callback #%d: done=%d/%d firstReady=%v", batchEvents, done, total, firstReady)
		},
	})
	if err != nil {
		t.Fatalf("DeepSeek EN RunSchedule 失败: %v", err)
	}
	if !resEN.Complete || resEN.Translated != 6 {
		t.Fatalf("want 6 translated complete, got %d complete=%v", resEN.Translated, resEN.Complete)
	}
	for _, c := range docEN.Cues {
		t.Logf("[LIVE] EN #%d: %q => %q", c.Index, c.Text, resEN.Translations[c.Index])
	}
	if !strings.Contains(resEN.Translations[1], "临冬城") {
		t.Fatalf("术语表 Winterfell=临冬城 未生效: %q", resEN.Translations[1])
	}
	if !strings.Contains(resEN.Translations[2], "守夜人") {
		t.Fatalf("术语表 Night's Watch=守夜人 未生效: %q", resEN.Translations[2])
	}

	// 3. 日文动画 SRT 真实翻译 + Emby 规范命名实测
	jaSRT := `1
00:00:01,000 --> 00:00:04,000
勇者ヒンメルならそうした。

2
00:00:04,500 --> 00:00:08,000
たった十年一緒に旅をしただけなのに。
`
	docJA, err := ParseSubtitle(jaSRT, "srt")
	if err != nil {
		t.Fatalf("ParseSubtitle JA failed: %v", err)
	}
	if docJA.DetectedSrcLang != "jpn" {
		t.Fatalf("want jpn, got %q", docJA.DetectedSrcLang)
	}
	resJA, err := RunSchedule(ctx, ScheduleOptions{
		Doc:        docJA,
		Config:     cfg,
		MediaTitle: "Sousou.no.Frieren.S01E01.1080p.mkv",
		Client:     cli,
	})
	if err != nil {
		t.Fatalf("DeepSeek JA RunSchedule 失败: %v", err)
	}
	for _, c := range docJA.Cues {
		t.Logf("[LIVE] JA #%d: %q => %q", c.Index, c.Text, resJA.Translations[c.Index])
	}
	embyName := EmbySubtitleFilename("Sousou.no.Frieren.S01E01.1080p.mkv", cfg.TargetLang, docJA.DetectedSrcLang, true, "ass")
	if embyName != "Sousou.no.Frieren.S01E01.1080p.chs_jpn.ass" {
		t.Fatalf("Emby filename mismatch: %q", embyName)
	}

	// 4. 若指定 LP_TEST_OUT_DIR，写出真实翻译生成的 5 套 ASS 供 FFmpeg 渲染验证
	if outDir := strings.TrimSpace(os.Getenv("LP_TEST_OUT_DIR")); outDir != "" {
		_ = os.MkdirAll(outDir, 0o755)
		ass1 := RenderASS(docEN, resEN.Translations, RenderOptions{
			StylePreset:   1,
			LayoutOrder:   LayoutTransBottom,
			BilingualMode: ModeBilingual,
			ApplyPreset:   true,
			Title:         "Game.of.Thrones.S01E01",
		})
		enName := EmbySubtitleFilename("Game.of.Thrones.S01E01.1080p.BluRay.x264.mkv", cfg.TargetLang, docEN.DetectedSrcLang, true, "ass")
		if err := WriteFileAtomic(filepath.Join(outDir, enName), []byte(ass1)); err != nil {
			t.Fatalf("write live EN ass failed: %v", err)
		}
		assJA := RenderASS(docJA, resJA.Translations, RenderOptions{
			StylePreset:   2,
			LayoutOrder:   LayoutTransTop,
			BilingualMode: ModeBilingual,
			ApplyPreset:   true,
			Title:         "Sousou.no.Frieren.S01E01",
		})
		if err := WriteFileAtomic(filepath.Join(outDir, embyName), []byte(assJA)); err != nil {
			t.Fatalf("write live JA ass failed: %v", err)
		}
		t.Logf("[LIVE] 已导出真实译文 ASS 到 %s: %s, %s", outDir, enName, embyName)
	}
}

func TestSplitLongCues(t *testing.T) {
	srt := `1
00:00:01,000 --> 00:00:03,000
- How are you?
- Good.

2
00:00:04,000 --> 00:00:05,700
- What did you tell him earlier?
- Nothing at all, I swear to you.

3
00:00:06,000 --> 00:00:09,200
- Where are you?
- At home.

4
00:00:11,000 --> 00:00:15,500
- Oh, aye, yeah.
- Some of the mad stories he was coming out with yesterday.

5
00:00:16,000 --> 00:00:20,000
When are you dropping
- the nipper back?
- Couple of hours.

6
00:00:21,000 --> 00:00:26,000
I told him we should leave early in the morning, because the weather forecast said heavy rain all day.
`
	doc, err := ParseSubtitle(srt, "srt")
	if err != nil {
		t.Fatal(err)
	}
	SplitLongCues(doc)

	// 1. 短轴(2.0s) + 字数少 -> 不拆 (1)
	// 2. 短轴(1.7s) + 字数多 -> 不拆，保整段停留防闪屏 (1)
	// 3. 长轴(3.2s) + 字数少(26字) -> 不拆，避免音画延迟且单行放得下 (1)
	// 4. 长轴(4.5s) + 字数多 -> 拆为 2 条 (2)
	// 5. 长轴(4.0s) + 假换行合并+对话(>46字) -> 拆为 2 条 (2)
	// 6. 长轴(5.0s) + 超长单句 -> 拆为 2 条 (2)
	if len(doc.Cues) != 9 {
		t.Fatalf("期望拆分后共 9 条字幕，实际 %d 条: %+v", len(doc.Cues), doc.Cues)
	}
	if doc.Cues[0].EndSec != 3.0 || doc.Cues[1].EndSec != 5.7 || doc.Cues[2].EndSec != 9.2 {
		t.Fatalf("短轴或字数少的字幕不应被拆分: c0=%+v c1=%+v c2=%+v", doc.Cues[0], doc.Cues[1], doc.Cues[2])
	}
	if doc.Cues[3].Text != "- Oh, aye, yeah." || doc.Cues[4].Text != "- Some of the mad stories he was coming out with yesterday." {
		t.Fatalf("长轴+字数多对话应拆分: %q | %q", doc.Cues[3].Text, doc.Cues[4].Text)
	}
	if doc.Cues[5].Text != "When are you dropping the nipper back?" || doc.Cues[6].Text != "- Couple of hours." {
		t.Fatalf("假换行合并+对话拆分不对: %q | %q", doc.Cues[5].Text, doc.Cues[6].Text)
	}
	if !strings.Contains(doc.Cues[7].Text, "morning,") || !strings.HasPrefix(doc.Cues[8].Text, "because ") {
		t.Fatalf("超长单句断句位置不对: %q | %q", doc.Cues[7].Text, doc.Cues[8].Text)
	}
	for _, c := range doc.Cues {
		if c.EndSec-c.StartSec < 0.90 {
			t.Fatalf("拆分后出现过短字幕 (<0.9s): %+v", c)
		}
	}
}

func TestMediaCueCacheAndSeekDynamicSchedule(t *testing.T) {
	dir := t.TempDir()
	key := MediaCacheKey("Brassic.S01E01", "eng", "zh-CN", "")
	rec := &MediaCueCache{
		TargetLang: "zh-CN",
		Entries: map[string]MediaCueEntry{
			CueSignature(Cue{StartSec: 120, EndSec: 123, Text: "Back at 2 min."}): {
				StartSec: 120, EndSec: 123, Text: "Back at 2 min.", Trans: "回到两分钟。",
			},
		},
	}
	if err := SaveMediaCueCache(dir, key, rec); err != nil {
		t.Fatalf("SaveMediaCueCache failed: %v", err)
	}
	loaded := LoadMediaCueCache(dir, key)
	if len(loaded.Entries) != 1 {
		t.Fatalf("LoadMediaCueCache mismatch: %+v", loaded)
	}

	// 验证并发调度途中 Seek 跳转（0s -> 600s），下一批立刻优先翻译 600s 附近分片
	var muCalls []float64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		var payload struct {
			Items []BatchItem `json:"items"`
		}
		_ = json.Unmarshal([]byte(body.Messages[1].Content), &payload)
		out := make([]map[string]any, 0, len(payload.Items))
		for _, it := range payload.Items {
			out = append(out, map[string]any{"id": it.ID, "t": "译:" + it.Text})
		}
		b, _ := json.Marshal(out)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"model":   "mock",
			"choices": []map[string]any{{"message": map[string]any{"content": string(b)}}},
		})
	}))
	defer srv.Close()

	doc := &Document{
		Format: "srt",
		Cues: []Cue{
			{Index: 1, StartSec: 10, EndSec: 12, Text: "c1"},
			{Index: 2, StartSec: 300, EndSec: 302, Text: "c2"},
			{Index: 3, StartSec: 600, EndSec: 602, Text: "c3"},
		},
	}
	var livePos atomic.Int64
	livePos.Store(10)
	res, err := RunSchedule(context.Background(), ScheduleOptions{
		Doc: doc,
		Config: Config{
			APIKey:      "k",
			BaseURL:     srv.URL,
			Model:       "mock",
			TargetLang:  "zh-CN",
			Concurrency: 1,
		},
		StartPosSec: 10,
		GetPosSec:   func() float64 { return float64(livePos.Load()) },
		Batch:       BatchConfig{MaxItemsPerBatch: 1},
		OnBatchDone: func(snapshot map[int]string, done, total int, firstReady bool) {
			if done == 1 {
				// 第 1 批（10s）完成后模拟用户 Seek 到 600s
				livePos.Store(600)
			}
			for id := range snapshot {
				muCalls = append(muCalls, doc.Cues[id-1].StartSec)
			}
		},
	})
	if err != nil || !res.Complete {
		t.Fatalf("RunSchedule failed: err=%v res=%+v", err, res)
	}
	// 在 done==2 时，应已包含 600s（而不是先跑 300s）
	found600 := false
	for _, s := range muCalls[:3] {
		if s == 600 {
			found600 = true
		}
	}
	if !found600 {
		t.Fatalf("Seek 到 600s 后应优先调度 600s 分片，实际顺序轨迹: %v", muCalls)
	}
}
