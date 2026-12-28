package localmedia

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/emby"
	"linplayer/core/paths"
	"linplayer/core/source"
	"linplayer/core/translate"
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

type mockCloudFS struct {
	kind            string
	nodes           map[string][]FileNode
	resolvePlayHits int
	mu              sync.Mutex
	listDelay       time.Duration
}

func (f *mockCloudFS) Kind() string { return f.kind }
func (f *mockCloudFS) Capabilities() FSCapabilities {
	return FSCapabilities{IsRemote: true, SupportsSubtitle: true, DefaultMinDelay: time.Millisecond, MaxSafeThreads: 6}
}
func (f *mockCloudFS) ProbeRoot(ctx context.Context, serverID, rootID string) error { return ctx.Err() }
func (f *mockCloudFS) ListDir(ctx context.Context, serverID, dirID string) ([]FileNode, error) {
	if f.listDelay > 0 {
		select {
		case <-time.After(f.listDelay):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return f.nodes[dirID], nil
}
func (f *mockCloudFS) ResolvePlay(ctx context.Context, serverID string, node FileNode) (*source.ResolvedPlay, error) {
	f.mu.Lock()
	f.resolvePlayHits++
	f.mu.Unlock()
	rp := source.Simple("https://cdn.cloud.example/stream/"+node.ID, node.Name, map[string]string{
		"Cookie":     "sid=abc123",
		"Referer":    "https://pan.example.com/",
		"User-Agent": "LinPlayer/1.0",
	})
	return &rp, nil
}

func TestStreamingLargeDirBatchingReadOnlyCancelTMDBErrorsAndCloudHeaders(t *testing.T) {
	tmpRoot := t.TempDir()
	paths.SetRoot(filepath.Join(tmpRoot, "appdata"))

	// Build a large flat directory with 35 distinct movies (> maxDirBatchSize=16)
	moviePrefixes := []string{
		"Aurora", "Beacon", "Cipher", "Drifter", "Eclipse", "Falcon", "Glacier",
		"Horizon", "Ignite", "Jubilee", "Kinetic", "Lantern", "Mirage", "Nebula",
		"Odyssey", "Phantom", "Quantum", "Radiant", "Solstice", "Tempest", "Umbra",
		"Vortex", "Whisper", "Xenon", "Zephyr", "Albatross", "Bastion", "Cascade",
		"Dominion", "Equinox", "Fortress", "Genesis", "Harbor", "Impulse", "Journey",
	}
	var files []FileNode
	for i := 1; i <= 35; i++ {
		name := moviePrefixes[i-1] + strconv.Itoa(i) + ".2024.2160p.HDR10.x265.mkv"
		files = append(files, FileNode{
			ID:      "fid-" + strconv.Itoa(i),
			Name:    name,
			RelPath: "Movies/" + name,
			Size:    2 << 30,
			ModTime: 1700000000 + int64(i),
		})
	}
	cloudFS := &mockCloudFS{
		kind:  "mockcloud",
		nodes: map[string][]FileNode{"": files},
	}

	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/search/movie":
			q := r.URL.Query().Get("query")
			// Extract numeric suffix from MovieTitleX<N>
			var id int64 = 1000
			for i := len(q) - 1; i >= 0; i-- {
				if q[i] < '0' || q[i] > '9' {
					if n, err := strconv.ParseInt(q[i+1:], 10, 64); err == nil && n > 0 {
						id = 1000 + n
					}
					break
				}
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"results": []map[string]any{
					{"id": id, "title": q, "original_title": q, "release_date": "2024-05-01", "popularity": 50.0, "vote_average": 8.0},
				},
			})
		case strings.HasPrefix(r.URL.Path, "/movie/"):
			idStr := strings.TrimPrefix(r.URL.Path, "/movie/")
			id, _ := strconv.ParseInt(idStr, 10, 64)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": id, "title": "电影" + idStr, "original_title": "Movie" + idStr,
				"overview": "简介" + idStr, "release_date": "2024-05-01", "runtime": 120,
				"vote_average": 8.2, "poster_path": "/p" + idStr + ".jpg", "backdrop_path": "/b" + idStr + ".jpg",
				"genres": []map[string]string{{"name": "科幻"}},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer tmdbSrv.Close()

	store := NewStore(filepath.Join(tmpRoot, "store"))
	_, _ = store.SaveSettings(GlobalSettings{Threads: 4, AIMode: AIModeOff})
	_, _ = store.SaveSourceConfig("cloud-srv-1", SourceScrapeConfig{Enabled: true, DefaultView: "library"})

	tmdb := &TMDBClient{
		BaseURL:    tmdbSrv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "valid-key",
		HTTPClient: tmdbSrv.Client(),
		CacheDir:   filepath.Join(tmpRoot, "tmdb_cache"),
		mem:        map[string]tmdbMemEntry{},
	}

	var evMu sync.Mutex
	var indexUpdatedEvents int
	scanner := NewScanManager(store, tmdb, nil)
	scanner.ProgressThrottle = 0
	scanner.FSResolver = func(serverID string) (MediaFS, error) { return cloudFS, nil }
	scanner.EmitEvent = func(name string, data any, mergeKey string) {
		if name == "localmedia.scanProgress" {
			if st, ok := data.(ScanStatus); ok && st.IndexUpdated {
				evMu.Lock()
				indexUpdatedEvents++
				evMu.Unlock()
			}
		}
	}

	if err := scanner.RunScanSync(context.Background(), "cloud-srv-1", false); err != nil {
		t.Fatalf("large dir scan failed: %v", err)
	}
	if indexUpdatedEvents < 2 {
		t.Fatalf("expected multiple incremental index_updated=true progress events, got %d", indexUpdatedEvents)
	}
	if cloudFS.resolvePlayHits != 0 {
		t.Fatalf("scanner MUST be strictly read-only during scan, but ResolvePlay called %d times", cloudFS.resolvePlayHits)
	}

	// Adapter ResolveStream passes through cloud direct URL & HTTP headers + codec/HDR metadata
	adapter := NewAdapter(store, scanner)
	sess := &emby.Session{Server: "cloud-srv-1", SourceKind: "mockcloud"}
	page, err := adapter.Items(context.Background(), sess, ViewMovies, nil)
	if err != nil || page.Total != 35 {
		t.Fatalf("expected 35 movies in adapter, got total=%d err=%v", page.Total, err)
	}
	first := page.Items[0]
	if first.PosterURL == "" || first.BackdropURL == "" || first.VideoHeight == nil || *first.VideoHeight != 2160 || first.VideoRange == nil || *first.VideoRange != "HDR10" {
		t.Fatalf("adapter poster-wall metadata incomplete: %+v", first)
	}
	mvs, err := adapter.MediaVersions(context.Background(), sess, first.ID, "")
	if err != nil || len(mvs) != 1 || len(mvs[0].Streams) == 0 || mvs[0].Streams[0].Codec != "HEVC" {
		t.Fatalf("expected HEVC codec tag in MediaVersions before probe, got %+v err=%v", mvs, err)
	}
	target, err := adapter.ResolveStream(context.Background(), sess, first.ID, "", "")
	if err != nil || !strings.HasPrefix(target.URL, "https://cdn.cloud.example/stream/") {
		t.Fatalf("ResolveStream cloud URL mismatch: %+v err=%v", target, err)
	}
	if target.Headers["Cookie"] != "sid=abc123" || target.Headers["Referer"] != "https://pan.example.com/" || target.Headers["User-Agent"] != "LinPlayer/1.0" {
		t.Fatalf("ResolveStream cloud headers not preserved: %+v", target.Headers)
	}

	// TMDB 401 unauthorized surfaces clear error message in ScanStatus
	tmdb401Srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer tmdb401Srv.Close()
	tmdb401 := &TMDBClient{
		BaseURL:    tmdb401Srv.URL,
		APIKey:     "bad-key",
		HTTPClient: tmdb401Srv.Client(),
		CacheDir:   filepath.Join(tmpRoot, "tmdb_401_cache"),
		mem:        map[string]tmdbMemEntry{},
	}
	scanner401 := NewScanManager(store, tmdb401, nil)
	scanner401.FSResolver = func(serverID string) (MediaFS, error) {
		return &mockCloudFS{kind: "mockcloud", nodes: map[string][]FileNode{"": files[:1]}}, nil
	}
	scanner401.EmitEvent = func(string, any, string) {}
	_ = scanner401.RunScanSync(context.Background(), "cloud-401", false)
	st401 := scanner401.Status("cloud-401")
	if !strings.Contains(st401.Error, "401") {
		t.Fatalf("expected clear 401 error in ScanStatus, got %+v", st401)
	}

	// CancelScan stops in-flight scan immediately
	slowFS := &mockCloudFS{
		kind:      "mockcloud",
		listDelay: 500 * time.Millisecond,
		nodes:     map[string][]FileNode{"": files[:2]},
	}
	scannerCancel := NewScanManager(store, tmdb, nil)
	scannerCancel.FSResolver = func(serverID string) (MediaFS, error) { return slowFS, nil }
	scannerCancel.EmitEvent = func(string, any, string) {}
	started, err := scannerCancel.StartScan(context.Background(), "cloud-cancel", false)
	if err != nil || !started {
		t.Fatalf("StartScan failed: started=%v err=%v", started, err)
	}
	time.Sleep(30 * time.Millisecond)
	if !scannerCancel.CancelScan("cloud-cancel") {
		t.Fatalf("CancelScan returned false")
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if scannerCancel.Status("cloud-cancel").State == "canceled" {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if st := scannerCancel.Status("cloud-cancel"); st.State != "canceled" {
		t.Fatalf("expected canceled state after CancelScan, got %+v", st)
	}

	// AI fallback end-to-end with TMDB matching in ScanManager
	aiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]string{
					"content": `{"items":[{"idx":0,"media_type":"movie","title":"MovieTitleB1","year":2024,"tmdb_query":"MovieTitleB1","confidence":0.95}]}`,
				}},
			},
		})
	}))
	defer aiSrv.Close()
	aiRec := &AIRecognizer{
		HTTPClient: aiSrv.Client(),
		CachePath:  filepath.Join(tmpRoot, "ai_e2e_cache.json"),
		ConfigProvider: func() translate.Config {
			return translate.Config{
				Provider: translate.ProviderCustom,
				BaseURL:  aiSrv.URL + "/v1",
				APIKey:   "test-ai-key",
				Model:    "gpt-4o-mini",
			}
		},
	}
	_, _ = store.SaveSettings(GlobalSettings{Threads: 2, AIMode: AIModeFallback})
	scannerAI := NewScanManager(store, tmdb, aiRec)
	scannerAI.FSResolver = func(serverID string) (MediaFS, error) {
		return &mockCloudFS{
			kind: "mockcloud",
			nodes: map[string][]FileNode{
				"": {{ID: "cryptic-1", Name: "x99_abc.mkv", RelPath: "杂片/x99_abc.mkv", Size: 2 << 30}},
			},
		}, nil
	}
	scannerAI.EmitEvent = func(string, any, string) {}
	if err := scannerAI.RunScanSync(context.Background(), "cloud-ai", false); err != nil {
		t.Fatalf("AI fallback scan failed: %v", err)
	}
	aiIdx := store.LoadIndex("cloud-ai")
	if len(aiIdx.Movies) != 1 || len(aiIdx.Unmatched) != 0 {
		t.Fatalf("expected AI fallback to match cryptic file to TMDB movie, got movies=%d unmatched=%d", len(aiIdx.Movies), len(aiIdx.Unmatched))
	}
}

