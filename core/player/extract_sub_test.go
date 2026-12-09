package player

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"linplayer/core/transcribe"
	"linplayer/core/translate"
)

func TestSelectCachedTimeWindow(t *testing.T) {
	spans := [][2]float64{
		{0.0, 0.15},  // 0s ~ 150s
		{0.40, 0.65}, // 400s ~ 650s
	}
	s, e, ok := selectCachedTimeWindow(spans, 1000, 480)
	if !ok || s < 399 || s > 401 || e < 649 || e > 651 {
		t.Fatalf("expected [400, 650], got [%.1f, %.1f] ok=%v", s, e, ok)
	}
	s2, e2, ok2 := selectCachedTimeWindow(spans, 1000, 30)
	if !ok2 || s2 != 0 || e2 < 149 || e2 > 151 {
		t.Fatalf("expected [0, 150], got [%.1f, %.1f] ok=%v", s2, e2, ok2)
	}
}

func TestExtractSubtitleWithFFmpeg_RealMKV(t *testing.T) {
	ffmpeg := transcribe.ResolveFFmpeg("")
	if ffmpeg == "" {
		const devFFmpeg = `D:\WorkProgram\_toolchain\ffmpeg\ffmpeg-9.0.2-essentials_build\bin\ffmpeg.exe`
		if _, err := os.Stat(devFFmpeg); err == nil {
			ffmpeg = devFFmpeg
		}
	}
	if ffmpeg == "" {
		t.Skip("未找到 ffmpeg，跳过真实 MKV 内封字幕抽取测试")
	}

	dir := t.TempDir()
	srtPath := filepath.Join(dir, "en.srt")
	srtContent := `1
00:00:00,500 --> 00:00:02,500
First embedded subtitle line.

2
00:00:03,000 --> 00:00:05,500
Second embedded subtitle line.

3
00:00:07,000 --> 00:00:09,000
Third line near the end.
`
	if err := os.WriteFile(srtPath, []byte(srtContent), 0o644); err != nil {
		t.Fatal(err)
	}

	mkvPath := filepath.Join(dir, "sample.mkv")
	cmd := exec.Command(ffmpeg,
		"-y", "-hide_banner", "-loglevel", "error",
		"-f", "lavfi", "-i", "color=c=black:s=320x180:d=10",
		"-i", srtPath,
		"-c:v", "mpeg4", "-c:s", "srt",
		mkvPath,
	)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("合成测试 MKV 失败: %v\n%s", err, string(out))
	}

	// 1. 全轨提取
	full, err := ExtractSubtitleWithFFmpeg(context.Background(), ffmpeg, mkvPath, -1, 0, "srt", 0, 0)
	if err != nil {
		t.Fatalf("全轨提取失败: %v", err)
	}
	if !strings.Contains(full, "First embedded subtitle line.") || !strings.Contains(full, "Third line near the end.") {
		t.Fatalf("全轨提取内容不完整:\n%s", full)
	}

	// 2. 模拟本地缓存窗口 [0s, 6s] 局部提取（只抽已缓存区间，不碰未缓存段）
	partial, err := ExtractSubtitleWithFFmpeg(context.Background(), ffmpeg, mkvPath, -1, 0, "srt", 0, 6)
	if err != nil {
		t.Fatalf("窗口区间提取失败: %v", err)
	}
	if !strings.Contains(partial, "Second embedded subtitle line.") {
		t.Fatalf("窗口内字幕缺失:\n%s", partial)
	}
	if strings.Contains(partial, "Third line near the end.") {
		t.Fatalf("超出缓存窗口 [0s, 6s] 的字幕不应被提取:\n%s", partial)
	}
	t.Logf("[OK] MKV 内封全轨与 [0s,6s] 缓存窗口提取实测通过")
}

