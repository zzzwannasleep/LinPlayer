package sync

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"linplayer/core/config"
	"linplayer/core/paths"
)

func setupSyncTestConfig(t *testing.T) {
	t.Helper()
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatalf("config.Load failed: %v", err)
	}
}

func TestDucklogClientID_Reveal(t *testing.T) {
	t.Setenv("LP_DUCKLOG_CLIENT_ID", "")
	got := DucklogClientID()
	want := "55c88012ba65479af2dadce03a60f0a5dc160c78519da471"
	if got != want {
		t.Fatalf("DucklogClientID() = %q, want %q", got, want)
	}
}

func TestDucklogDeviceCodeAndPoll(t *testing.T) {
	setupSyncTestConfig(t)

	authSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/oauth/device/code":
			var body map[string]string
			_ = json.NewDecoder(r.Body).Decode(&body)
			if body["client_id"] != DucklogClientID() {
				http.Error(w, "bad client_id", http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"device_code":      "dev-123",
				"user_code":        "ABCD2345",
				"verification_url": "https://ducklog.feifeiduck.cn/activate",
				"interval":         5,
				"expires_in":       600,
			})
		case "/oauth/device/token":
			var body map[string]string
			_ = json.NewDecoder(r.Body).Decode(&body)
			if body["code"] == "pending-code" {
				w.WriteHeader(http.StatusBadRequest)
				_ = json.NewEncoder(w).Encode(map[string]string{"error": "authorization_pending"})
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"access_token":  "duck-access-1",
				"refresh_token": "duck-refresh-1",
				"expires_in":    86400,
				"created_at":    1765612800,
			})
		default:
			http.NotFound(w, r)
		}
	}))
	defer authSrv.Close()

	apiSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/users/me" {
			if r.Header.Get("trakt-api-key") != DucklogClientID() {
				http.Error(w, "missing key", http.StatusForbidden)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"username": "8K7M2XP9W4TN",
				"name":     "Alex",
			})
			return
		}
		http.NotFound(w, r)
	}))
	defer apiSrv.Close()

	oldAuth, oldAPI := DucklogAuth, DucklogAPI
	DucklogAuth, DucklogAPI = authSrv.URL, apiSrv.URL
	t.Cleanup(func() { DucklogAuth, DucklogAPI = oldAuth, oldAPI })

	dc, err := DucklogRequestDeviceCode(context.Background())
	if err != nil {
		t.Fatalf("DucklogRequestDeviceCode error: %v", err)
	}
	if dc.UserCode != "ABCD2345" || dc.DeviceCode != "dev-123" {
		t.Fatalf("unexpected device code: %+v", dc)
	}

	pending := DucklogPollOnce(context.Background(), "pending-code")
	if pending.State != "pending" {
		t.Fatalf("expected pending, got %+v", pending)
	}

	ok := DucklogPollOnce(context.Background(), "dev-123")
	if ok.State != "authorized" || ok.rawAccount == nil {
		t.Fatalf("expected authorized, got %+v", ok)
	}
	if ok.rawAccount.Username == nil || *ok.rawAccount.Username != "Alex" {
		t.Fatalf("expected username Alex, got %v", ok.rawAccount.Username)
	}
	if ok.rawAccount.UserID == nil || *ok.rawAccount.UserID != "8K7M2XP9W4TN" {
		t.Fatalf("expected userID 8K7M2XP9W4TN, got %v", ok.rawAccount.UserID)
	}
}

