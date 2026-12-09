package translate

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"linplayer/core/httpx"
)

// Client OpenAI-Compatible 翻译客户端。
type Client struct {
	HTTP *http.Client
}

// NewClient 创建使用项目统一代理与超时策略的翻译客户端。
func NewClient() *Client {
	return &Client{}
}

func (c *Client) httpClient() *http.Client {
	if c != nil && c.HTTP != nil {
		return c.HTTP
	}
	return httpx.Client()
}

// TestResult 连通性测试结果。
type TestResult struct {
	OK        bool   `json:"ok"`
	Model     string `json:"model"`
	Endpoint  string `json:"endpoint"`
	LatencyMS int64  `json:"latency_ms"`
	Reply     string `json:"reply"`
}

// BatchItem 待翻译的单条输入。
type BatchItem struct {
	ID   int    `json:"id"`
	Text string `json:"t"`
}

// ContextLine 滑窗上下文（只作参考，不要求输出翻译）。
type ContextLine struct {
	Orig  string `json:"o"`
	Trans string `json:"t,omitempty"`
}

// BatchRequest 一批翻译请求。
type BatchRequest struct {
	MediaTitle string
	TargetLang string
	Glossary   string
	Context    []ContextLine
	Items      []BatchItem
}

type chatMessage struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

type chatRequest struct {
	Model       string        `json:"model"`
	Messages    []chatMessage `json:"messages"`
	Temperature float64       `json:"temperature"`
	MaxTokens   int           `json:"max_tokens,omitempty"`
}

type chatResponse struct {
	Model   string `json:"model"`
	Choices []struct {
		Message struct {
			Content string `json:"content"`
		} `json:"message"`
		FinishReason string `json:"finish_reason"`
	} `json:"choices"`
	Error *struct {
		Message string `json:"message"`
		Type    string `json:"type"`
		Code    any    `json:"code"`
	} `json:"error,omitempty"`
}

// TestConnection 发起最小化真实调用，验证 BaseURL / APIKey / Model 连通性。
func (c *Client) TestConnection(ctx context.Context, cfg Config) (*TestResult, error) {
	n := cfg.Normalized()
	if err := n.Validate(); err != nil {
		return nil, err
	}
	t0 := time.Now()
	reqBody := chatRequest{
		Model: n.Model,
		Messages: []chatMessage{
			{Role: "system", Content: "You are a subtitle translator. Reply with only the Chinese translation."},
			{Role: "user", Content: "Hello, world."},
		},
		Temperature: 0,
		MaxTokens:   24,
	}
	resp, err := c.doChat(ctx, n, reqBody)
	if err != nil {
		return nil, err
	}
	reply := ""
	if len(resp.Choices) > 0 {
		reply = strings.TrimSpace(resp.Choices[0].Message.Content)
	}
	usedModel := resp.Model
	if usedModel == "" {
		usedModel = n.Model
	}
	return &TestResult{
		OK:        true,
		Model:     usedModel,
		Endpoint:  n.ChatCompletionsURL(),
		LatencyMS: time.Since(t0).Milliseconds(),
		Reply:     reply,
	}, nil
}

// TranslateBatch 翻译一批字幕条目；若返回 JSON 缺项/错位且条数 > 1，自动二分拆批重试，确保逐句对齐。
func (c *Client) TranslateBatch(ctx context.Context, cfg Config, req BatchRequest) (map[int]string, error) {
	if len(req.Items) == 0 {
		return map[int]string{}, nil
	}
	n := cfg.Normalized()
	if err := n.Validate(); err != nil {
		return nil, err
	}
	return c.translateWithSplit(ctx, n, req)
}

func (c *Client) translateWithSplit(ctx context.Context, cfg Config, req BatchRequest) (map[int]string, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	got, err := c.callBatchOnce(ctx, cfg, req)
	if err == nil {
		return got, nil
	}
	// 上下文已取消、认证失败（401/403）或模型不存在（404）直接向上报，不盲目拆批
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return nil, err
	}
	var httpErr *apiStatusError
	if errors.As(err, &httpErr) && (httpErr.Status == 400 || httpErr.Status == 401 || httpErr.Status == 403 || httpErr.Status == 404) {
		return nil, err
	}
	// JSON 解析/行数不对齐时，二分拆批重试
	if len(req.Items) > 1 {
		mid := len(req.Items) / 2
		leftReq := req
		leftReq.Items = req.Items[:mid]
		left, errL := c.translateWithSplit(ctx, cfg, leftReq)
		if errL != nil {
			return nil, errL
		}
		// 把前半段刚译好的末几句顺延给后半段作为滑窗上下文
		rightReq := req
		rightReq.Items = req.Items[mid:]
		rightReq.Context = appendContext(req.Context, leftReq.Items, left, 4)
		right, errR := c.translateWithSplit(ctx, cfg, rightReq)
		if errR != nil {
			return nil, errR
		}
		for k, v := range right {
			left[k] = v
		}
		return left, nil
	}
	return nil, err
}

