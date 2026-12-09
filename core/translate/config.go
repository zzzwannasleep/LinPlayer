package translate

import (
	"fmt"
	"strings"
)

// 服务商预设 ID。
const (
	ProviderDeepSeek    = "deepseek"
	ProviderOpenAI      = "openai"
	ProviderSiliconFlow = "siliconflow"
	ProviderOllama      = "ollama"
	ProviderCustom      = "custom"
)

// 排布方案 ID（统一“下大上小”托底规范）。
const (
	LayoutTransTop    = "trans_top"    // 排布 A（默认）：译文在上 48px · 原文在下 72px（贴底托底）
	LayoutTransBottom = "trans_bottom" // 排布 B：译文在下 72px（贴底托底）· 原文在上 48px
)

// 双语模式。
const (
	ModeBilingual  = "bilingual"   // 双语对照（默认）
	ModeTargetOnly = "target_only" // 仅显示译文（76px 底部单行）
)

// ProviderPreset 服务商预设元信息。
type ProviderPreset struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	DefaultBaseURL string `json:"default_base_url"`
	DefaultModel   string `json:"default_model"`
	RequiresAPIKey bool   `json:"requires_api_key"`
}

// ProviderPresets 内置服务商预设表（OpenAI-Compatible）。
var ProviderPresets = []ProviderPreset{
	{
		ID:             ProviderDeepSeek,
		Name:           "DeepSeek 官方",
		DefaultBaseURL: "https://api.deepseek.com",
		DefaultModel:   "deepseek-chat",
		RequiresAPIKey: true,
	},
	{
		ID:             ProviderOpenAI,
		Name:           "OpenAI",
		DefaultBaseURL: "https://api.openai.com/v1",
		DefaultModel:   "gpt-4o-mini",
		RequiresAPIKey: true,
	},
	{
		ID:             ProviderSiliconFlow,
		Name:           "硅基流动 (SiliconFlow)",
		DefaultBaseURL: "https://api.siliconflow.cn/v1",
		DefaultModel:   "Qwen/Qwen2.5-7B-Instruct",
		RequiresAPIKey: true,
	},
	{
		ID:             ProviderOllama,
		Name:           "Ollama（本地免 Key）",
		DefaultBaseURL: "http://127.0.0.1:11434/v1",
		DefaultModel:   "qwen2.5:7b",
		RequiresAPIKey: false,
	},
	{
		ID:             ProviderCustom,
		Name:           "自定义 OpenAI 兼容",
		DefaultBaseURL: "",
		DefaultModel:   "",
		RequiresAPIKey: true,
	},
}

// LookupProvider 查找预设信息；未知时按 custom 处理。
func LookupProvider(id string) ProviderPreset {
	key := strings.ToLower(strings.TrimSpace(id))
	for _, p := range ProviderPresets {
		if p.ID == key {
			return p
		}
	}
	return ProviderPresets[len(ProviderPresets)-1]
}

// Config AI 字幕翻译运行时配置。
type Config struct {
	Provider      string `json:"provider"`       // deepseek | openai | siliconflow | ollama | custom
	BaseURL       string `json:"base_url"`       // OpenAI-Compatible 接口基址
	APIKey        string `json:"api_key"`        // 鉴权密钥（Ollama 可为空）
	Model         string `json:"model"`          // 模型名
	TargetLang    string `json:"target_lang"`    // zh-CN | zh-TW | en | ja | ko
	StylePreset   int    `json:"style_preset"`   // 1..5
	LayoutOrder   string `json:"layout_order"`   // trans_bottom | trans_top
	ForceStyle    bool   `json:"force_style"`    // 强制覆盖已有 ASS 特效样式
	BilingualMode string `json:"bilingual_mode"` // bilingual | target_only
	Concurrency   int    `json:"concurrency"`    // 1..6，默认 3
	Glossary      string `json:"glossary"`       // 术语表（每行「原文=译文」或「原文:译文」）
}

// DefaultConfig 返回默认配置（默认 DeepSeek + 样式 1 欧美剧经典双语 + 译文在上原文在下）。
func DefaultConfig() Config {
	return Config{
		Provider:      ProviderDeepSeek,
		BaseURL:       "https://api.deepseek.com",
		Model:         "deepseek-chat",
		TargetLang:    "zh-CN",
		StylePreset:   1,
		LayoutOrder:   LayoutTransTop,
		ForceStyle:    false,
		BilingualMode: ModeBilingual,
		Concurrency:   3,
	}
}

