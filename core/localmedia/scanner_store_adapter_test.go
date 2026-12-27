package localmedia

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"linplayer/core/bus"
	"linplayer/core/emby"
	"linplayer/core/paths"
)

func TestStoreAtomicAndCorruptRecovery(t *testing.T) {
	store := NewStore(t.TempDir())

	// Save and reload settings with thread clamping
	saved, err := store.SaveSettings(GlobalSettings{Threads: 99, AIMode: AIModeAlways})
	if err != nil || saved.Threads != 12 || saved.AIMode != AIModeAlways {
		t.Fatalf("SaveSettings unexpected: %+v err=%v", saved, err)
	}

	// Save index and verify search
	idx := NewMediaIndex("src-1")
	idx.Movies[MovieItemID(101)] = &MovieItem{
		ID:            MovieItemID(101),
		TMDBID:        101,
		IMDBID:        "tt0101010",
		Title:         "盗梦空间",
		OriginalTitle: "Inception",
		Year:          2010,
		Genres:        []string{"科幻", "动作"},
	}
	if err := store.SaveIndex("src-1", idx); err != nil {
		t.Fatalf("SaveIndex failed: %v", err)
	}

	ids := store.SearchIDs("src-1", "inception")
	if len(ids) != 1 || ids[0] != MovieItemID(101) {
		t.Fatalf("SearchIDs expected 1 hit, got %v", ids)
	}

	// Corrupt index.json on disk -> fresh Store must backup to .bad.* and return empty index
	idxPath := store.indexPath("src-1")
	if err := os.WriteFile(idxPath, []byte("{corrupt json"), 0o644); err != nil {
		t.Fatalf("write corrupt file: %v", err)
	}
	store2 := NewStore(store.rootDir())
	recovered := store2.LoadIndex("src-1")
	if len(recovered.Movies) != 0 {
		t.Fatalf("expected fresh empty index after corrupt recovery")
	}
	entries, _ := os.ReadDir(filepath.Dir(idxPath))
	foundBad := false
	for _, e := range entries {
		if strings.Contains(e.Name(), ".bad.") {
			foundBad = true
		}
	}
	if !foundBad {
		t.Fatalf("expected .bad.<ts> backup file to be created")
	}
}

func TestLocalFSProbeOfflineAndConfinement(t *testing.T) {
	root := t.TempDir()
	lfs := &LocalFS{RootResolver: func(serverID string) string { return serverID }}

	// Missing root -> ErrRootOffline
	missing := filepath.Join(root, "does-not-exist")
	if err := lfs.ProbeRoot(context.Background(), missing, ""); !errors.Is(err, ErrRootOffline) {
		t.Fatalf("expected ErrRootOffline for missing root, got %v", err)
	}

	// Existing root -> ProbeRoot succeeds, ListDir skips hidden files
	_ = os.WriteFile(filepath.Join(root, ".DS_Store"), []byte("x"), 0o644)
	_ = os.WriteFile(filepath.Join(root, "Movie.2024.mkv"), make([]byte, 16), 0o644)
	if err := lfs.ProbeRoot(context.Background(), root, ""); err != nil {
		t.Fatalf("ProbeRoot valid root failed: %v", err)
	}
	nodes, err := lfs.ListDir(context.Background(), root, "")
	if err != nil || len(nodes) != 1 || nodes[0].Name != "Movie.2024.mkv" {
		t.Fatalf("ListDir unexpected: %+v err=%v", nodes, err)
	}

	// Path traversal confinement
	if _, err := lfs.ListDir(context.Background(), root, ".."); err == nil {
		t.Fatalf("expected confinement error for '..'")
	}

	// ResolvePlay returns bare path
	rp, err := lfs.ResolvePlay(context.Background(), root, nodes[0])
	if err != nil || !strings.HasSuffix(rp.URL, "Movie.2024.mkv") {
		t.Fatalf("ResolvePlay unexpected: %+v err=%v", rp, err)
	}
}

