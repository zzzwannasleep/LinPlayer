package prefs

import (
	"context"
	"strings"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/translate"
)

// AiTranslateSettings 设置页展示与编辑 AI 字幕翻译的完整载荷。
type AiTranslateSettings struct {
	Provider           string                     `json:"provider"`
	BaseURL            string                     `json:"base_url"`
	APIKey             string                     `json:"api_key"`
	APIKeyMasked       string                     `json:"api_key_masked"`
	HasAPIKey          bool                       `json:"has_api_key"`
	Model              string                     `json:"model"`
	TargetLang         string                     `json:"target_lang"`
	StylePreset        int                        `json:"style_preset"`
	LayoutOrder        string                     `json:"layout_order"`
	ForceStyle         bool                       `json:"force_style"`
	BilingualMode      string                     `json:"bilingual_mode"`
	Concurrency        int                        `json:"concurrency"`
	Glossary           string                     `json:"glossary"`
	CustomOrigFont     string                     `json:"custom_orig_font"`
	CustomTransFont    string                     `json:"custom_trans_font"`
	CustomOrigSize     int                        `json:"custom_orig_size"`
	CustomTransSize    int                        `json:"custom_trans_size"`
	CustomLineGap      int                        `json:"custom_line_gap"`
	CustomOrigColor    string                     `json:"custom_orig_color"`
	CustomOrigOutline  string                     `json:"custom_orig_outline"`
	CustomTransColor   string                     `json:"custom_trans_color"`
	CustomTransOutline string                     `json:"custom_trans_outline"`
	Presets            []translate.ProviderPreset `json:"presets"`
	Styles             []translate.StylePreset    `json:"styles"`
}

func aiSettingsFrom(a config.AITranslatePrefs) AiTranslateSettings {
	c := a.Clamped()
	return AiTranslateSettings{
		Provider:           c.Provider,
		BaseURL:            c.BaseURL,
		APIKey:             c.APIKey,
		APIKeyMasked:       translate.MaskAPIKey(c.APIKey),
		HasAPIKey:          c.APIKey != "",
		Model:              c.Model,
		TargetLang:         c.TargetLang,
		StylePreset:        c.StylePreset,
		LayoutOrder:        c.LayoutOrder,
		ForceStyle:         c.ForceStyle,
		BilingualMode:      c.BilingualMode,
		Concurrency:        c.Concurrency,
		Glossary:           c.Glossary,
		CustomOrigFont:     c.CustomOrigFont,
		CustomTransFont:    c.CustomTransFont,
		CustomOrigSize:     c.CustomOrigSize,
		CustomTransSize:    c.CustomTransSize,
		CustomLineGap:      c.CustomLineGap,
		CustomOrigColor:    c.CustomOrigColor,
		CustomOrigOutline:  c.CustomOrigOutline,
		CustomTransColor:   c.CustomTransColor,
		CustomTransOutline: c.CustomTransOutline,
		Presets:            translate.ProviderPresets,
		Styles:             translate.StylePresets,
	}
}

