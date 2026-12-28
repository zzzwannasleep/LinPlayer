package localmedia

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/translate"
)

func TestAIRecognizerBatchAndTemplateCache(t *testing.T) {
	// Test markdown-fenced JSON parsing
	fenced := "```json\n{\"items\":[{\"idx\":0,\"media_type\":\"tv\",\"title\":\"三体\",\"year\":2023,\"season\":1,\"episode\":5,\"tmdb_query\":\"三体\",\"confidence\":0.95}]}\n```"
	parsed, err := ParseAIRecognizeJSON(fenced)
	if err != nil || len(parsed) != 1 || parsed[0].Title != "三体" || parsed[0].Episode != 5 {
		t.Fatalf("ParseAIRecognizeJSON failed: parsed=%+v err=%v", parsed, err)
	}

	if _, err := ParseAIRecognizeJSON("not json at all"); err == nil {
		t.Fatalf("expected error on invalid JSON")
	}

	// Mock OpenAI-compatible Chat Completions endpoint
	var calls atomic.Int32
	var gotReqBody map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		_ = json.NewDecoder(r.Body).Decode(&gotReqBody)
		resp := map[string]any{
			"choices": []map[string]any{
				{
					"message": map[string]string{
						"content": `{"items":[{"idx":0,"media_type":"tv","title":"漫长的季节","year":2023,"season":1,"episode":1,"tmdb_query":"漫长的季节","confidence":0.92}]}`,
					},
				},
			},
		}
		_ = json.NewEncoder(w).Encode(resp)
	}))
	defer srv.Close()

	cachePath := filepath.Join(t.TempDir(), "ai_template_cache.json")
	rec := &AIRecognizer{
		HTTPClient: srv.Client(),
		CachePath:  cachePath,
		ConfigProvider: func() translate.Config {
			return translate.Config{
				Provider: translate.ProviderCustom,
				BaseURL:  srv.URL + "/v1",
				APIKey:   "test-key",
				Model:    "gpt-4o-mini",
			}
		},
	}

	res, err := rec.RecognizeBatch(context.Background(), []string{"杂乱目录/MCJJ_01.mp4"})
	if err != nil {
		t.Fatalf("RecognizeBatch failed: %v", err)
	}
	if _, hasRespFmt := gotReqBody["response_format"]; hasRespFmt {
		t.Fatalf("callBatch must NOT send response_format, got request body: %+v", gotReqBody)
	}
	if temp, ok := gotReqBody["temperature"].(float64); !ok || temp != 0.1 {
		t.Fatalf("callBatch must preserve temperature=0.1, got: %+v", gotReqBody["temperature"])
	}
	if it, ok := res[0]; !ok || it.Title != "漫长的季节" || it.MediaType != "tv" {
		t.Fatalf("unexpected AI result: %+v", res)
	}
	if calls.Load() != 1 {
		t.Fatalf("expected 1 LLM HTTP call, got %d", calls.Load())
	}

	// Verify directory template cache persisted and can be loaded by a fresh instance
	rec2 := &AIRecognizer{CachePath: cachePath}
	tpl, ok := rec2.LookupDirTemplate("杂乱目录")
	if !ok || tpl.Title != "漫长的季节" || tpl.Year != 2023 {
		t.Fatalf("expected persisted dir template hit, got ok=%v tpl=%+v", ok, tpl)
	}
}