func TestScannerEndToEndOfflineProtectionAndAdapterContract(t *testing.T) {
	tmpRoot := t.TempDir()
	paths.SetRoot(filepath.Join(tmpRoot, "appdata"))

	mediaDir := filepath.Join(tmpRoot, "media")
	_ = os.MkdirAll(filepath.Join(mediaDir, "Movies", "Subs"), 0o755)
	_ = os.MkdirAll(filepath.Join(mediaDir, "三体", "第一季"), 0o755)

	writeSized := func(rel string, size int) {
		p := filepath.Join(mediaDir, filepath.FromSlash(rel))
		_ = os.WriteFile(p, make([]byte, size), 0o644)
	}
	// >10MB would be slow in unit tests, so use a compiled rule pack with min_video_bytes=10
	pack := DefaultCompiledRules().Pack
	pack.Ignore.MinVideoBytes = 10
	testRules, _ := CompileRulePack(pack)

	writeSized("Movies/Inception.2010.2160p.DV.mkv", 1024)
	writeSized("Movies/Subs/Inception.2010.2160p.DV.zh.ass", 64)
	writeSized("Movies/poster.jpg", 32)
	writeSized("三体/第一季/01.mp4", 1024)
	writeSized("三体/第一季/02.mp4", 1024)
	writeSized("Movies/unrecognized_xyz_9999.mkv", 1024)

	// Mock TMDB server
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/search/movie":
			q := r.URL.Query().Get("query")
			if strings.Contains(strings.ToLower(q), "inception") {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"results": []map[string]any{
						{"id": 27205, "title": "盗梦空间", "original_title": "Inception", "release_date": "2010-07-16", "popularity": 99.0, "vote_average": 8.4},
					},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/movie/27205":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 27205, "title": "盗梦空间", "original_title": "Inception", "release_date": "2010-07-16",
				"overview": "梦境窃贼", "runtime": 148, "vote_average": 8.4, "imdb_id": "tt1375666",
				"poster_path": "/poster.jpg", "backdrop_path": "/backdrop.jpg",
				"genres": []map[string]string{{"name": "科幻"}},
				"credits": map[string]any{
					"cast": []map[string]any{{"id": 6193, "name": "Leonardo DiCaprio", "character": "Cobb"}},
				},
			})
		case "/search/tv":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"results": []map[string]any{
					{"id": 95557, "name": "三体", "original_name": "三体", "first_air_date": "2023-01-15", "popularity": 80.0, "vote_average": 8.2},
				},
			})
		case "/tv/95557":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 95557, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15",
				"overview": "科学边界", "vote_average": 8.2, "episode_run_time": []int{45},
				"external_ids": map[string]string{"imdb_id": "tt20242042"},
				"genres":       []map[string]string{{"name": "科幻"}},
			})
		case "/tv/95557/season/1":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"season_number": 1, "name": "第 1 季",
				"episodes": []map[string]any{
					{"episode_number": 1, "name": "第 1 集", "runtime": 45},
					{"episode_number": 2, "name": "第 2 集", "runtime": 46},
				},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer tmdbSrv.Close()

	store := NewStore(filepath.Join(tmpRoot, "store"))
	_, _ = store.SaveSettings(GlobalSettings{Threads: 4, AIMode: AIModeOff})
	_, _ = store.SaveSourceConfig(mediaDir, SourceScrapeConfig{Enabled: true, DefaultView: "library"})

	tmdb := &TMDBClient{
		BaseURL:    tmdbSrv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "test-key",
		HTTPClient: tmdbSrv.Client(),
		CacheDir:   filepath.Join(tmpRoot, "tmdb_cache"),
		mem:        map[string]tmdbMemEntry{},
	}

	offline := false
	lfs := &LocalFS{RootResolver: func(serverID string) string {
		if offline {
			return filepath.Join(tmpRoot, "unmounted_usb_drive")
		}
		return serverID
	}}

	var eventsMu sync.Mutex
	var events []string
	scanner := NewScanManager(store, tmdb, nil)
	scanner.Rules = testRules
	scanner.FSResolver = func(serverID string) (MediaFS, error) { return lfs, nil }
	scanner.EmitEvent = func(name string, data any, mergeKey string) {
		eventsMu.Lock()
		events = append(events, name)
		eventsMu.Unlock()
	}

	// 1. Full initial scan
	if err := scanner.RunScanSync(context.Background(), mediaDir, false); err != nil {
		t.Fatalf("RunScanSync failed: %v", err)
	}
	idx := store.LoadIndex(mediaDir)
	if len(idx.Movies) != 1 || len(idx.Series) != 1 || len(idx.Unmatched) != 1 {
		t.Fatalf("unexpected scan index counts: movies=%d series=%d unmatched=%d",
			len(idx.Movies), len(idx.Series), len(idx.Unmatched))
	}

	// 2. Offline root protection: simulate USB drive unplugged, scan MUST NOT delete index!
	offline = true
	err := scanner.RunScanSync(context.Background(), mediaDir, false)
	if !errors.Is(err, ErrRootOffline) {
		t.Fatalf("expected ErrRootOffline when drive unplugged, got %v", err)
	}
	idxAfterOffline := store.LoadIndex(mediaDir)
	if len(idxAfterOffline.Movies) != 1 || len(idxAfterOffline.Series) != 1 || len(idxAfterOffline.Unmatched) != 1 {
		t.Fatalf("offline scan must NOT delete existing entries!")
	}
	offline = false

	// 3. Probe backfill & idempotency
	mov := idx.Movies[MovieItemID(27205)]
	fileID := mov.Versions[0].FileID
	rep := MediaInfoReport{
		ServerID:     mediaDir,
		ItemID:       mov.ID,
		FileID:       fileID,
		DurationSecs: 8888,
		VideoWidth:   3840,
		VideoHeight:  2160,
		VideoCodec:   "hevc",
		VideoRange:   "DV",
		Bitrate:      25000000,
		Container:    "mkv",
		AudioTracks:  []ProbedTrack{{Index: 1, Codec: "truehd", Language: "eng", Channels: 8}},
	}
	updated, err := ReportMediaInfo(store, rep)
	if err != nil || !updated {
		t.Fatalf("first ReportMediaInfo expected updated=true, got %v err=%v", updated, err)
	}
	updated2, err := ReportMediaInfo(store, rep)
	if err != nil || updated2 {
		t.Fatalf("second ReportMediaInfo with same fingerprint should be idempotent (updated=false), got %v err=%v", updated2, err)
	}

	// 4. emby.Backend Adapter contract tests
	adapter := NewAdapter(store, scanner)
	sess := &emby.Session{Server: mediaDir, SourceKind: "local"}

	views, err := adapter.Views(context.Background(), sess)
	if err != nil || len(views) != 4 { // All, Movies, TV, Unmatched
		t.Fatalf("Views unexpected: len=%d err=%v", len(views), err)
	}

	counts, err := adapter.CountsOf(context.Background(), sess)
	if err != nil || counts.Movie != 1 || counts.Series != 1 || counts.Episode != 2 {
		t.Fatalf("CountsOf unexpected: %+v err=%v", counts, err)
	}

	// ProviderIDs for cross-server resume & Trakt/Ducklog sync
	histItem, err := adapter.ItemForHistory(context.Background(), sess, MovieItemID(27205))
	if err != nil || histItem.ProviderIDs["Tmdb"] != "27205" || histItem.ProviderIDs["Imdb"] != "tt1375666" {
		t.Fatalf("ItemForHistory ProviderIDs mismatch: %+v err=%v", histItem, err)
	}

	// Detail reflects backfilled Probed duration
	det, err := adapter.Detail(context.Background(), sess, MovieItemID(27205), false)
	if err != nil || det.RuntimeSecs != 8888 || det.TMDBID == nil || *det.TMDBID != 27205 {
		t.Fatalf("Detail unexpected: %+v err=%v", det, err)
	}

	// MediaVersions includes probed audio track
	versions, err := adapter.MediaVersions(context.Background(), sess, MovieItemID(27205), "2160p")
	if err != nil || len(versions) != 1 || !versions[0].Preferred || len(versions[0].Streams) < 2 {
		t.Fatalf("MediaVersions unexpected: %+v err=%v", versions, err)
	}

	// ResolveStream attaches external .ass subtitle from Subs/ and detects Dolby Vision
	target, err := adapter.ResolveStream(context.Background(), sess, MovieItemID(27205), "", "")
	if err != nil || !target.IsDolbyVision || len(target.ExternalSubs) != 1 {
		t.Fatalf("ResolveStream unexpected: %+v err=%v", target, err)
	}

	// Watch state: ReportProgress -> Resume, SetPlayed -> NextUp
	ep1ID := EpisodeItemID(95557, 1, 1)
	ep2ID := EpisodeItemID(95557, 1, 2)
	_ = adapter.ReportProgress(context.Background(), sess, &emby.PlaybackTarget{ItemID: MovieItemID(27205)}, 1200, false)
	resume, _ := adapter.Resume(context.Background(), sess, 10)
	if len(resume) != 1 || resume[0].ID != MovieItemID(27205) || resume[0].ResumeSecs != 1200 {
		t.Fatalf("Resume unexpected: %+v", resume)
	}

	_ = adapter.SetPlayed(context.Background(), sess, ep1ID, true)
	nextUp, _ := adapter.NextUp(context.Background(), sess, 10)
	if len(nextUp) != 1 || nextUp[0].ID != ep2ID {
		t.Fatalf("NextUp expected ep2 (%s), got %+v", ep2ID, nextUp)
	}

	// HideResume removes movie from Resume
	_ = adapter.HideResume(context.Background(), sess, MovieItemID(27205), "", true)
	resume2, _ := adapter.Resume(context.Background(), sess, 10)
	if len(resume2) != 0 {
		t.Fatalf("expected empty Resume after HideResume, got %+v", resume2)
	}
}

