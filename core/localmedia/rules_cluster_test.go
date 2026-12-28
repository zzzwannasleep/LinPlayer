package localmedia

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"linplayer/core/paths"
)

func TestRulesParseAndTags(t *testing.T) {
	r := DefaultCompiledRules()

	pf := r.ParseFile("Movies/[SubGroup] Dune.Part.Two.2024.2160p.WEB-DL.DV.HDR10+.x265.Atmos.mkv")
	if pf.CleanTitle != "Dune Part Two" {
		t.Fatalf("expected title 'Dune Part Two', got %q", pf.CleanTitle)
	}
	if pf.Year != 2024 {
		t.Fatalf("expected year 2024, got %d", pf.Year)
	}
	if pf.ParsedHeight == nil || *pf.ParsedHeight != 2160 {
		t.Fatalf("expected height 2160, got %v", pf.ParsedHeight)
	}
	if pf.ParsedRange == nil || *pf.ParsedRange != "DV" {
		t.Fatalf("expected range DV, got %v", pf.ParsedRange)
	}
	if pf.Confidence < 0.8 {
		t.Fatalf("expected high confidence, got %v", pf.Confidence)
	}

	// Explicit TMDB / IMDB IDs
	pfID := r.ParseFile("Movies/Some Movie {tmdb-693134} [imdb=tt15239678].mkv")
	if pfID.ExplicitTMDBID != 693134 || pfID.ExplicitIMDBID != "tt15239678" {
		t.Fatalf("explicit IDs mismatch: tmdb=%d imdb=%s", pfID.ExplicitTMDBID, pfID.ExplicitIMDBID)
	}
	if pfID.Confidence != 1.0 {
		t.Fatalf("expected confidence 1.0 for explicit ID, got %v", pfID.Confidence)
	}

	// Chinese season dir parsing
	for _, tc := range []struct {
		dir  string
		want int
		ok   bool
	}{
		{"Season 1", 1, true},
		{"S02", 2, true},
		{"第一季", 1, true},
		{"第十二季", 12, true},
		{"Movies", 0, false},
	} {
		got, ok := r.ParseSeasonDir(tc.dir)
		if ok != tc.ok || got != tc.want {
			t.Errorf("ParseSeasonDir(%q) = (%d, %v), want (%d, %v)", tc.dir, got, ok, tc.want, tc.ok)
		}
	}

	// Ignore rules
	if !r.ShouldIgnoreDir("@eaDir") || !r.ShouldIgnoreDir(".hidden") || r.ShouldIgnoreDir("Movies") {
		t.Fatalf("ShouldIgnoreDir unexpected behavior")
	}
	if !r.ShouldIgnoreFile("movie.sample.mkv", 100<<20) || !r.ShouldIgnoreFile("tiny.mp4", 1024) {
		t.Fatalf("ShouldIgnoreFile should ignore sample and tiny files")
	}
	if r.ShouldIgnoreFile("Sampler.2024.1080p.mkv", 500<<20) {
		t.Fatalf("ShouldIgnoreFile should not false-positive on 'Sampler'")
	}
}

func TestRefreshRulesHotUpdateAndValidation(t *testing.T) {
	tmp := t.TempDir()
	paths.SetRoot(tmp)
	ResetRulesCacheForTest()
	defer ResetRulesCacheForTest()

	// 1. Valid update with ETag
	validPack := DefaultCompiledRules().Pack
	validPack.Version = "2026.12.26.99"
	validBytes, _ := json.Marshal(validPack)

	mode := "valid"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch mode {
		case "valid":
			if r.Header.Get("If-None-Match") == `"v99"` {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("ETag", `"v99"`)
			_, _ = w.Write(validBytes)
		case "oversize":
			_, _ = w.Write([]byte(strings.Repeat("a", maxRulePackBytes+10)))
		case "badregex":
			bad := validPack
			bad.Version = "2026.12.27.bad"
			bad.NoiseTokens = []string{"(?P<broken"}
			b, _ := json.Marshal(bad)
			_, _ = w.Write(b)
		}
	}))
	defer srv.Close()

	ver, updated, err := RefreshRules(context.Background(), srv.URL, srv.Client())
	if err != nil || !updated || ver != "2026.12.26.99" {
		t.Fatalf("valid RefreshRules failed: ver=%q updated=%v err=%v", ver, updated, err)
	}

	// 2. ETag 304 not modified
	ver, updated, err = RefreshRules(context.Background(), srv.URL, srv.Client())
	if err != nil || updated || ver != "2026.12.26.99" {
		t.Fatalf("304 RefreshRules failed: ver=%q updated=%v err=%v", ver, updated, err)
	}

	// 3. Oversize (>1MB) rejected, previous valid version preserved
	mode = "oversize"
	ver, _, err = RefreshRules(context.Background(), srv.URL, srv.Client())
	if err == nil || ver != "2026.12.26.99" {
		t.Fatalf("oversize should fail and keep previous version: ver=%q err=%v", ver, err)
	}

	// 4. Invalid regex rejected, previous valid version preserved
	mode = "badregex"
	ver, _, err = RefreshRules(context.Background(), srv.URL, srv.Client())
	if err == nil || ver != "2026.12.26.99" {
		t.Fatalf("badregex should fail and keep previous version: ver=%q err=%v", ver, err)
	}
}

