package localmedia

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"linplayer/core/paths"
)

func TestMPWordsEmbeddedCompileCoverage(t *testing.T) {
	eng := DefaultMPWordEngine()
	if eng.Stats.TotalLines < 200 {
		t.Fatalf("expected >=200 embedded MP word rules, got %d", eng.Stats.TotalLines)
	}
	rate := float64(eng.Stats.CompiledRules) / float64(eng.Stats.TotalLines)
	t.Logf("MP words compile stats: total=%d compiled=%d failed=%d (%.2f%%) failedSamples=%v",
		eng.Stats.TotalLines, eng.Stats.CompiledRules, eng.Stats.FailedRules, rate*100, eng.Stats.FailedSamples)
	if rate < 0.99 {
		t.Fatalf("expected >=99%% compile coverage for TV.txt + anime.txt, got %.2f%% (failed: %v)",
			rate*100, eng.Stats.FailedSamples)
	}
}

func TestMPWordsRealWorldSamples(t *testing.T) {
	r := DefaultCompiledRules()

	// 1. Lookbehind (?<=ANi.*?) + {[tmdbid=113808;type=tv;s=2]}
	pf1 := r.ParseFile("Anime/[ANi] 精靈幻想記 2 - 03 [1080P].mp4")
	if pf1.ExplicitTMDBID != 113808 || pf1.ExplicitMediaType != "tv" || !pf1.HasSeason || pf1.Season != 2 || !pf1.HasEpisode || pf1.Episode != 3 {
		t.Fatalf("精靈幻想記2 parse mismatch: %+v", pf1)
	}
	if strings.Contains(pf1.CleanTitle, "tmdbid") || strings.Contains(pf1.CleanTitle, "{[") {
		t.Fatalf("expected {[...]} tag stripped from CleanTitle, got %q", pf1.CleanTitle)
	}

	// 2. Lookbehind + replace + && + <> + >> EP+50
	pf2 := r.ParseFile("Anime/[ANi] Re：從零開始的異世界生活 第三季 - 01 [1080P].mp4")
	if !pf2.HasSeason || pf2.Season != 1 || !pf2.HasEpisode || pf2.Episode != 51 {
		t.Fatalf("Re:Zero S3 EP+50 parse mismatch: %+v", pf2)
	}

	// 3. Lookahead (?=.*(?:2024)) in TV.txt -> 猎冰
	pf3 := r.ParseFile("TV/The.Hunter.S01E05.2024.1080p.mkv")
	if !strings.Contains(pf3.CleanTitle, "猎冰") || pf3.Year != 2024 || pf3.Season != 1 || pf3.Episode != 5 {
		t.Fatalf("The.Hunter 猎冰 parse mismatch: %+v", pf3)
	}

	// 4. Backreference \1
	pf4 := r.ParseFile("Anime/轉生貴族憑鑑定技能扭轉人生 第二季 - 15 [1080P].mp4")
	if pf4.CleanTitle != "转生贵族靠着鉴定技能一飞冲天" || pf4.Season != 1 || pf4.Episode != 15 {
		t.Fatalf("backref \\1 parse mismatch: %+v", pf4)
	}

	// 5. Negative episode offset EP-24 + lookahead (?=.*ADWeb)
	pf5 := r.ParseFile("TV/Fabulous Beasts S01E25.2023.ADWeb.1080p.mkv")
	if pf5.Season != 3 || pf5.Episode != 1 {
		t.Fatalf("Fabulous Beasts EP-24 parse mismatch: %+v", pf5)
	}

	// 6. Explicit movie TMDB tag
	pf6 := r.ParseFile("Movies/SPYxFAMILY CODE White.1080p.mkv")
	if pf6.ExplicitTMDBID != 1062807 || pf6.ExplicitMediaType != "movie" {
		t.Fatalf("SPYxFAMILY movie tag mismatch: %+v", pf6)
	}

	// 7. Block word removal (屏蔽词)
	eng := DefaultMPWordEngine()
	blk := eng.Apply("[SBSUB][CONAN][100][CHS_CHT_JP](A1B2C3D4)")
	if strings.Contains(blk.Text, "CHS_CHT_JP") {
		t.Fatalf("expected block word [CHS_CHT_JP](A1B2C3D4) removed, got %q", blk.Text)
	}
}

