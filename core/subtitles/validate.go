package subtitles

import (
	"bytes"
	"encoding/binary"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf16"
	"unicode/utf8"
)

// reSubtitleCue 校验 SRT / VTT 时间轴或 ASS / SSA Dialogue 行（移植自 PR #71）。
var reSubtitleCue = regexp.MustCompile(
	`(?im)^[ \t]*(?:` +
		`(?:[0-9]+:)?[0-5]?[0-9]:[0-5]?[0-9][.,][0-9]{1,3}[ \t]*-->[ \t]*` +
		`(?:[0-9]+:)?[0-5]?[0-9]:[0-5]?[0-9][.,][0-9]{1,3}(?:[ \t\r]|$)` +
		`|Dialogue:[ \t]*[^,\r\n]*,(?:[ \t]*[0-9]+:[0-5]?[0-9]:[0-5]?[0-9]\.[0-9]{1,3}[ \t]*,){2})`,
)

// HasValidCues 校验字节流是否包含合法的 SRT / VTT / ASS / SSA 字幕时间轴。
// 仅在校验时解码 UTF-16LE/BE（带 BOM），原始字节原样保留用于落盘与 SHA256 去重。
// 拒绝 HTML 错误页、纯注释或无有效时间轴的文件。
func HasValidCues(data []byte) bool {
	if len(data) == 0 {
		return false
	}
	text := decodeForValidation(data)
	text = strings.TrimPrefix(text, "\uFEFF")
	return reSubtitleCue.MatchString(text)
}

func decodeForValidation(data []byte) string {
	if len(data) >= 2 && data[0] == 0xFF && data[1] == 0xFE {
		return decodeUTF16(data[2:], binary.LittleEndian)
	}
	if len(data) >= 2 && data[0] == 0xFE && data[1] == 0xFF {
		return decodeUTF16(data[2:], binary.BigEndian)
	}
	if utf8.Valid(data) {
		return string(data)
	}
	// 非 UTF-8（例如 GBK/Big5/Shift-JIS 字幕）：ASCII 部分（时间戳、-->、Dialogue:）仍然保持原字节。
	return string(bytes.ToValidUTF8(data, []byte("\uFFFD")))
}

func decodeUTF16(b []byte, order binary.ByteOrder) string {
	n := len(b) / 2
	units := make([]uint16, n)
	for i := 0; i < n; i++ {
		units[i] = order.Uint16(b[i*2 : i*2+2])
	}
	runes := utf16.Decode(units)
	return string(runes)
}

// IsSubtitleExt 判断扩展名是否为支持的纯文本字幕格式。
func IsSubtitleExt(ext string) bool {
	switch strings.ToLower(strings.TrimPrefix(strings.TrimSpace(ext), ".")) {
	case "srt", "ass", "ssa", "vtt":
		return true
	default:
		return false
	}
}

// IsArchiveExt 判断扩展名是否为支持的压缩包格式。
func IsArchiveExt(ext string) bool {
	switch strings.ToLower(strings.TrimPrefix(strings.TrimSpace(ext), ".")) {
	case "zip", "rar", "7z":
		return true
	default:
		return false
	}
}

// DetectSubtitleExt 结合文件名与内容特征推断字幕扩展名。
func DetectSubtitleExt(name string, data []byte) string {
	ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(strings.TrimSpace(name)), "."))
	if IsSubtitleExt(ext) {
		return ext
	}
	text := strings.TrimSpace(strings.TrimPrefix(decodeForValidation(data), "\uFEFF"))
	upper := strings.ToUpper(text)
	switch {
	case strings.HasPrefix(upper, "WEBVTT"):
		return "vtt"
	case strings.Contains(upper, "[SCRIPT INFO]") || strings.Contains(upper, "DIALOGUE:"):
		return "ass"
	default:
		return "srt"
	}
}