func registerAITranslateCommands() {
	bus.Register("prefs.getAiTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf()
		return aiSettingsFrom(p.AITranslateOf()), nil
	})

	bus.Register("prefs.setAiTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		c := config.Current()
		p := c.PrefsOf()
		cur := p.AITranslateOf()

		if v, ok := a["provider"].(string); ok {
			pv := strings.ToLower(strings.TrimSpace(v))
			switch pv {
			case "deepseek", "openai", "siliconflow", "ollama", "custom":
				cur.Provider = pv
			default:
				return nil, bus.NewErr(bus.EInvalid, "未知的翻译服务商: %s", v)
			}
		}
		if v, ok := a["base_url"].(string); ok {
			cur.BaseURL = strings.TrimRight(strings.TrimSpace(v), "/")
		}
		if v, ok := a["api_key"].(string); ok {
			cur.APIKey = strings.TrimSpace(v)
		}
		if v, ok := a["model"].(string); ok {
			cur.Model = strings.TrimSpace(v)
		}
		if v, ok := a["target_lang"].(string); ok {
			cur.TargetLang = strings.TrimSpace(v)
		}
		if v, ok := a["style_preset"].(float64); ok {
			n := int(v)
			if n < 1 || n > 4 {
				return nil, bus.NewErr(bus.EInvalid, "字幕样式编号只支持 1~4")
			}
			cur.StylePreset = n
		}
		if v, ok := a["layout_order"].(string); ok {
			lo := strings.TrimSpace(v)
			if lo != "trans_bottom" && lo != "trans_top" {
				return nil, bus.NewErr(bus.EInvalid, "排布方案只支持 trans_bottom / trans_top")
			}
			cur.LayoutOrder = lo
		}
		if v, ok := a["force_style"].(bool); ok {
			cur.ForceStyle = v
		}
		if v, ok := a["bilingual_mode"].(string); ok {
			bm := strings.TrimSpace(v)
			if bm != "bilingual" && bm != "target_only" {
				return nil, bus.NewErr(bus.EInvalid, "双语模式只支持 bilingual / target_only")
			}
			cur.BilingualMode = bm
		}
		if v, ok := a["concurrency"].(float64); ok {
			n := int(v)
			if n < 1 || n > 6 {
				return nil, bus.NewErr(bus.EInvalid, "并发数只支持 1~6")
			}
			cur.Concurrency = n
		}
		if v, ok := a["glossary"].(string); ok {
			cur.Glossary = strings.TrimSpace(v)
		}
		if v, ok := a["custom_orig_font"].(string); ok {
			cur.CustomOrigFont = strings.TrimSpace(v)
		}
		if v, ok := a["custom_trans_font"].(string); ok {
			cur.CustomTransFont = strings.TrimSpace(v)
		}
		if v, ok := a["custom_orig_size"].(float64); ok {
			cur.CustomOrigSize = int(v)
		}
		if v, ok := a["custom_trans_size"].(float64); ok {
			cur.CustomTransSize = int(v)
		}
		if v, ok := a["custom_line_gap"].(float64); ok {
			cur.CustomLineGap = int(v)
		}
		if v, ok := a["custom_orig_color"].(string); ok {
			cur.CustomOrigColor = strings.TrimSpace(v)
		}
		if v, ok := a["custom_orig_outline"].(string); ok {
			cur.CustomOrigOutline = strings.TrimSpace(v)
		}
		if v, ok := a["custom_trans_color"].(string); ok {
			cur.CustomTransColor = strings.TrimSpace(v)
		}
		if v, ok := a["custom_trans_outline"].(string); ok {
			cur.CustomTransOutline = strings.TrimSpace(v)
		}

		clamped := cur.Clamped()
		p.AITranslate = &clamped
		if err := save(c, p); err != nil {
			return nil, err
		}
		return aiSettingsFrom(clamped), nil
	})

	bus.Register("prefs.testAiTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		saved := config.Current().PrefsOf().AITranslateOf()
		cfg := translate.Config{
			Provider:      saved.Provider,
			BaseURL:       saved.BaseURL,
			APIKey:        saved.APIKey,
			Model:         saved.Model,
			TargetLang:    saved.TargetLang,
			StylePreset:   saved.StylePreset,
			LayoutOrder:   saved.LayoutOrder,
			ForceStyle:    saved.ForceStyle,
			BilingualMode: saved.BilingualMode,
			Concurrency:   saved.Concurrency,
			Glossary:      saved.Glossary,
		}
		// 允许设置页在未保存前用当前输入框的值直接测试连接
		if v, ok := a["provider"].(string); ok && strings.TrimSpace(v) != "" {
			cfg.Provider = strings.TrimSpace(v)
		}
		if v, ok := a["base_url"].(string); ok && strings.TrimSpace(v) != "" {
			cfg.BaseURL = strings.TrimSpace(v)
		}
		if v, ok := a["api_key"].(string); ok {
			cfg.APIKey = strings.TrimSpace(v)
		}
		if v, ok := a["model"].(string); ok && strings.TrimSpace(v) != "" {
			cfg.Model = strings.TrimSpace(v)
		}

		res, err := translate.NewClient().TestConnection(ctx, cfg)
		if err != nil {
			return nil, bus.NewErr(bus.EUpstream, "%v", err)
		}
		return res, nil
	})
}