func TestMPWordsDirectTMDBOverrideInScanner(t *testing.T) {
	tmpRoot := t.TempDir()
	paths.SetRoot(filepath.Join(tmpRoot, "appdata"))

	var searchHits, tvDetailHits, season2Hits atomic.Int32
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search/tv", "/search/movie":
			searchHits.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/tv/113808":
			tvDetailHits.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 113808, "name": "精灵幻想记", "original_name": "精霊幻想記",
				"overview": "异世界转生", "first_air_date": "2021-07-06", "vote_average": 7.6,
				"poster_path": "/seirei.jpg", "backdrop_path": "/seirei_bg.jpg",
			})
		case "/tv/113808/season/2":
			season2Hits.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"season_number": 2, "name": "第 2 季",
				"episodes": []map[string]any{
					{"episode_number": 3, "name": "第 3 集", "runtime": 24},
				},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer tmdbSrv.Close()

	store := NewStore(filepath.Join(tmpRoot, "store"))
	_, _ = store.SaveSettings(GlobalSettings{Threads: 2, AIMode: AIModeOff})
	_, _ = store.SaveSourceConfig("mp-test-srv", SourceScrapeConfig{Enabled: true, DefaultView: "library"})

	tmdb := &TMDBClient{
		BaseURL:    tmdbSrv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "test-key",
		HTTPClient: tmdbSrv.Client(),
		CacheDir:   filepath.Join(tmpRoot, "tmdb_cache"),
		mem:        map[string]tmdbMemEntry{},
	}

	rules := DefaultCompiledRules()
	scanner := NewScanManager(store, tmdb, nil)
	scanner.Rules = rules
	scanner.EmitEvent = func(string, any, string) {}
	scanner.FSResolver = func(serverID string) (MediaFS, error) {
		return &mockCloudFS{
			kind: "mockcloud",
			nodes: map[string][]FileNode{
				"": {
					{
						ID:      "seirei-s2e3",
						Name:    "[ANi] 精靈幻想記 2 - 03 [1080P].mp4",
						RelPath: "Anime/[ANi] 精靈幻想記 2 - 03 [1080P].mp4",
						Size:    500 << 20,
						ModTime: 1700000001,
					},
				},
			},
		}, nil
	}

	if err := scanner.RunScanSync(context.Background(), "mp-test-srv", false); err != nil {
		t.Fatalf("RunScanSync failed: %v", err)
	}
	if searchHits.Load() != 0 {
		t.Fatalf("expected 0 TMDB search calls for direct {[tmdbid=113808]} override, got %d", searchHits.Load())
	}
	if tvDetailHits.Load() != 1 || season2Hits.Load() != 1 {
		t.Fatalf("expected 1 tv detail + 1 season 2 call, got tv=%d s2=%d", tvDetailHits.Load(), season2Hits.Load())
	}
	idx := store.LoadIndex("mp-test-srv")
	ser := idx.Series[SeriesItemID(113808)]
	if ser == nil || ser.Seasons[2] == nil || ser.Seasons[2].Episodes[3] == nil {
		t.Fatalf("expected Series 113808 S02E03 bound in index, got %+v", idx.Series)
	}
}

func TestRefreshRulesSupportsMPWordsTXTAndMultiURL(t *testing.T) {
	tmp := t.TempDir()
	paths.SetRoot(tmp)
	ResetRulesCacheForTest()
	defer ResetRulesCacheForTest()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/words1.txt":
			_, _ = w.Write([]byte("# custom tv\nCustomAliasShow => {[tmdbid=55555;type=tv;s=3]}\n"))
		case "/words2.txt":
			_, _ = w.Write([]byte("# custom anime\nCustomAnime => 自定义番剧 && 自定义番剧 <> 1080P >> EP+10\n"))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	multiURL := srv.URL + "/words1.txt, \n" + srv.URL + "/words2.txt"
	_, updated, err := RefreshRules(context.Background(), multiURL, srv.Client())
	if err != nil || !updated {
		t.Fatalf("RefreshRules multi .txt failed: updated=%v err=%v", updated, err)
	}

	pf := CurrentRules().ParseFile("TV/CustomAliasShow - 04.mkv")
	if pf.ExplicitTMDBID != 55555 || pf.ExplicitMediaType != "tv" || pf.Season != 3 || pf.Episode != 4 {
		t.Fatalf("refreshed MP words not applied: %+v", pf)
	}

	// Reset in-memory cache and verify persisted mp_words_cache.json reloads automatically
	ResetRulesCacheForTest()
	pf2 := CurrentRules().ParseFile("Anime/CustomAnime - 02 [1080P].mp4")
	if pf2.CleanTitle != "自定义番剧" || pf2.Episode != 12 {
		t.Fatalf("persisted MP words cache did not reload: %+v", pf2)
	}
}