func TestClusterNonStandardPaths(t *testing.T) {
	r := DefaultCompiledRules()

	// Case 1: Bare numbered episodes under Season subdir inherit grandparent title + season
	files := []FileNode{
		{ID: "1", Name: "01.mp4", RelPath: "三体/第一季/01.mp4", Size: 500 << 20},
		{ID: "2", Name: "02.mp4", RelPath: "三体/第一季/02.mp4", Size: 510 << 20},
		{ID: "3", Name: "03.mp4", RelPath: "三体/第一季/03.mp4", Size: 520 << 20},
	}
	groups := ClusterFiles(files, r)
	if len(groups) != 1 {
		t.Fatalf("expected 1 cluster group, got %d", len(groups))
	}
	g := groups[0]
	if g.MediaType != "tv" || g.Title != "三体" || len(g.Items) != 3 {
		t.Fatalf("unexpected bare-episode cluster: %+v", g)
	}
	if g.Items[0].Season != 1 || g.Items[0].Ep != 1 || g.Items[2].Ep != 3 {
		t.Fatalf("unexpected season/ep assignments: %+v", g.Items)
	}

	// Case 2: Flat mixed Downloads folder (2 unrelated movies + 3 episodes of same TV show)
	mixed := []FileNode{
		{ID: "m1", Name: "Inception.2010.1080p.mkv", RelPath: "Downloads/Inception.2010.1080p.mkv", Size: 2 << 30},
		{ID: "m2", Name: "Interstellar.2014.2160p.mkv", RelPath: "Downloads/Interstellar.2014.2160p.mkv", Size: 4 << 30},
		{ID: "e1", Name: "Severance.S01E01.1080p.mkv", RelPath: "Downloads/Severance.S01E01.1080p.mkv", Size: 1 << 30},
		{ID: "e2", Name: "Severance.S01E02.1080p.mkv", RelPath: "Downloads/Severance.S01E02.1080p.mkv", Size: 1 << 30},
		{ID: "e3", Name: "Severance.S01E03.1080p.mkv", RelPath: "Downloads/Severance.S01E03.1080p.mkv", Size: 1 << 30},
	}
	mg := ClusterFiles(mixed, r)
	if len(mg) != 3 {
		t.Fatalf("expected 3 buckets in mixed Downloads dir, got %d: %+v", len(mg), mg)
	}
	movieCount, tvCount := 0, 0
	for _, grp := range mg {
		if grp.MediaType == "movie" {
			movieCount++
		} else if grp.MediaType == "tv" && len(grp.Items) == 3 {
			tvCount++
		}
	}
	if movieCount != 2 || tvCount != 1 {
		t.Fatalf("expected 2 movies + 1 tv(3 eps), got movies=%d tv=%d", movieCount, tvCount)
	}

	// Case 3: Multi-version aggregation keeps probed info and sorts by resolution desc
	h1080, h2160 := int64(1080), int64(2160)
	existing := []FileBinding{
		{FileID: "f1", FileName: "Movie.1080p.mkv", Fingerprint: "fp1", ParsedHeight: &h1080, Probed: &ProbedMediaInfo{DurationSecs: 7200, VideoHeight: 1080}},
	}
	incoming := []FileBinding{
		{FileID: "f1", FileName: "Movie.1080p.mkv", Fingerprint: "fp1", ParsedHeight: &h1080},
		{FileID: "f2", FileName: "Movie.2160p.mkv", Fingerprint: "fp2", ParsedHeight: &h2160},
	}
	merged := AggregateMultiVersions(existing, incoming)
	if len(merged) != 2 {
		t.Fatalf("expected 2 versions, got %d", len(merged))
	}
	if merged[0].FileID != "f2" {
		t.Fatalf("expected 2160p version first, got %s", merged[0].FileID)
	}
	if merged[1].Probed == nil || merged[1].Probed.DurationSecs != 7200 {
		t.Fatalf("expected existing Probed to be preserved on unchanged fingerprint")
	}
}