// Normalized 返回字段规范化并钳制在合法区间内的副本。
func (c Config) Normalized() Config {
	out := c
	out.Provider = strings.ToLower(strings.TrimSpace(out.Provider))
	switch out.Provider {
	case ProviderDeepSeek, ProviderOpenAI, ProviderSiliconFlow, ProviderOllama, ProviderCustom:
	default:
		out.Provider = ProviderDeepSeek
	}
	preset := LookupProvider(out.Provider)

	out.BaseURL = strings.TrimRight(strings.TrimSpace(out.BaseURL), "/")
	if out.BaseURL == "" {
		out.BaseURL = preset.DefaultBaseURL
	}
	out.APIKey = strings.TrimSpace(out.APIKey)
	out.Model = strings.TrimSpace(out.Model)
	if out.Model == "" {
		out.Model = preset.DefaultModel
	}
	out.TargetLang = normalizeTargetLang(out.TargetLang)
	if out.StylePreset < 1 || out.StylePreset > 5 {
		out.StylePreset = 1
	}
	if out.LayoutOrder != LayoutTransBottom {
		out.LayoutOrder = LayoutTransTop
	}
	if out.BilingualMode != ModeTargetOnly {
		out.BilingualMode = ModeBilingual
	}
	if out.Concurrency < 1 {
		out.Concurrency = 3
	}
	if out.Concurrency > 6 {
		out.Concurrency = 6
	}
	out.Glossary = strings.TrimSpace(out.Glossary)
	return out
}

// Validate 校验发起远程翻译/连通性测试前所需的必填项。
func (c Config) Validate() error {
	n := c.Normalized()
	if n.BaseURL == "" {
		return fmt.Errorf("未配置 API Base URL")
	}
	if !strings.HasPrefix(n.BaseURL, "http://") && !strings.HasPrefix(n.BaseURL, "https://") {
		return fmt.Errorf("API Base URL 必须以 http:// 或 https:// 开头")
	}
	if n.Model == "" {
		return fmt.Errorf("未配置翻译模型名称")
	}
	preset := LookupProvider(n.Provider)
	if preset.RequiresAPIKey && n.APIKey == "" && !isLocalEndpoint(n.BaseURL) {
		return fmt.Errorf("请先在设置中填写 API Key")
	}
	return nil
}

// ChatCompletionsURL 将用户填写的 BaseURL 归一为 /chat/completions 端点。
// 兼容：
//   - https://api.deepseek.com            -> https://api.deepseek.com/chat/completions
//   - https://api.deepseek.com/v1         -> https://api.deepseek.com/v1/chat/completions
//   - https://api.openai.com/v1           -> https://api.openai.com/v1/chat/completions
//   - https://example.com/v1/chat/completions -> 原样保留
func (c Config) ChatCompletionsURL() string {
	base := strings.TrimRight(strings.TrimSpace(c.BaseURL), "/")
	if base == "" {
		base = LookupProvider(c.Provider).DefaultBaseURL
	}
	lower := strings.ToLower(base)
	if strings.HasSuffix(lower, "/chat/completions") {
		return base
	}
	// DeepSeek 根域原生支持 /chat/completions 与 /v1/chat/completions；
	// 其它自定义域若不含版本路径段且未以 /v1 结尾，也统一补 /v1/chat/completions。
	if strings.HasSuffix(lower, "/v1") || strings.Contains(lower, "/v1/") ||
		strings.Contains(lower, "api.deepseek.com") {
		return base + "/chat/completions"
	}
	return base + "/v1/chat/completions"
}

// MaskAPIKey 脱敏显示 API Key，绝不在日志或错误消息里暴露明文。
func MaskAPIKey(k string) string {
	k = strings.TrimSpace(k)
	if k == "" {
		return ""
	}
	if len(k) <= 8 {
		return "****"
	}
	return k[:4] + "****" + k[len(k)-4:]
}

func isLocalEndpoint(u string) bool {
	l := strings.ToLower(u)
	return strings.Contains(l, "://127.0.0.1") ||
		strings.Contains(l, "://localhost") ||
		strings.Contains(l, "://[::1]")
}

func normalizeTargetLang(lang string) string {
	switch strings.ToLower(strings.TrimSpace(lang)) {
	case "", "zh", "zh-cn", "zh_cn", "chs", "zh-hans", "sc", "简体中文":
		return "zh-CN"
	case "zh-tw", "zh_tw", "zh-hk", "cht", "zh-hant", "tc", "繁体中文":
		return "zh-TW"
	case "en", "en-us", "en-gb", "eng", "english":
		return "en"
	case "ja", "jp", "jpn", "japanese":
		return "ja"
	case "ko", "kr", "kor", "korean":
		return "ko"
	default:
		return strings.TrimSpace(lang)
	}
}

// TargetLangLabel 返回给模型 Prompt 用的目标语言自然名称。
func TargetLangLabel(lang string) string {
	switch normalizeTargetLang(lang) {
	case "zh-CN":
		return "简体中文"
	case "zh-TW":
		return "繁体中文"
	case "en":
		return "English"
	case "ja":
		return "日本語"
	case "ko":
		return "한국어"
	default:
		return lang
	}
}