func TestRegisterCommandsBusContract(t *testing.T) {
	paths.SetRoot(t.TempDir())
	// RegisterCommands registers all 12 commands + LocalFS + local emby.Backend
	RegisterCommands()

	if _, ok := GetFS("local"); !ok {
		t.Fatalf("expected LocalFS to be registered")
	}
	if emby.BackendOf("local") == nil {
		t.Fatalf("expected local emby.Backend to be registered")
	}

	res, err := bus.Invoke(context.Background(), "localmedia.setSettings", map[string]any{
		"threads": 50,
		"ai_mode": "off",
	})
	if err != nil {
		t.Fatalf("localmedia.setSettings failed: %v", err)
	}
	sr, ok := res.(settingsResponse)
	if !ok || sr.Threads != 12 || sr.AIMode != "off" {
		t.Fatalf("unexpected setSettings response: %+v", res)
	}

	cfgRes, err := bus.Invoke(context.Background(), "localmedia.setSourceConfig", map[string]any{
		"server_id":    "test-local-srv",
		"enabled":      true,
		"default_view": "library",
		"scan_roots":   []any{"Movies", "TV"},
	})
	if err != nil {
		t.Fatalf("localmedia.setSourceConfig failed: %v", err)
	}
	sc, ok := cfgRes.(SourceScrapeConfig)
	if !ok || !sc.Enabled || sc.DefaultView != "library" || len(sc.ScanRoots) != 2 {
		t.Fatalf("unexpected setSourceConfig response: %+v", cfgRes)
	}
}