func TestRulesAndClusterChineseAndAnimeNonStandard(t *testing.T) {
	r := DefaultCompiledRules()

	// 1. Fansub anime: [VCB-Studio] 剧名 [01][Ma10p_1080p][x265_flac].mkv
	pfAnime := r.ParseFile("Anime/[VCB-Studio] 葬送的芙莉莲 [01][Ma10p_1080p][x265_flac].mkv")
	if pfAnime.CleanTitle != "葬送的芙莉莲" || !pfAnime.HasEpisode || pfAnime.Episode != 1 {
		t.Fatalf("fansub anime parse mismatch: %+v", pfAnime)
	}
	if pfAnime.ParsedHeight == nil || *pfAnime.ParsedHeight != 1080 {
		t.Fatalf("expected height 1080, got %v", pfAnime.ParsedHeight)
	}
	if pfAnime.ParsedCodec == nil || *pfAnime.ParsedCodec != "HEVC" {
		t.Fatalf("expected codec HEVC, got %v", pfAnime.ParsedCodec)
	}

	// 2. Chinese season & episode + 全24集 noise stripping
	pfCN := r.ParseFile("TV/庆余年.第二季.第12话.全24集.2160p.HDR10.x265.mkv")
	if pfCN.CleanTitle != "庆余年" || !pfCN.HasSeason || pfCN.Season != 2 || !pfCN.HasEpisode || pfCN.Episode != 12 {
		t.Fatalf("chinese season/ep parse mismatch: %+v", pfCN)
	}
	if pfCN.ParsedRange == nil || *pfCN.ParsedRange != "HDR10" {
		t.Fatalf("expected HDR10, got %v", pfCN.ParsedRange)
	}

	// 3. Chinese numeral episode (第十二集)
	pfCNNum := r.ParseFile("TV/三体 第十二集.mp4")
	if pfCNNum.CleanTitle != "三体" || !pfCNNum.HasEpisode || pfCNNum.Episode != 12 {
		t.Fatalf("chinese numeral episode parse mismatch: %+v", pfCNNum)
	}

	// 4. Bare versioned episode (01v2.mkv) under inline-season dir
	filesInline := []FileNode{
		{ID: "a1", Name: "01.mp4", RelPath: "三体 第一季 (2023)/01.mp4", Size: 500 << 20},
		{ID: "a2", Name: "02v2.mkv", RelPath: "三体 第一季 (2023)/02v2.mkv", Size: 510 << 20},
	}
	gInline := ClusterFiles(filesInline, r)
	if len(gInline) != 1 || gInline[0].MediaType != "tv" || gInline[0].Title != "三体" || gInline[0].Year != 2023 {
		t.Fatalf("inline-season bare cluster mismatch: %+v", gInline)
	}
	if gInline[0].Items[0].Season != 1 || gInline[0].Items[1].Ep != 2 {
		t.Fatalf("inline-season ep assignment mismatch: %+v", gInline[0].Items)
	}

	// 5. OVA / SP / Specials -> Season 0
	pfOVA := r.ParseFile("Anime/[VCB-Studio] 进击的巨人 [OVA02][1080p].mkv")
	if pfOVA.CleanTitle != "进击的巨人" || !pfOVA.HasSeason || pfOVA.Season != 0 || pfOVA.Episode != 2 {
		t.Fatalf("OVA parse mismatch: %+v", pfOVA)
	}
	specialsFiles := []FileNode{
		{ID: "sp1", Name: "01.mkv", RelPath: "进击的巨人/Specials/01.mkv", Size: 300 << 20},
		{ID: "sp2", Name: "02.mkv", RelPath: "进击的巨人/Specials/02.mkv", Size: 310 << 20},
	}
	gSP := ClusterFiles(specialsFiles, r)
	if len(gSP) != 1 || gSP[0].MediaType != "tv" || gSP[0].Title != "进击的巨人" || !gSP[0].Items[0].HasSeason || gSP[0].Items[0].Season != 0 {
		t.Fatalf("Specials dir cluster mismatch: %+v", gSP)
	}

	// 6. Multi-version movie merge in same folder (4K HDR + 1080p without year)
	multiVer := []FileNode{
		{ID: "mv1", Name: "流浪地球2.2160p.HDR10.x265.mkv", RelPath: "Movies/流浪地球2.2160p.HDR10.x265.mkv", Size: 12 << 30},
		{ID: "mv2", Name: "流浪地球2.1080p.WEB-DL.x264.mkv", RelPath: "Movies/流浪地球2.1080p.WEB-DL.x264.mkv", Size: 4 << 30},
	}
	gMV := ClusterFiles(multiVer, r)
	if len(gMV) != 1 || gMV[0].MediaType != "movie" || gMV[0].Title != "流浪地球2" || len(gMV[0].Items) != 2 {
		t.Fatalf("multi-version movie cluster mismatch: %+v", gMV)
	}

	// 7. Flat mixed dir with trailing-number TV episodes + unrelated movie must NOT merge movie into TV
	mixedFlat := []FileNode{
		{ID: "f1", Name: "狂飙 01.mkv", RelPath: "杂片/狂飙 01.mkv", Size: 1 << 30},
		{ID: "f2", Name: "狂飙 02.mkv", RelPath: "杂片/狂飙 02.mkv", Size: 1 << 30},
		{ID: "f3", Name: "奥本海默.2023.2160p.mkv", RelPath: "杂片/奥本海默.2023.2160p.mkv", Size: 8 << 30},
	}
	gMix := ClusterFiles(mixedFlat, r)
	if len(gMix) != 2 {
		t.Fatalf("expected 2 distinct groups (TV + movie), got %d: %+v", len(gMix), gMix)
	}
}