func TestTMDBScoringDedupAndDiskCache(t *testing.T) {
	var tvCalls, seasonCalls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search/tv":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"results": []map[string]any{
					{"id": 2001, "name": "三体", "original_name": "三体", "first_air_date": "2023-01-15", "popularity": 95.0, "vote_average": 8.4},
					{"id": 2002, "name": "三体动画", "original_name": "三体", "first_air_date": "2022-12-10", "popularity": 10.0, "vote_average": 5.0},
				},
			})
		case "/tv/2001":
			tvCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 2001, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15",
				"overview": "地球往事", "status": "Ended", "vote_average": 8.4,
				"external_ids": map[string]string{"imdb_id": "tt20242042"},
				"genres":       []map[string]string{{"name": "科幻"}},
			})
		case "/tv/2001/season/1":
			seasonCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"season_number": 1, "name": "第 1 季",
				"episodes": []map[string]any{
					{"episode_number": 1, "name": "第一集", "runtime": 45},
					{"episode_number": 2, "name": "第二集", "runtime": 46},
				},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	cacheDir := filepath.Join(t.TempDir(), "tmdb_cache")
	client := &TMDBClient{
		BaseURL:    srv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "test-tmdb-key",
		HTTPClient: srv.Client(),
		CacheDir:   cacheDir,
		mem:        map[string]tmdbMemEntry{},
	}

	cands, err := client.Search(context.Background(), "三体", "tv", 2023)
	if err != nil || len(cands) != 2 {
		t.Fatalf("TMDB Search failed: cands=%+v err=%v", cands, err)
	}
	best, _ := PickBestCandidate(cands)
	if best == nil || best.TMDBID != 2001 {
		t.Fatalf("expected TMDBID 2001, got %+v", best)
	}

	// Whole-series deduplication: repeated fetches hit memory cache
	for i := 0; i < 5; i++ {
		if _, err := client.FetchTVDetail(context.Background(), 2001); err != nil {
			t.Fatalf("FetchTVDetail failed: %v", err)
		}
		if _, err := client.FetchSeasonDetail(context.Background(), 2001, 1); err != nil {
			t.Fatalf("FetchSeasonDetail failed: %v", err)
		}
	}
	if tvCalls.Load() != 1 || seasonCalls.Load() != 1 {
		t.Fatalf("expected 1 tv call and 1 season call, got tv=%d season=%d", tvCalls.Load(), seasonCalls.Load())
	}

	// Disk cache hit on fresh client with empty memory map
	client2 := &TMDBClient{
		BaseURL:    srv.URL,
		APIKey:     "test-tmdb-key",
		HTTPClient: srv.Client(),
		CacheDir:   cacheDir,
		mem:        map[string]tmdbMemEntry{},
	}
	if _, err := client2.FetchTVDetail(context.Background(), 2001); err != nil {
		t.Fatalf("disk-cached FetchTVDetail failed: %v", err)
	}
	if tvCalls.Load() != 1 {
		t.Fatalf("expected disk cache hit (tvCalls=1), got %d", tvCalls.Load())
	}
}

func TestSchedulerRateLimitDropAndCircuitBreaker(t *testing.T) {
	if ClampThreads(1) != 2 || ClampThreads(99) != 12 || ClampThreads(6) != 6 {
		t.Fatalf("ClampThreads out of range")
	}

	var trippedReason atomic.Value
	sched := NewScheduler(8, FSCapabilities{
		IsRemote:        true,
		DefaultMinDelay: time.Millisecond,
		MaxSafeThreads:  8,
	},
		WithBackoffBase(time.Millisecond),
		WithCircuitBreakLimit(5),
		WithCircuitTripCallback(func(reason string) {
			trippedReason.Store(reason)
		}),
	)

	if sched.APIConcurrency() != MaxAPIConcurrency {
		t.Fatalf("expected API concurrency cap 6, got %d", sched.APIConcurrency())
	}

	// First call returns ErrRateLimited 4 times -> drops concurrency to 1, does not trip yet (4 < 5)
	err := sched.DoFS(context.Background(), func(ctx context.Context) error {
		return ErrRateLimited
	})
	if !errors.Is(err, ErrRateLimited) {
		t.Fatalf("expected ErrRateLimited, got %v", err)
	}
	if sched.EffectiveThreads() != 1 {
		t.Fatalf("expected remote concurrency to drop to 1 after rate limit, got %d", sched.EffectiveThreads())
	}
	if sched.IsTripped() {
		t.Fatalf("should not be tripped after 4 hits")
	}

	// 5th consecutive hit trips the circuit breaker and invokes notification callback
	err = sched.DoFS(context.Background(), func(ctx context.Context) error {
		return ErrRateLimited
	})
	if !errors.Is(err, ErrCircuitBroken) {
		t.Fatalf("expected ErrCircuitBroken on 5th hit, got %v", err)
	}
	if !sched.IsTripped() {
		t.Fatalf("expected scheduler to be tripped")
	}
	if trippedReason.Load() == nil {
		t.Fatalf("expected circuit trip callback to fire")
	}
}