func TestMergeExtractedCuesAndAITrackGuard(t *testing.T) {
	base := &translate.Document{
		Format: "srt",
		Cues: []translate.Cue{
			{Index: 1, StartSec: 1.0, EndSec: 4.0, Text: "Hello"},
			{Index: 2, StartSec: 10.0, EndSec: 13.0, Text: "World"},
		},
	}
	baseTrans := map[int]string{1: "你好", 2: "世界"}

	incoming := &translate.Document{
		Format: "srt",
		Cues: []translate.Cue{
			{Index: 1, StartSec: 1.02, EndSec: 4.0, Text: "Hello"}, // 重复，不应覆盖
			{Index: 2, StartSec: 5.0, EndSec: 8.0, Text: "Middle"},
			{Index: 3, StartSec: 20.0, EndSec: 23.0, Text: "Later"},
		},
	}

	added := mergeExtractedCues(base, baseTrans, incoming)
	if added != 2 {
		t.Fatalf("expected 2 added cues, got %d", added)
	}
	if len(base.Cues) != 4 {
		t.Fatalf("expected 4 total cues, got %d", len(base.Cues))
	}
	// 按 StartSec 排好序后：1=Hello(已翻), 2=Middle(未翻), 3=World(已翻), 4=Later(未翻)
	if baseTrans[1] != "你好" || baseTrans[3] != "世界" || baseTrans[2] != "" || baseTrans[4] != "" {
		t.Fatalf("translations misaligned after merge: %#v", baseTrans)
	}

	// AI 字幕轨防套娃守卫
	if !isAITranslatedTrack(&mpvSubTrack{ID: 5, Title: "AI 翻译 · 欧美剧经典双语"}, 0) {
		t.Fatalf("expected AI title track to be detected")
	}
	if !isAITranslatedTrack(&mpvSubTrack{ID: 9, Title: "Any"}, 9) {
		t.Fatalf("expected mountedSubID track to be detected")
	}
	if isAITranslatedTrack(&mpvSubTrack{ID: 1, Title: "English"}, 9) {
		t.Fatalf("original English track should not be treated as AI track")
	}
}

func TestExtractSubtitleWithFFmpeg_CachedHTTP(t *testing.T) {
	ffmpeg := transcribe.ResolveFFmpeg("")
	if ffmpeg == "" {
		const devFFmpeg = `D:\WorkProgram\_toolchain\ffmpeg\ffmpeg-9.0.2-essentials_build\bin\ffmpeg.exe`
		if _, err := os.Stat(devFFmpeg); err == nil {
			ffmpeg = devFFmpeg
		}
	}
	if ffmpeg == "" {
		t.Skip("未找到 ffmpeg")
	}

	dir := t.TempDir()
	srtPath := filepath.Join(dir, "en.srt")
	var sb strings.Builder
	for i := 1; i <= 10; i++ {
		s := (i - 1) * 5
		fmt.Fprintf(&sb, "%d\n00:00:%02d,500 --> 00:00:%02d,500\nLine %d\n\n", i, s, s+3, i)
	}
	if err := os.WriteFile(srtPath, []byte(sb.String()), 0o644); err != nil {
		t.Fatal(err)
	}

	mkvPath := filepath.Join(dir, "sample.mkv")
	cmd := exec.Command(ffmpeg,
		"-y", "-hide_banner", "-loglevel", "error",
		"-f", "lavfi", "-i", "color=c=black:s=320x180:d=50",
		"-i", srtPath,
		"-c:v", "mpeg4", "-c:s", "srt",
		mkvPath,
	)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("合成 MKV 失败: %v\n%s", err, string(out))
	}
	data, err := os.ReadFile(mkvPath)
	if err != nil {
		t.Fatal(err)
	}
	// 只暴露前 60% 字节，后续返回 416（模拟 prefetch.Handle.CachedURL）
	cachedEnd := int64(len(data) * 60 / 100)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rng := r.Header.Get("Range")
		start := int64(0)
		end := cachedEnd - 1
		if strings.HasPrefix(rng, "bytes=") {
			parts := strings.Split(strings.TrimPrefix(rng, "bytes="), "-")
			if v, err := strconv.ParseInt(parts[0], 10, 64); err == nil {
				start = v
			}
			if len(parts) > 1 && parts[1] != "" {
				if v, err := strconv.ParseInt(parts[1], 10, 64); err == nil && v < end {
					end = v
				}
			}
		}
		if start >= cachedEnd {
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
			return
		}
		if end >= cachedEnd {
			end = cachedEnd - 1
		}
		w.Header().Set("Accept-Ranges", "bytes")
		w.Header().Set("Content-Type", "video/x-matroska")
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, len(data)))
		w.Header().Set("Connection", "close")
		w.WriteHeader(http.StatusPartialContent)
		_, _ = w.Write(data[start : end+1])
	}))
	defer srv.Close()

	// 1. startSec=0, endSec=25
	out1, err1 := ExtractSubtitleWithFFmpeg(context.Background(), ffmpeg, srv.URL+"/cached", -1, 0, "srt", 0, 25)
	if err1 != nil || !strings.Contains(out1, "Line 5") {
		t.Fatalf("t=0..25 expected Line 1..5, got err=%v out:\n%s", err1, out1)
	}

	// 2. startSec=10, endSec=25 (模拟 MKV Cues 在未缓存文件尾时带 -ss 退化：maxEnd < tStart-5s 时应触发兜底回退 0..0)
	out2, err2 := ExtractSubtitleWithFFmpeg(context.Background(), ffmpeg, srv.URL+"/cached", -1, 0, "srt", 10, 25)
	max2 := maxExtractedCueEndSec(out2, "srt")
	t.Logf("t=10..25 seek-degraded: err=%v maxEnd=%.2fs len=%d", err2, max2, len(out2))

	// 3. startSec=0, endSec=0 (全量顺序读到 416 为止，应完整拿到 Line 1..6)
	out3, err3 := ExtractSubtitleWithFFmpeg(context.Background(), ffmpeg, srv.URL+"/cached", -1, 0, "srt", 0, 0)
	if err3 != nil || !strings.Contains(out3, "Line 6") {
		t.Fatalf("t=0..0 expected Line 1..6, got err=%v out:\n%s", err3, out3)
	}
	if max3 := maxExtractedCueEndSec(out3, "srt"); max3 < 27.0 {
		t.Fatalf("expected maxExtractedCueEndSec >= 27.0s, got %.2fs", max3)
	}
	if !isChineseSubLang("zh-CN") || !isChineseSubLang("chs") || isChineseSubLang("eng") {
		t.Fatalf("isChineseSubLang check failed")
	}
	if head := contiguousHeadEndSec([][2]float64{{0, 0.25}, {0.5, 0.7}}, 100); head != 25 {
		t.Fatalf("expected headEnd=25, got %.1f", head)
	}
}

