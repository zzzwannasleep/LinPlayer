package danmaku

import "testing"

func TestNormalizeMatchInput(t *testing.T) {
	t.Run("anime fansub bracket filename", func(t *testing.T) {
		in := &MatchInput{
			Title:    "[桜都字幕组] 葬送的芙莉莲 [05][1080p][简繁内封]",
			FileName: "[桜都字幕组] 葬送的芙莉莲 [05][1080p][简繁内封].mkv",
		}
		NormalizeMatchInput(in)
		if in.Title != "葬送的芙莉莲" {
			t.Fatalf("got title %q, want %q", in.Title, "葬送的芙莉莲")
		}
		if in.EpisodeNo == nil || *in.EpisodeNo != 5 {
			t.Fatalf("got ep %v, want 5", in.EpisodeNo)
		}
	})

	t.Run("western SxxExx dot filename", func(t *testing.T) {
		in := &MatchInput{
			Title:    "Harry.Potter.S01E02.2026.2160p.HMAX.WEB-DL.H.265.DV.HDR.mkv",
			FileName: "Harry.Potter.S01E02.2026.2160p.HMAX.WEB-DL.H.265.DV.HDR.mkv",
		}
		NormalizeMatchInput(in)
		if in.Title != "Harry Potter" {
			t.Fatalf("got title %q, want %q", in.Title, "Harry Potter")
		}
		if in.SeasonNo == nil || *in.SeasonNo != 1 {
			t.Fatalf("got season %v, want 1", in.SeasonNo)
		}
		if in.EpisodeNo == nil || *in.EpisodeNo != 2 {
			t.Fatalf("got ep %v, want 2", in.EpisodeNo)
		}
	})

	t.Run("chinese episode filename", func(t *testing.T) {
		in := &MatchInput{
			Title:    "庆余年 第2季 第12集 4K.mp4",
			FileName: "庆余年 第2季 第12集 4K.mp4",
		}
		NormalizeMatchInput(in)
		if in.SeasonNo == nil || *in.SeasonNo != 2 {
			t.Fatalf("got season %v, want 2", in.SeasonNo)
		}
		if in.EpisodeNo == nil || *in.EpisodeNo != 12 {
			t.Fatalf("got ep %v, want 12", in.EpisodeNo)
		}
	})

	t.Run("clean scraped title stays untouched", func(t *testing.T) {
		s := int64(1)
		e := int64(3)
		in := &MatchInput{
			Title:     "葬送的芙莉莲",
			FileName:  "Frieren.S01E03.1080p.mkv",
			SeasonNo:  &s,
			EpisodeNo: &e,
		}
		NormalizeMatchInput(in)
		if in.Title != "葬送的芙莉莲" {
			t.Fatalf("got title %q, want unchanged", in.Title)
		}
		if *in.SeasonNo != 1 || *in.EpisodeNo != 3 {
			t.Fatalf("season/ep changed unexpectedly")
		}
	})

	t.Run("does not mistake 1080 or 2024 for episode", func(t *testing.T) {
		in := &MatchInput{
			Title:    "Dune.Part.Two.2024.1080p.BluRay.x265.mkv",
			FileName: "Dune.Part.Two.2024.1080p.BluRay.x265.mkv",
		}
		NormalizeMatchInput(in)
		if in.Title != "Dune Part Two" {
			t.Fatalf("got title %q, want %q", in.Title, "Dune Part Two")
		}
		if in.EpisodeNo != nil {
			t.Fatalf("expected nil episode for movie, got %d", *in.EpisodeNo)
		}
	})
}
