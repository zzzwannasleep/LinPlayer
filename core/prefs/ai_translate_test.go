package prefs

import (
	"testing"

	"linplayer/core/config"
)

func TestAITranslatePrefsCommands(t *testing.T) {
	setup(t)

	// 1. 默认值
	r1 := call(t, 9101, "prefs.getAiTranslate", map[string]any{})
	if !r1.OK {
		t.Fatalf("prefs.getAiTranslate failed: %s %s", r1.Code, r1.Msg)
	}
	if r1.Data["provider"] != "deepseek" || r1.Data["style_preset"] != float64(1) ||
		r1.Data["layout_order"] != "trans_top" || r1.Data["concurrency"] != float64(3) {
		t.Fatalf("unexpected defaults: %#v", r1.Data)
	}

	// 2. 越界值拒绝（不静默吞）
	if r := call(t, 9102, "prefs.setAiTranslate", map[string]any{"style_preset": float64(9)}); r.OK {
		t.Fatalf("expected invalid style_preset error")
	}
	if r := call(t, 9103, "prefs.setAiTranslate", map[string]any{"concurrency": float64(10)}); r.OK {
		t.Fatalf("expected invalid concurrency error")
	}

	// 3. 合法更新并落盘
	r2 := call(t, 9104, "prefs.setAiTranslate", map[string]any{
		"provider":       "siliconflow",
		"style_preset":   float64(3),
		"layout_order":   "trans_top",
		"force_style":    true,
		"bilingual_mode": "bilingual",
		"concurrency":    float64(4),
		"api_key":        "sk-demo1234567890",
		"glossary":       "Stark=史塔克",
	})
	if !r2.OK {
		t.Fatalf("prefs.setAiTranslate failed: %s %s", r2.Code, r2.Msg)
	}
	if r2.Data["style_preset"] != float64(3) || r2.Data["layout_order"] != "trans_top" ||
		r2.Data["force_style"] != true || r2.Data["api_key_masked"] != "sk-d****7890" {
		t.Fatalf("unexpected saved settings: %#v", r2.Data)
	}

	// 4. 从 config 重读验证持久化生效
	reloaded := config.Current().PrefsOf().AITranslateOf()
	if reloaded.StylePreset != 3 || reloaded.LayoutOrder != "trans_top" || reloaded.Glossary != "Stark=史塔克" {
		t.Fatalf("reloaded prefs mismatch: %#v", reloaded)
	}
}