func TestExtractSubtitleFromCachedMKVSpan_ResumeFromHistory(t *testing.T) {
	ffmpeg := transcribe.ResolveFFmpeg("")
	if ffmpeg == "" {
		const devFFmpeg = `D:\WorkProgram\_toolchain\ffmpeg\ffmpeg-9.0.2-essentials_build\bin\ffmpeg.exe`
		if _, err := os.Stat(devFFmpeg); err == nil {
			ffmpeg = devFFmpeg
		}
	}
	if ffmpeg == "" {
		t.Skip("未找到 ffmpeg")
	}

	dir := t.TempDir()
	srtPath := filepath.Join(dir, "en.srt")
	var sb strings.Builder
	for i := 1; i <= 12; i++ {
		s := (i - 1) * 5
		fmt.Fprintf(&sb, "%d\n00:00:%02d,500 --> 00:00:%02d,500\nResume Line %d\n\n", i, s, s+3, i)
	}
	if err := os.WriteFile(srtPath, []byte(sb.String()), 0o644); err != nil {
		t.Fatal(err)
	}

	mkvPath := filepath.Join(dir, "resume.mkv")
	cmd := exec.Command(ffmpeg,
		"-y", "-hide_banner", "-loglevel", "error",
		"-f", "lavfi", "-i", "color=c=black:s=320x180:d=60",
		"-i", srtPath,
		"-c:v", "mpeg4", "-c:s", "srt",
		mkvPath,
	)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("合成 MKV 失败: %v\n%s", err, string(out))
	}
	data, err := os.ReadFile(mkvPath)
	if err != nil {
		t.Fatal(err)
	}

	// 模拟从观看记录续播：只缓存了 [0%, 10%] 头部（含 EBML/Tracks）和 [45%, 85%] 中段（含第 6~10 句），
	// 中间 [10%, 45%] 与尾部 [85%, 100%]（含 Cues 索引）均返回 416！
	total := int64(len(data))
	headEnd := total * 10 / 100
	midStart := total * 45 / 100
	midEnd := total * 85 / 100

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rng := r.Header.Get("Range")
		start := int64(0)
		end := total - 1
		if strings.HasPrefix(rng, "bytes=") {
			parts := strings.Split(strings.TrimPrefix(rng, "bytes="), "-")
			if v, err := strconv.ParseInt(parts[0], 10, 64); err == nil {
				start = v
			}
			if len(parts) > 1 && parts[1] != "" {
				if v, err := strconv.ParseInt(parts[1], 10, 64); err == nil && v < end {
					end = v
				}
			}
		}
		var segEnd int64 = -1
		if start < headEnd {
			segEnd = headEnd - 1
		} else if start >= midStart && start < midEnd {
			segEnd = midEnd - 1
		}
		if segEnd < start {
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
			return
		}
		if end > segEnd {
			end = segEnd
		}
		w.Header().Set("Accept-Ranges", "bytes")
		w.Header().Set("Content-Type", "video/x-matroska")
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, total))
		w.Header().Set("Connection", "close")
		w.WriteHeader(http.StatusPartialContent)
		_, _ = w.Write(data[start : end+1])
	}))
	defer srv.Close()

	out, _, err := extractSubtitleFromCachedMKVSpan(context.Background(), ffmpeg, srv.URL+"/cached", -1, 0, "srt", 0.45, 0.70, 0)
	if err != nil {
		t.Fatalf("续播首段抽取失败: %v", err)
	}
	if !strings.Contains(out, "Resume Line 7") {
		t.Fatalf("期望抽出中段字幕 Resume Line 7，实际:\n%s", out)
	}
	if maxEnd := maxExtractedCueEndSec(out, "srt"); maxEnd < 30.0 {
		t.Fatalf("期望时间轴保留原片中段位置 (>=30s)，实际 %.2fs\n%s", maxEnd, out)
	}

	// 模拟缓冲推进到 85%，带着 startHintRatio=0.65 滑动推进提取后续句，并用 mergeExtractedCues 合并
	outNext, _, err := extractSubtitleFromCachedMKVSpan(context.Background(), ffmpeg, srv.URL+"/cached", -1, 0, "srt", 0.45, 0.85, 0.65)
	if err != nil {
		t.Fatalf("续播推进段抽取失败: %v", err)
	}
	doc1, err := translate.ParseSubtitle(out, "srt")
	if err != nil {
		t.Fatal(err)
	}
	doc2, err := translate.ParseSubtitle(outNext, "srt")
	if err != nil {
		t.Fatal(err)
	}
	trans := map[int]string{}
	for _, c := range doc1.Cues {
		trans[c.Index] = "译:" + c.Text
	}
	added := mergeExtractedCues(doc1, trans, doc2)
	if added == 0 {
		t.Fatalf("期望续播推进后合并新增字幕句，实际 added=0 (doc1=%d, doc2=%d)", len(doc1.Cues), len(doc2.Cues))
	}
	t.Logf("[OK] 观看记录续播中段滑动推进实测通过: 首段 %d 句 -> 合并后 %d 句 (新增 %d 句)", len(doc1.Cues)-added, len(doc1.Cues), added)
}

