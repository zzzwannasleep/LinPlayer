package emby

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func withFakeTMDB(t *testing.T, h http.HandlerFunc) {
	t.Helper()
	t.Setenv("XDG_CACHE_HOME", t.TempDir())
	t.Setenv("LOCALAPPDATA", t.TempDir())
	srv := httptest.NewServer(h)
	t.Cleanup(srv.Close)

	oldBase, oldImg := tmdbPersonBase, tmdbPersonImgBase
	tmdbPersonBase = srv.URL
	tmdbPersonImgBase = "https://image.tmdb.org/t/p/w342"
	tmdbPersonMemMu.Lock()
	tmdbPersonMem = map[string]tmdbPersonCacheEntry{}
	tmdbPersonMemMu.Unlock()
	t.Cleanup(func() {
		tmdbPersonBase = oldBase
		tmdbPersonImgBase = oldImg
		tmdbPersonMemMu.Lock()
		tmdbPersonMem = map[string]tmdbPersonCacheEntry{}
		tmdbPersonMemMu.Unlock()
	})
}

func TestEnrichPersonFromTMDB_ByIDAndTranslationFallback(t *testing.T) {
	withFakeTMDB(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/person/12345" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"id": 12345,
			"name": "小清水亚美",
			"biography": "",
			"birthday": "1986-02-15",
			"place_of_birth": "Tokyo, Japan",
			"known_for_department": "Acting",
			"profile_path": "/ami.jpg",
			"translations": {
				"translations": [
					{"iso_639_1": "en", "iso_3166_1": "US", "data": {"biography": "Japanese voice actress."}},
					{"iso_639_1": "zh", "iso_3166_1": "TW", "data": {"biography": "日本女性聲優、歌手。"}}
				]
			}
		}`))
	})

	pd := &PersonDetail{ID: "p1", Name: "小清水亚美"}
	enrichPersonWithKey(context.Background(), pd, "12345", "test-key")

	if pd.Overview != "日本女性聲優、歌手。" {
		t.Fatalf("expected zh-TW fallback bio, got %q", pd.Overview)
	}
	if pd.Birthday == nil || *pd.Birthday != "1986-02-15" {
		t.Fatalf("expected birthday 1986-02-15, got %v", pd.Birthday)
	}
	if pd.BirthPlace == nil || *pd.BirthPlace != "Tokyo, Japan" {
		t.Fatalf("expected birth place, got %v", pd.BirthPlace)
	}
	if pd.KnownFor != "演员" {
		t.Fatalf("expected known_for 演员, got %q", pd.KnownFor)
	}
	if !pd.HasPrimary || pd.ImageURL != "https://image.tmdb.org/t/p/w342/ami.jpg" {
		t.Fatalf("expected TMDB image fallback, got has=%v url=%q", pd.HasPrimary, pd.ImageURL)
	}
}

func TestEnrichPersonFromTMDB_SearchByNamePreservesExistingFields(t *testing.T) {
	withFakeTMDB(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/search/person":
			_, _ = w.Write([]byte(`{"results":[{"id":999,"name":"宫崎骏","profile_path":"/miyazaki.jpg"}]}`))
		case "/person/999":
			_, _ = w.Write([]byte(`{
				"id": 999,
				"name": "宫崎骏",
				"biography": "日本著名动画导演。",
				"birthday": "1941-01-05",
				"place_of_birth": "日本东京",
				"known_for_department": "Directing",
				"profile_path": "/miyazaki.jpg"
			}`))
		default:
			http.NotFound(w, r)
		}
	})

	existingImg := "https://uhd.example/img/p999.jpg"
	pd := &PersonDetail{
		ID:         "p999",
		Name:       "宫崎骏",
		HasPrimary: true,
		ImageURL:   existingImg,
	}
	enrichPersonWithKey(context.Background(), pd, "", "test-key")

	if pd.Overview != "日本著名动画导演。" {
		t.Fatalf("expected zh-CN bio, got %q", pd.Overview)
	}
	if pd.KnownFor != "导演" {
		t.Fatalf("expected known_for 导演, got %q", pd.KnownFor)
	}
	if pd.ImageURL != existingImg {
		t.Fatalf("must preserve existing server image_url, got %q", pd.ImageURL)
	}
}