func TestAIFallbackEmptyTitleErrorSurfacingAndAIRecognizeUnmatched(t *testing.T) {
	tmpRoot := t.TempDir()
	paths.SetRoot(filepath.Join(tmpRoot, "appdata"))

	// Mock TMDB server:
	// - movie 3001 ("盗梦空间") only matches when year is relaxed (year=0) or multi search!
	// - tv 4001 ("三体") matches on /search/tv or /search/multi
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query().Get("query")
		year := r.URL.Query().Get("year")
		firstAirYear := r.URL.Query().Get("first_air_date_year")
		switch r.URL.Path {
		case "/search/movie":
			// Only match when year is relaxed (empty) to test year fallback chain
			if q == "盗梦空间" && year == "" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"results": []map[string]any{
						{"id": 3001, "title": "盗梦空间", "original_title": "Inception", "release_date": "2010-07-16", "popularity": 95.0, "vote_average": 8.4},
					},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/search/tv":
			if q == "三体" && firstAirYear == "" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"results": []map[string]any{
						{"id": 4001, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15", "popularity": 88.0, "vote_average": 8.3},
					},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/search/multi":
			if q == "盗梦空间" {
				_ = json.NewEncoder(w).Encode(map[string]any{
					"results": []map[string]any{
						{"id": 3001, "media_type": "movie", "title": "盗梦空间", "original_title": "Inception", "release_date": "2010-07-16", "popularity": 95.0, "vote_average": 8.4},
					},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []any{}})
		case "/movie/3001":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 3001, "title": "盗梦空间", "original_title": "Inception", "release_date": "2010-07-16",
				"overview": "梦境窃贼", "runtime": 148, "vote_average": 8.4, "poster_path": "/p3001.jpg",
			})
		case "/tv/4001":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": 4001, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15",
				"overview": "地球往事", "vote_average": 8.3, "poster_path": "/p4001.jpg",
			})
		case "/tv/4001/season/1":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"season_number": 1, "name": "第 1 季",
				"episodes": []map[string]any{
					{"episode_number": 3, "name": "第 3 集", "runtime": 45},
				},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer tmdbSrv.Close()

	var aiCalls int
	var aiMu sync.Mutex
	aiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var reqBody map[string]any
		_ = json.NewDecoder(r.Body).Decode(&reqBody)
		if _, hasRF := reqBody["response_format"]; hasRF {
			w.WriteHeader(http.StatusBadRequest)
			_, _ = w.Write([]byte(`{"error":"response_format not supported"}`))
			return
		}
		msgs, _ := reqBody["messages"].([]any)
		var userContent string
		if len(msgs) >= 2 {
			if m, ok := msgs[1].(map[string]any); ok {
				userContent, _ = m["content"].(string)
			}
		}
		var inputs []struct {
			Idx  int    `json:"idx"`
			Path string `json:"path"`
		}
		_ = json.Unmarshal([]byte(userContent), &inputs)

		aiMu.Lock()
		aiCalls++
		aiMu.Unlock()

		items := make([]map[string]any, 0, len(inputs))
		for _, in := range inputs {
			if strings.Contains(in.Path, "santi") || strings.Contains(in.Path, "ep03") {
				items = append(items, map[string]any{
					"idx":        in.Idx,
					"media_type": "tv",
					"title":      "三体",
					"year":       2024, // intentionally off-by-1 to test year relaxation
					"season":     1,
					"episode":    3,
					"tmdb_query": "三体",
					"confidence": 0.90,
				})
			} else {
				items = append(items, map[string]any{
					"idx":        in.Idx,
					"media_type": "movie",
					"title":      "盗梦空间",
					"year":       2011, // intentionally off-by-1 to test year relaxation
					"tmdb_query": "盗梦空间",
					"confidence": 0.92,
				})
			}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]string{
					"content": func() string {
						b, _ := json.Marshal(map[string]any{"items": items})
						return string(b)
					}(),
				}},
			},
		})
	}))
	defer aiSrv.Close()

	store := NewStore(filepath.Join(tmpRoot, "store"))
	_, _ = store.SaveSettings(GlobalSettings{Threads: 2, AIMode: AIModeFallback})

	tmdb := &TMDBClient{
		BaseURL:    tmdbSrv.URL,
		ImgBaseURL: "https://image.tmdb.org/t/p/w500",
		APIKey:     "test-tmdb-key",
		HTTPClient: tmdbSrv.Client(),
		CacheDir:   filepath.Join(tmpRoot, "tmdb_cache"),
		mem:        map[string]tmdbMemEntry{},
	}
	aiRec := &AIRecognizer{
		HTTPClient: aiSrv.Client(),
		CachePath:  filepath.Join(tmpRoot, "ai_tpl.json"),
		ConfigProvider: func() translate.Config {
			return translate.Config{
				Provider: translate.ProviderCustom,
				BaseURL:  aiSrv.URL + "/v1",
				APIKey:   "test-ai-key",
				Model:    "deepseek-chat",
			}
		},
	}

	// 1. grp.Title == "" in AIModeFallback MUST still trigger AI, match via TMDB year-relax fallback, and remove from Unmatched
	scanner := NewScanManager(store, tmdb, aiRec)
	scanner.EmitEvent = func(string, any, string) {}
	sched := NewScheduler(2, FSCapabilities{})

	// Pre-seed unmatched entry so we verify it gets removed upon binding
	store.MutateIndex("empty-title-srv", func(idx *MediaIndex) {
		idx.Unmatched["f-empty"] = &FileBinding{
			FileID:   "f-empty",
			RelPath:  "1080p.x265.mkv",
			FileName: "1080p.x265.mkv",
		}
	})
	emptyTitleGroup := ClusterGroup{
		Title:      "", // explicitly empty!
		MediaType:  "movie",
		Confidence: 0.2,
		Items: []ClusterItem{
			{
				Node: FileNode{ID: "f-empty", Name: "1080p.x265.mkv", RelPath: "1080p.x265.mkv", Size: 2 << 30},
			},
		},
	}
	byID := map[string]discoveredVideo{
		"f-empty": {
			RootID: "",
			Node:   FileNode{ID: "f-empty", Name: "1080p.x265.mkv", RelPath: "1080p.x265.mkv", Size: 2 << 30},
		},
	}
	matched, unmatched, err := scanner.matchAndBindGroup(context.Background(), sched, aiRec, AIModeFallback, "empty-title-srv", emptyTitleGroup, byID)
	if err != nil || matched != 1 || unmatched != 0 {
		t.Fatalf("expected empty-title fallback to match via AI+TMDB, got matched=%d unmatched=%d err=%v", matched, unmatched, err)
	}
	emptyIdx := store.LoadIndex("empty-title-srv")
	if len(emptyIdx.Movies) != 1 || len(emptyIdx.Unmatched) != 0 {
		t.Fatalf("expected 1 movie and 0 unmatched after empty-title AI fallback, got movies=%d unmatched=%d", len(emptyIdx.Movies), len(emptyIdx.Unmatched))
	}

	// 2. AI config missing API Key surfaces clear Chinese error in ScanStatus.Error without aborting scan
	badAIRec := &AIRecognizer{
		CachePath: filepath.Join(tmpRoot, "bad_ai_tpl.json"),
		ConfigProvider: func() translate.Config {
			return translate.Config{
				Provider: translate.ProviderDeepSeek,
				APIKey:   "",
			}
		},
	}
	scannerBadAI := NewScanManager(store, tmdb, badAIRec)
	scannerBadAI.FSResolver = func(serverID string) (MediaFS, error) {
		return &mockCloudFS{
			kind: "mockcloud",
			nodes: map[string][]FileNode{
				"": {{ID: "cryptic-bad", Name: "x99_abc.mkv", RelPath: "杂片/x99_abc.mkv", Size: 2 << 30}},
			},
		}, nil
	}
	scannerBadAI.EmitEvent = func(string, any, string) {}
	if err := scannerBadAI.RunScanSync(context.Background(), "bad-ai-srv", false); err != nil {
		t.Fatalf("scan should not fail fatally on missing AI key: %v", err)
	}
	stBad := scannerBadAI.Status("bad-ai-srv")
	if !strings.Contains(stBad.Error, "AI API Key") || !strings.Contains(stBad.Error, "AI 字幕翻译") {
		t.Fatalf("expected clear Chinese AI key error in ScanStatus, got %+v", stBad)
	}

	// 3. AIRecognizeUnmatched rejects invalid AI config with clear Chinese error
	if _, _, err := scannerBadAI.AIRecognizeUnmatched(context.Background(), "bad-ai-srv"); err == nil || !strings.Contains(err.Error(), "AI 字幕翻译") {
		t.Fatalf("expected clear Chinese config error from AIRecognizeUnmatched, got err=%v", err)
	}

	// 4. AIRecognizeUnmatched returns started=false, total=0 when no unmatched files exist
	started0, total0, err0 := scanner.AIRecognizeUnmatched(context.Background(), "empty-title-srv")
	if err0 != nil || started0 || total0 != 0 {
		t.Fatalf("expected started=false total=0 when unmatched empty, got started=%v total=%d err=%v", started0, total0, err0)
	}

	// 5. AIRecognizeUnmatched batch-recognizes existing idx.Unmatched entries and moves them into Movies & Series
	srvID := "unmatched-batch-srv"
	store.MutateIndex(srvID, func(idx *MediaIndex) {
		idx.Unmatched["u-mov-1"] = &FileBinding{
			FileID:    "u-mov-1",
			RelPath:   "杂片/weird_movie_001.mkv",
			FileName:  "weird_movie_001.mkv",
			SizeBytes: 2 << 30,
		}
		idx.FileMap["u-mov-1"] = UnmatchedItemID("u-mov-1")
		idx.Unmatched["u-tv-1"] = &FileBinding{
			FileID:    "u-tv-1",
			RelPath:   "杂片/santi_ep03.mkv",
			FileName:  "santi_ep03.mkv",
			SizeBytes: 1 << 30,
		}
		idx.FileMap["u-tv-1"] = UnmatchedItemID("u-tv-1")
	})
	_ = store.SaveIndex(srvID, store.LoadIndex(srvID))

	var evMu sync.Mutex
	var progressUpdated int
	var finishedReceived bool
	scannerBatch := NewScanManager(store, tmdb, aiRec)
	scannerBatch.ProgressThrottle = 0
	scannerBatch.EmitEvent = func(name string, data any, mergeKey string) {
		evMu.Lock()
		defer evMu.Unlock()
		if name == "localmedia.scanProgress" {
			if st, ok := data.(ScanStatus); ok && st.IndexUpdated {
				progressUpdated++
			}
		}
		if name == "localmedia.scanFinished" {
			finishedReceived = true
		}
	}

	started, total, err := scannerBatch.AIRecognizeUnmatched(context.Background(), srvID)
	if err != nil || !started || total != 2 {
		t.Fatalf("AIRecognizeUnmatched start unexpected: started=%v total=%d err=%v", started, total, err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if scannerBatch.Status(srvID).State == "done" {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	stDone := scannerBatch.Status(srvID)
	if stDone.State != "done" || stDone.Matched != 2 || stDone.Unmatched != 0 {
		t.Fatalf("AIRecognizeUnmatched final status unexpected: %+v", stDone)
	}
	evMu.Lock()
	pu, fr := progressUpdated, finishedReceived
	evMu.Unlock()
	if pu < 1 || !fr {
		t.Fatalf("expected scanProgress(index_updated=true) and scanFinished events, got progressUpdated=%d finished=%v", pu, fr)
	}

	finalIdx := store.LoadIndex(srvID)
	if len(finalIdx.Movies) != 1 || len(finalIdx.Series) != 1 || len(finalIdx.Unmatched) != 0 {
		t.Fatalf("expected 1 movie, 1 series, 0 unmatched after AIRecognizeUnmatched, got movies=%d series=%d unmatched=%d",
			len(finalIdx.Movies), len(finalIdx.Series), len(finalIdx.Unmatched))
	}
	if ser := finalIdx.Series[SeriesItemID(4001)]; ser == nil || ser.Seasons[1] == nil || ser.Seasons[1].Episodes[3] == nil {
		t.Fatalf("expected Series 4001 S01E03 to be populated, got %+v", ser)
	}
}
