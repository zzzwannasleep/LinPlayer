package prefs

import (
	"os"
	"path/filepath"
	"testing"

	"linplayer/core/config"
	"linplayer/core/transcribe"
)

func TestASRPrefsCommands(t *testing.T) {
	setup(t)

	r1 := call(t, 9201, "prefs.getAsr", map[string]any{})
	if !r1.OK {
		t.Fatalf("prefs.getAsr failed: %s %s", r1.Code, r1.Msg)
	}
	if r1.Data["default_model"] != "whisper-turbo" || r1.Data["backend"] != "auto" || r1.Data["auto_translate"] != true {
		t.Fatalf("default ASR settings mismatch: %#v", r1.Data)
	}
	models, _ := r1.Data["models"].([]any)
	if len(models) != 3 {
		t.Fatalf("expected 3 modern models, got %d", len(models))
	}

	r2 := call(t, 9202, "prefs.setAsr", map[string]any{
		"default_model":  "kotoba-whisper",
		"backend":        "cpu",
		"language":       "ja",
		"auto_translate": true,
		"mirror_base":    "https://hf-mirror.com/",
	})
	if !r2.OK {
		t.Fatalf("prefs.setAsr failed: %s %s", r2.Code, r2.Msg)
	}
	if r2.Data["default_model"] != "kotoba-whisper" || r2.Data["backend"] != "cpu" || r2.Data["language"] != "ja" || r2.Data["mirror_base"] != "https://hf-mirror.com" {
		t.Fatalf("saved ASR settings mismatch: %#v", r2.Data)
	}

	// 旧模型键必须被拒绝
	if rBad := call(t, 9203, "prefs.setAsr", map[string]any{"default_model": "base"}); rBad.OK {
		t.Fatalf("legacy model key 'base' should be rejected")
	}

	// 验证持久化落盘
	reloaded := config.Current().PrefsOf().ASROf()
	if reloaded.DefaultModel != "kotoba-whisper" || reloaded.Backend != "cpu" || reloaded.Language != "ja" {
		t.Fatalf("reloaded ASR prefs mismatch: %#v", reloaded)
	}

	// 硬件探测命令
	rProbe := call(t, 9204, "prefs.probeAsrHardware", map[string]any{})
	if !rProbe.OK {
		t.Fatalf("prefs.probeAsrHardware failed: %s %s", rProbe.Code, rProbe.Msg)
	}

	// 旧模型清理命令
	if err := os.MkdirAll(transcribe.ModelsDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(transcribe.ModelsDir(), "ggml-base.bin"), make([]byte, 4096), 0o644); err != nil {
		t.Fatal(err)
	}
	rPurge := call(t, 9205, "prefs.purgeLegacyWhisperModels", map[string]any{})
	if !rPurge.OK {
		t.Fatalf("prefs.purgeLegacyWhisperModels failed: %s %s", rPurge.Code, rPurge.Msg)
	}
	if rPurge.Data["removed"] != float64(1) || rPurge.Data["freed_bytes"] != float64(4096) {
		t.Fatalf("purge result mismatch: %#v", rPurge.Data)
	}
}