func TestMigrateTraktToDucklog_StripsTraktID(t *testing.T) {
	setupSyncTestConfig(t)

	future := NowMs() + 3600_000
	if err := Save("trakt", &Account{Service: "trakt", AccessToken: "trakt-tok", ExpiresAt: &future}); err != nil {
		t.Fatal(err)
	}
	if err := Save("ducklog", &Account{Service: "ducklog", AccessToken: "duck-tok", ExpiresAt: &future}); err != nil {
		t.Fatal(err)
	}

	traktSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Pagination-Page-Count", "1")
		switch r.URL.Path {
		case "/sync/history/movies":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"watched_at": "2026-01-01T12:00:00.000Z",
					"movie": map[string]any{
						"title": "The Matrix",
						"year":  1999,
						"ids":   map[string]any{"trakt": 999999, "tmdb": 603, "imdb": "tt0133093", "slug": "the-matrix-1999"},
					},
				},
			})
		case "/sync/history/episodes":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"watched_at": "2026-01-02T12:00:00.000Z",
					"show": map[string]any{
						"title": "Breaking Bad",
						"year":  2008,
						"ids":   map[string]any{"trakt": 888888, "tmdb": 1396},
					},
					"episode": map[string]any{"season": 1, "number": 2},
				},
			})
		case "/sync/watchlist/movies":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"movie": map[string]any{
						"title": "Inception",
						"year":  2010,
						"ids":   map[string]any{"trakt": 777777, "tmdb": 27205},
					},
				},
			})
		case "/sync/watchlist/shows":
			_ = json.NewEncoder(w).Encode([]map[string]any{})
		default:
			http.NotFound(w, r)
		}
	}))
	defer traktSrv.Close()

	var sawHistoryMovies, sawHistoryShows, sawWatchlist bool
	duckSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		switch r.URL.Path {
		case "/sync/history":
			if ms, ok := body["movies"].([]any); ok && len(ms) == 1 {
				sawHistoryMovies = true
				m := ms[0].(map[string]any)
				ids := m["ids"].(map[string]any)
				if _, hasTrakt := ids["trakt"]; hasTrakt {
					t.Errorf("movie ids must not contain trakt ID: %v", ids)
				}
				if ids["tmdb"].(float64) != 603 {
					t.Errorf("expected tmdb=603, got %v", ids["tmdb"])
				}
				w.WriteHeader(http.StatusCreated)
				_ = json.NewEncoder(w).Encode(map[string]any{"added": map[string]any{"movies": 1}})
				return
			}
			if ss, ok := body["shows"].([]any); ok && len(ss) == 1 {
				sawHistoryShows = true
				s := ss[0].(map[string]any)
				ids := s["ids"].(map[string]any)
				if _, hasTrakt := ids["trakt"]; hasTrakt {
					t.Errorf("show ids must not contain trakt ID: %v", ids)
				}
				if ids["tmdb"].(float64) != 1396 {
					t.Errorf("expected tmdb=1396, got %v", ids["tmdb"])
				}
				w.WriteHeader(http.StatusCreated)
				_ = json.NewEncoder(w).Encode(map[string]any{"added": map[string]any{"episodes": 1}})
				return
			}
		case "/sync/watchlist":
			sawWatchlist = true
			w.WriteHeader(http.StatusCreated)
			_ = json.NewEncoder(w).Encode(map[string]any{"added": map[string]any{"movies": 1}})
			return
		}
		http.NotFound(w, r)
	}))
	defer duckSrv.Close()

	oldTrakt, oldDuck := TraktAPI, DucklogAPI
	TraktAPI, DucklogAPI = traktSrv.URL, duckSrv.URL
	t.Cleanup(func() { TraktAPI, DucklogAPI = oldTrakt, oldDuck })

	res, err := MigrateTraktToDucklog(context.Background(), MigrateTraktToDucklogOptions{
		IncludeHistory:   true,
		IncludeWatchlist: true,
		IncludeFavorites: false,
	})
	if err != nil {
		t.Fatalf("MigrateTraktToDucklog failed: %v", err)
	}
	if !sawHistoryMovies || !sawHistoryShows || !sawWatchlist {
		t.Fatalf("missing requests: movies=%v shows=%v watchlist=%v", sawHistoryMovies, sawHistoryShows, sawWatchlist)
	}
	if res.HistoryMoviesAdded != 1 || res.HistoryEpisodesAdded != 1 || res.WatchlistMoviesAdded != 1 {
		t.Fatalf("unexpected result: %+v", res)
	}
}