func appendContext(base []ContextLine, items []BatchItem, trans map[int]string, keep int) []ContextLine {
	out := append([]ContextLine{}, base...)
	for _, it := range items {
		out = append(out, ContextLine{Orig: it.Text, Trans: trans[it.ID]})
	}
	if len(out) > keep {
		out = out[len(out)-keep:]
	}
	return out
}

func (c *Client) callBatchOnce(ctx context.Context, cfg Config, req BatchRequest) (map[int]string, error) {
	sysPrompt := buildSystemPrompt(req)
	userPayload := buildUserPayload(req)

	chatReq := chatRequest{
		Model: cfg.Model,
		Messages: []chatMessage{
			{Role: "system", Content: sysPrompt},
			{Role: "user", Content: userPayload},
		},
		Temperature: 0.2,
	}
	resp, err := c.doChat(ctx, cfg, chatReq)
	if err != nil {
		return nil, err
	}
	if len(resp.Choices) == 0 {
		return nil, fmt.Errorf("模型未返回任何翻译内容")
	}
	raw := strings.TrimSpace(resp.Choices[0].Message.Content)
	parsed, err := parseBatchReply(raw, req.Items)
	if err != nil {
		return nil, err
	}
	return parsed, nil
}

func buildSystemPrompt(req BatchRequest) string {
	langLabel := TargetLangLabel(req.TargetLang)
	var b strings.Builder
	b.WriteString("你是专业影视字幕翻译专家。请将输入的字幕条目精准、自然、口语化地翻译为")
	b.WriteString(langLabel)
	b.WriteString("。\n要求：\n")
	b.WriteString("1. 严格保持每条字幕的 id 一一对应，禁止合并、拆分、漏翻或增加条目；\n")
	b.WriteString("2. 每条译文必须合并为单行简洁口语，禁止在译文中输出换行符 \\n；人名地名保持前后一致；\n")
	b.WriteString("3. 如果输入中包含 context 字段，它仅用于衔接语境，不要在结果中输出 context；\n")
	b.WriteString(`4. 仅输出合法 JSON 数组，格式为 [{"id":1,"t":"译文"},...]，禁止输出任何解释或 Markdown 之外的多余文字。`)
	if strings.TrimSpace(req.MediaTitle) != "" {
		b.WriteString("\n当前影片信息：")
		b.WriteString(strings.TrimSpace(req.MediaTitle))
	}
	if strings.TrimSpace(req.Glossary) != "" {
		b.WriteString("\n专有名词术语表（请严格遵守）：\n")
		b.WriteString(strings.TrimSpace(req.Glossary))
	}
	return b.String()
}

func buildUserPayload(req BatchRequest) string {
	payload := map[string]any{
		"items": req.Items,
	}
	if len(req.Context) > 0 {
		payload["context"] = req.Context
	}
	b, _ := json.Marshal(payload)
	return string(b)
}

type apiStatusError struct {
	Status int
	Msg    string
}

func (e *apiStatusError) Error() string {
	return fmt.Sprintf("翻译 API 返回 HTTP %d: %s", e.Status, e.Msg)
}

func (c *Client) doChat(ctx context.Context, cfg Config, body chatRequest) (*chatResponse, error) {
	endpoint := cfg.ChatCompletionsURL()
	rawBody, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}

	const maxAttempts = 4
	var lastErr error
	for attempt := 0; attempt < maxAttempts; attempt++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
		if err != nil {
			return nil, fmt.Errorf("构造请求失败: %w", err)
		}
		httpReq.Header.Set("Content-Type", "application/json")
		httpReq.Header.Set("Accept", "application/json")
		if cfg.APIKey != "" {
			httpReq.Header.Set("Authorization", "Bearer "+cfg.APIKey)
		}

		resp, err := c.httpClient().Do(httpReq)
		if err != nil {
			lastErr = sanitizeErr(err, cfg.APIKey)
			if attempt+1 < maxAttempts && !errors.Is(err, context.Canceled) {
				if !sleepCtx(ctx, backoffDuration(attempt)) {
					return nil, ctx.Err()
				}
				continue
			}
			return nil, lastErr
		}

		respBytes, readErr := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		resp.Body.Close()
		if readErr != nil {
			lastErr = fmt.Errorf("读取翻译响应失败: %w", readErr)
			if attempt+1 < maxAttempts {
				if !sleepCtx(ctx, backoffDuration(attempt)) {
					return nil, ctx.Err()
				}
				continue
			}
			return nil, lastErr
		}

		if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500 {
			msg := extractAPIError(respBytes)
			lastErr = &apiStatusError{Status: resp.StatusCode, Msg: msg}
			if attempt+1 < maxAttempts {
				wait := httpx.ParseRetryAfter(resp.Header.Get("Retry-After"), backoffDuration(attempt))
				if wait > 20*time.Second {
					wait = 20 * time.Second
				}
				if !sleepCtx(ctx, wait) {
					return nil, ctx.Err()
				}
				continue
			}
			return nil, lastErr
		}

		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			return nil, &apiStatusError{Status: resp.StatusCode, Msg: extractAPIError(respBytes)}
		}

		var out chatResponse
		if err := json.Unmarshal(respBytes, &out); err != nil {
			return nil, fmt.Errorf("解析翻译 API 响应失败: %w", err)
		}
		if out.Error != nil && out.Error.Message != "" {
			return nil, fmt.Errorf("翻译 API 错误: %s", out.Error.Message)
		}
		return &out, nil
	}
	return nil, lastErr
}