func TestUnifiedIntervalCoverageAndHydration(t *testing.T) {
	// 1. 模拟从 10:00 (580~660s) 观看记录起步 -> 回跳 02:00 (100~180s) -> 再跳中间 05:00 (280~340s)
	var covered []timeInterval
	covered = mergeTimeInterval(covered, 580, 660)
	covered = mergeTimeInterval(covered, 100, 180)
	if len(covered) != 2 {
		t.Fatalf("回跳后应保持两个独立已覆盖区间，不能错误合并中间空白，实际: %+v", covered)
	}
	if _, ok := findTimeInterval(covered, 300); ok {
		t.Fatalf("中间未覆盖区 300s 不应误判为已覆盖")
	}
	if _, ok := findTimeInterval(covered, 120); !ok {
		t.Fatalf("已提取区 120s 应命中")
	}

	// 2. 模拟重开视频从 10:00 起步，自动从 MediaCueCache 恢复之前看过的 02:00 已翻译字幕
	doc := &translate.Document{
		Format: "srt",
		Cues: []translate.Cue{
			{Index: 1, StartSec: 600, EndSec: 603, Text: "At 10 min."},
		},
	}
	trans := map[int]string{}
	cache := &translate.MediaCueCache{
		TargetLang: "zh-CN",
		Entries: map[string]translate.MediaCueEntry{
			translate.CueSignature(translate.Cue{StartSec: 120, EndSec: 123, Text: "At 2 min."}): {
				StartSec: 120, EndSec: 123, Text: "At 2 min.", Trans: "在两分钟。",
			},
		},
	}
	hydrateDocFromMediaCache(doc, trans, cache)
	if len(doc.Cues) != 2 || doc.Cues[0].Text != "At 2 min." || trans[1] != "在两分钟。" {
		t.Fatalf("从 MediaCueCache 恢复历史字幕失败: cues=%+v trans=%+v", doc.Cues, trans)
	}
}