func TestAIJSONFaultToleranceAndBatchDegradation(t *testing.T) {
	// 1. Prose + fenced JSON + stringified fields + clean_title alias
	messy := "好的，以下是识别结果：\n```json\n" +
		`{"items":[{"idx":"0","media_type":"series","clean_title":"葬送的芙莉莲","year":"2023","season":"1","episode":"05","confidence":"92%"}]}` +
		"\n```\n希望有帮助！"
	items, err := ParseAIRecognizeJSON(messy)
	if err != nil || len(items) != 1 {
		t.Fatalf("ParseAIRecognizeJSON messy failed: items=%+v err=%v", items, err)
	}
	if items[0].Idx != 0 || items[0].Title != "葬送的芙莉莲" || items[0].Year != 2023 || items[0].Episode != 5 || items[0].Confidence < 0.9 {
		t.Fatalf("unexpected coerced AI item: %+v", items[0])
	}

	// 2. Truncated JSON recovery (recovers complete objects before truncation)
	truncated := `{"items":[{"idx":0,"media_type":"movie","title":"盗梦空间","year":2010,"confidence":0.95},{"idx":1,"media_type":"tv","title":"三体","year":2023,"season":1,"episode":1,"confidence":0.9},{"idx":2,"media_type":"mo`
	recovered, err := ParseAIRecognizeJSON(truncated)
	if err != nil || len(recovered) != 2 || recovered[0].Title != "盗梦空间" || recovered[1].Title != "三体" {
		t.Fatalf("truncated recovery failed: recovered=%+v err=%v", recovered, err)
	}

	// 3. Bare array [...]
	bareArr := `[{"idx":0,"media_type":"movie","title":"星际穿越","year":2014,"confidence":0.9}]`
	arrItems, err := ParseAIRecognizeJSON(bareArr)
	if err != nil || len(arrItems) != 1 || arrItems[0].Title != "星际穿越" {
		t.Fatalf("bare array parse failed: items=%+v err=%v", arrItems, err)
	}

	// 4. Single-batch failure/timeout degrades gracefully without blocking remaining batches
	var callNum atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := callNum.Add(1)
		if n == 1 {
			// Simulate slow/timeout first batch
			time.Sleep(150 * time.Millisecond)
			w.WriteHeader(http.StatusGatewayTimeout)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]string{
					"content": `{"items":[{"idx":0,"media_type":"movie","title":"第二批成功","year":2024,"confidence":0.9}]}`,
				}},
			},
		})
	}))
	defer srv.Close()

	paths := make([]string, aiBatchSize+1)
	for i := range paths {
		paths[i] = "Downloads/file_" + string(rune('a'+(i%26))) + ".mkv"
	}
	rec := &AIRecognizer{
		HTTPClient:   srv.Client(),
		BatchTimeout: 60 * time.Millisecond,
		CachePath:    filepath.Join(t.TempDir(), "tpl.json"),
		ConfigProvider: func() translate.Config {
			return translate.Config{
				Provider: translate.ProviderCustom,
				BaseURL:  srv.URL + "/v1",
				APIKey:   "test-key",
				Model:    "gpt-4o-mini",
			}
		},
	}
	got, err := rec.RecognizeBatch(context.Background(), paths)
	if err != nil {
		t.Fatalf("expected degraded success from second batch, got err=%v", err)
	}
	if it, ok := got[aiBatchSize]; !ok || it.Title != "第二批成功" {
		t.Fatalf("expected second batch item at idx %d, got %+v", aiBatchSize, got)
	}
}

func TestTMDBLanguageFallbackAndBilingualSearch(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		lang := r.URL.Query().Get("language")
		switch r.URL.Path {
		case "/search/movie":
			q := r.URL.Query().Get("query")
			if q == "奥本海默" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"results": []map[string]any{
						{"id": 872585, "title": "奥本海默", "original_title": "Oppenheimer", "release_date": "2023-07-19", "popularity": 100.0},
					},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/movie/872585":
			if lang == "zh-CN" {
				// zh-CN has title but missing overview & poster_path
				_ = json.NewEncoder(w).Encode(map[string]any{
					"id": 872585, "title": "奥本海默", "original_title": "Oppenheimer",
					"release_date": "2023-07-19", "overview": "", "vote_average": 8.1,
					"images": map[string]any{
						"posters": []map[string]string{{"file_path": "/zh_or_en_poster.jpg"}},
					},
				})
				return
			}
			// en-US fallback fills overview and backdrop
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 872585, "title": "Oppenheimer", "overview": "English fallback overview",
				"backdrop_path": "/en_backdrop.jpg",
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	client := &TMDBClient{
		BaseURL:    srv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "test-key",
		HTTPClient: srv.Client(),
		CacheDir:   filepath.Join(t.TempDir(), "cache"),
		mem:        map[string]tmdbMemEntry{},
	}

	// Bilingual query splits into "奥本海默" and matches
	cands, err := client.Search(context.Background(), "奥本海默 Oppenheimer", "movie", 2023)
	if err != nil || len(cands) != 1 || cands[0].TMDBID != 872585 {
		t.Fatalf("bilingual search failed: cands=%+v err=%v", cands, err)
	}

	// zh-CN -> en-US fallback populates overview & backdrop while keeping zh-CN title and images poster
	mov, err := client.FetchMovieDetail(context.Background(), 872585)
	if err != nil {
		t.Fatalf("FetchMovieDetail failed: %v", err)
	}
	if mov.Title != "奥本海默" || mov.Overview != "English fallback overview" {
		t.Fatalf("expected zh-CN title + en-US overview fallback, got title=%q overview=%q", mov.Title, mov.Overview)
	}
	if !strings.HasSuffix(mov.PosterURL, "/zh_or_en_poster.jpg") || !strings.HasSuffix(mov.BackdropURL, "/en_backdrop.jpg") {
		t.Fatalf("expected full poster/backdrop URLs, got poster=%q backdrop=%q", mov.PosterURL, mov.BackdropURL)
	}
}