func backoffDuration(attempt int) time.Duration {
	d := time.Second << attempt
	if d > 8*time.Second {
		d = 8 * time.Second
	}
	return d
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func extractAPIError(b []byte) string {
	var e struct {
		Error struct {
			Message string `json:"message"`
		} `json:"error"`
		Message string `json:"message"`
	}
	if json.Unmarshal(b, &e) == nil {
		if strings.TrimSpace(e.Error.Message) != "" {
			return strings.TrimSpace(e.Error.Message)
		}
		if strings.TrimSpace(e.Message) != "" {
			return strings.TrimSpace(e.Message)
		}
	}
	s := strings.TrimSpace(string(b))
	if len(s) > 200 {
		s = s[:200] + "..."
	}
	return s
}

func sanitizeErr(err error, apiKey string) error {
	if err == nil {
		return nil
	}
	msg := err.Error()
	if apiKey != "" {
		msg = strings.ReplaceAll(msg, apiKey, MaskAPIKey(apiKey))
	}
	return errors.New(msg)
}

var reJSONCodeFence = regexp.MustCompile("(?s)```(?:json)?\\s*(.*?)\\s*```")

// parseBatchReply 解析模型返回的 JSON，校验所有请求 ID 完整对齐。
func parseBatchReply(raw string, expected []BatchItem) (map[int]string, error) {
	text := strings.TrimSpace(raw)
	if m := reJSONCodeFence.FindStringSubmatch(text); len(m) == 2 {
		text = strings.TrimSpace(m[1])
	}

	// 尝试提取 JSON 数组主体
	candidate := extractJSONSegment(text)
	var rows []struct {
		ID   any    `json:"id"`
		T    string `json:"t"`
		Text string `json:"text"`
	}
	if err := json.Unmarshal([]byte(candidate), &rows); err != nil {
		// 兼容对象包装：{"items": [...]} 或 {"translations": [...]}
		var wrapper struct {
			Items        []struct{ ID any; T, Text string } `json:"items"`
			Translations []struct{ ID any; T, Text string } `json:"translations"`
		}
		if err2 := json.Unmarshal([]byte(candidate), &wrapper); err2 == nil {
			src := wrapper.Items
			if len(src) == 0 {
				src = wrapper.Translations
			}
			for _, it := range src {
				rows = append(rows, struct {
					ID   any    `json:"id"`
					T    string `json:"t"`
					Text string `json:"text"`
				}{ID: it.ID, T: it.T, Text: it.Text})
			}
		} else if len(expected) == 1 && text != "" && !strings.HasPrefix(text, "{") && !strings.HasPrefix(text, "[") {
			// 单条兜底：模型直接吐了纯文本译文
			return map[int]string{expected[0].ID: strings.Trim(text, `"'`)}, nil
		} else {
			return nil, fmt.Errorf("模型未返回合法 JSON 译文数组: %w", err)
		}
	}

	got := make(map[int]string, len(rows))
	for _, r := range rows {
		id, ok := parseAnyInt(r.ID)
		if !ok {
			continue
		}
		val := strings.TrimSpace(r.T)
		if val == "" {
			val = strings.TrimSpace(r.Text)
		}
		if val != "" {
			got[id] = val
		}
	}

	// 严格核对期望的每条 ID 是否全部齐备
	missing := 0
	for _, it := range expected {
		if strings.TrimSpace(got[it.ID]) == "" {
			missing++
		}
	}
	if missing > 0 {
		return nil, fmt.Errorf("译文条数不对齐：缺少 %d / %d 条", missing, len(expected))
	}
	out := make(map[int]string, len(expected))
	for _, it := range expected {
		out[it.ID] = got[it.ID]
	}
	return out, nil
}

func extractJSONSegment(s string) string {
	arrStart := strings.IndexByte(s, '[')
	arrEnd := strings.LastIndexByte(s, ']')
	objStart := strings.IndexByte(s, '{')
	objEnd := strings.LastIndexByte(s, '}')

	// 优先选择最外层的有效 JSON 片段
	if arrStart >= 0 && arrEnd > arrStart {
		if objStart < 0 || arrStart < objStart {
			return s[arrStart : arrEnd+1]
		}
	}
	if objStart >= 0 && objEnd > objStart {
		return s[objStart : objEnd+1]
	}
	return s
}

func parseAnyInt(v any) (int, bool) {
	switch x := v.(type) {
	case float64:
		return int(x), true
	case int:
		return x, true
	case string:
		n, err := strconv.Atoi(strings.TrimSpace(x))
		return n, err == nil
	default:
		return 0, false
	}
}
