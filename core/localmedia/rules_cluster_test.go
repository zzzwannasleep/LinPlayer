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
