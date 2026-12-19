package config

//
// 设备间「扫码搬配置」。
// 复用 Richasy/Rodel 的 CommonConfig 容器:每个账号 snake_case JSON 各自
// AES-256-CBC/PKCS7 加密成 base64,装进 `{from,version,export_time,configs[],_key}`;
// 容器带 `_key` → 任意实现本格式的客户端免密可解。再 gzip + base64url 塞进
// 二维码,前缀 `LPSYNC1:` —— **全程离线,断网也能扫**。
//
// ★ 安全口径是**混淆级**:密钥随载荷分发,挡的是随手读明文凭据,
// 不防「提取密钥后解密」—— 那是离线免密的固有取舍,别当成加密。

import (
	"bytes"
	"compress/gzip"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"strings"
)

const (
	transferPrefix  = "LPSYNC1:"
	transferClient  = "LinPlayer"
	transferVersion = "1.0"

	// 安全上限（防超大输入 / gzip bomb）。
	maxTransferRawBase64Bytes    = 4 << 20  // 4 MiB
	maxTransferUncompressedBytes = 8 << 20  // 8 MiB
	MaxBackupFileBytes           = 16 << 20 // 16 MiB
)

// builtinKey LinPlayer 内置默认密钥(32B)。
//
// ★★ 必须与现役客户端 / 跨端协议测试矢量 **逐字节一致** —— 差一个字节,老设备导出的码
// 新设备就扫不出来,而报的是「载荷 JSON 非法」这种指不到根因的话。
var builtinKey = [32]byte{
	0x4c, 0x69, 0x6e, 0x50, 0x6c, 0x61, 0x79, 0x65, // "LinPlaye"
	0x72, 0x2d, 0x63, 0x6f, 0x6d, 0x6d, 0x6f, 0x6e, // "r-common"
	0x2d, 0x63, 0x6f, 0x6e, 0x66, 0x69, 0x67, 0x2d, // "-config-"
	0x6b, 0x65, 0x79, 0x2d, 0x76, 0x31, 0x21, 0x00, // "key-v1!\0"
}

// pkcs7Pad / pkcs7Unpad —— IV 取密钥前 16 字节(Richasy 的约定)。
func pkcs7Pad(b []byte) []byte {
	n := aes.BlockSize - len(b)%aes.BlockSize
	return append(b, bytes.Repeat([]byte{byte(n)}, n)...)
}

func pkcs7Unpad(b []byte) ([]byte, bool) {
	if len(b) == 0 || len(b)%aes.BlockSize != 0 {
		return nil, false
	}
	n := int(b[len(b)-1])
	if n == 0 || n > aes.BlockSize || n > len(b) {
		return nil, false
	}
	// ★ **每一个**填充字节都要校验:只看最后一个的话,随便一段乱码有 1/16
	//   的概率被当成合法明文,解出来的是垃圾账号。
	for _, c := range b[len(b)-n:] {
		if int(c) != n {
			return nil, false
		}
	}
	return b[:len(b)-n], true
}

func encryptConfig(plain string, key [32]byte) string {
	blk, err := aes.NewCipher(key[:])
	if err != nil {
		return ""
	}
	src := pkcs7Pad([]byte(plain))
	dst := make([]byte, len(src))
	cipher.NewCBCEncrypter(blk, key[:16]).CryptBlocks(dst, src)
	return base64.StdEncoding.EncodeToString(dst)
}

func decryptConfig(s string, key [32]byte) (string, bool) {
	ct, err := base64.StdEncoding.DecodeString(strings.TrimSpace(s))
	if err != nil || len(ct) == 0 || len(ct)%aes.BlockSize != 0 {
		return "", false
	}
	blk, err := aes.NewCipher(key[:])
	if err != nil {
		return "", false
	}
	pt := make([]byte, len(ct))
	cipher.NewCBCDecrypter(blk, key[:16]).CryptBlocks(pt, ct)
	out, ok := pkcs7Unpad(pt)
	return string(out), ok
}

// accountToCommon Account → CommonServiceConfig(snake_case)。
//
// ★ CommonConfig 是**跨客户端**交换格式,所以通用字段(type/url/access_token…)
// 保持原样;LinPlayer 独有的服务器设置挂在 `linplayer` 子对象里 ——
// 别的客户端读到未知键会忽略,而我们扫码搬家时不丢用户攒的线路、备注与扩展键。
func accountToCommon(a Account) map[string]any {
	lp := map[string]any{
		"name":               a.Name,
		"remark":             a.Remark,
		"icon_url":           a.IconURL,
		"password":           a.Password,
		"lines":              a.Lines,
		"active_line":        a.ActiveLine,
		"allow_insecure_tls": a.AllowInsecureTLS,
		// ★ 源类型和源配置在 rest 里(网盘 / 局域网账号靠它们才是完整的)。
		//   不带的话扫码搬过去的网盘账号会变成一个连不上的空壳。
		"source_kind": a.SourceKind(),
		"source":      a.RestValue("source"),
	}
	// 透传 rest 中其它扩展键（如 uhd_mode），避免导出/搬迁后丢状态。
	for k, v := range a.rest {
		if k == "source_kind" || k == "source" {
			continue
		}
		if _, exists := lp[k]; !exists {
			lp[k] = v
		}
	}
	return map[string]any{
		"type":         "emby",
		"id":           a.Server, // 以 server 为身份(Upsert 按 server 去重)
		"name":         a.UserName,
		"url":          a.Server,
		"username":     a.UserName,
		"user_id":      a.UserID,
		"access_token": a.Token,
		"linplayer":    lp,
	}
}

var commonLinPlayerTypedKeys = map[string]bool{
	"name":               true,
	"remark":             true,
	"icon_url":           true,
	"password":           true,
	"lines":              true,
	"active_line":        true,
	"allow_insecure_tls": true,
	"source_kind":        true,
	"source":             true,
}

func commonToAccount(j map[string]any) (Account, bool) {
	url, _ := j["url"].(string)
	server := strings.TrimRight(strings.TrimSpace(url), "/")
	if server == "" {
		return Account{}, false
	}
	// ★ 别家客户端导出的配置没有 `linplayer` 段,整段缺失时全部走默认值。
	ext, _ := j["linplayer"].(map[string]any)
	s := func(m map[string]any, k string) string { v, _ := m[k].(string); return v }
	sp := func(m map[string]any, k string) *string {
		if v, ok := m[k].(string); ok && v != "" {
			return &v
		}
		return nil
	}
	a := Account{
		Server:   server,
		Token:    s(j, "access_token"),
		UserID:   s(j, "user_id"),
		UserName: s(j, "username"),
	}
	if a.UserName == "" {
		a.UserName = s(j, "name")
	}
	if ext == nil {
		return a, true
	}
	a.Name, a.Remark, a.IconURL, a.Password = s(ext, "name"), sp(ext, "remark"), sp(ext, "icon_url"), sp(ext, "password")
	if v, ok := ext["active_line"].(float64); ok {
		a.ActiveLine = int(v)
	}
	a.AllowInsecureTLS, _ = ext["allow_insecure_tls"].(bool)
	if raw, err := json.Marshal(ext["lines"]); err == nil {
		_ = json.Unmarshal(raw, &a.Lines)
	}
	if k := s(ext, "source_kind"); k != "" && k != "emby" {
		a.SetRestValue("source_kind", k)
	}
	if v, ok := ext["source"]; ok && v != nil {
		a.SetRestValue("source", v)
	}
	// 透传 linplayer 扩展段中的其余键（如 uhd_mode）。
	for k, v := range ext {
		if commonLinPlayerTypedKeys[k] || v == nil {
			continue
		}
		a.SetRestValue(k, v)
	}
	return a, true
}

// buildContainer 装出 CommonConfig 容器。**二维码和备份文件共用它** ——
// 各拼一份的话两条路迟早在字段上分叉,而分叉的表现是「PC 导出的文件手机读不了」。
func buildContainer(accounts []Account, exportTimeUnix int64) map[string]any {
	/* ☠ 元素类型是 `any` 不是 `string`。容器会被**原地**交给
	   accountsFromContainer(备份文件那条路),而它按 JSON 解出来的形状
	   取 `[]any` —— 给 `[]string` 的话类型断言失败、一个账号都解不出来,
	   而且**不报错**:导入回来「成功,0 个账号」。 */
	configs := make([]any, 0, len(accounts))
	for _, a := range accounts {
		b, err := json.Marshal(accountToCommon(a))
		if err != nil {
			continue
		}
		configs = append(configs, encryptConfig(string(b), builtinKey))
	}
	return map[string]any{
		"from": transferClient, "version": transferVersion,
		"export_time": exportTimeUnix, "configs": configs,
		"_key": base64.StdEncoding.EncodeToString(builtinKey[:]),
	}
}

// EncodeTransfer 把账号列表编码成可放进二维码的字符串。
func EncodeTransfer(accounts []Account, exportTimeUnix int64) string {
	raw, err := json.Marshal(buildContainer(accounts, exportTimeUnix))
	if err != nil {
		return ""
	}
	var buf bytes.Buffer
	gz := gzip.NewWriter(&buf)
	_, _ = gz.Write(raw)
	_ = gz.Close()
	return transferPrefix + base64.URLEncoding.EncodeToString(buf.Bytes())
}

// DecodeTransfer 解码扫到的字符串。非本 App 载荷 / 损坏 / 超限返回 error。
func DecodeTransfer(raw string) ([]Account, error) {
	accounts, _, err := DecodeTransferWithStats(raw)
	return accounts, err
}

// accountsFromContainer 从 CommonConfig 容器里解出账号。二维码和备份文件共用。
func accountsFromContainer(container map[string]any) []Account {
	accounts, _ := accountsFromContainerWithStats(container)
	return accounts
}

// accountsFromContainerWithStats 从 CommonConfig 容器里解出账号，并返回跳过的损坏条目数。
func accountsFromContainerWithStats(container map[string]any) ([]Account, int) {
	// 优先用容器里的 `_key`,否则回退内置密钥。
	key := builtinKey
	if ks, ok := container["_key"].(string); ok {
		if kb, err := base64.StdEncoding.DecodeString(ks); err == nil && len(kb) == 32 {
			copy(key[:], kb)
		}
	}
	arr, _ := container["configs"].([]any)
	out := []Account{}
	skipped := 0
	for _, c := range arr {
		cs, ok := c.(string)
		if !ok {
			skipped++
			continue
		}
		// ★ 解不开的**单条跳过**:一条坏了不该让整次导入失败 ——
		//   用户扫的那张码里可能混着别家客户端的条目。
		plain, ok := decryptConfig(cs, key)
		if !ok {
			skipped++
			continue
		}
		var j map[string]any
		if json.Unmarshal([]byte(plain), &j) != nil {
			skipped++
			continue
		}
		if a, ok := commonToAccount(j); ok {
			out = append(out, a)
		} else {
			skipped++
		}
	}
	return out, skipped
}

// MergeAccounts 按 CanonicalServer(server) 原位合并：
//   - 若同服已存在：保持原索引位置，仅用 incoming 中非空的新凭据更新；
//     Name / Remark / IconURL / AllowInsecureTLS / ActiveLine 本地已有则保留；
//     Lines 按归一化 URL 并集只增不删合并；rest（含 uhd_mode / source_kind / source）按键级合并。
//   - 若为新服务器：追加到末尾。
//
// ★★ **导入是合并不是覆盖**(UI_PC §7.15)。
func MergeAccounts(existing, incoming []Account) []Account {
	out := make([]Account, len(existing))
	indexByCanon := make(map[string]int, len(existing))
	for i, a := range existing {
		cloned := cloneAccount(a)
		out[i] = cloned
		if k := CanonicalServer(cloned.Server); k != "" {
			if _, exists := indexByCanon[k]; !exists {
				indexByCanon[k] = i
			}
		}
	}
	for _, inc := range incoming {
		k := CanonicalServer(inc.Server)
		if k == "" {
			continue
		}
		idx, exists := indexByCanon[k]
		if !exists {
			indexByCanon[k] = len(out)
			out = append(out, cloneAccount(inc))
			continue
		}
		out[idx] = mergeAccountInPlace(out[idx], inc)
	}
	return out
}

func mergeAccountInPlace(local, inc Account) Account {
	merged := cloneAccount(local)

	// 凭据字段：仅当导入项非空时更新，避免空/残缺备份冲掉本地有效登录态。
	if strings.TrimSpace(inc.Token) != "" {
		merged.Token = inc.Token
	}
	if strings.TrimSpace(inc.UserID) != "" {
		merged.UserID = inc.UserID
	}
	if strings.TrimSpace(inc.UserName) != "" {
		merged.UserName = inc.UserName
	}
	if inc.Password != nil && *inc.Password != "" {
		merged.Password = cloneStringPtr(inc.Password)
	}

	// 用户本地元数据：本地为空时才用导入项补齐。
	if strings.TrimSpace(merged.Name) == "" && strings.TrimSpace(inc.Name) != "" {
		merged.Name = inc.Name
	}
	if merged.Remark == nil && inc.Remark != nil {
		merged.Remark = cloneStringPtr(inc.Remark)
	}
	if merged.IconURL == nil && inc.IconURL != nil {
		merged.IconURL = cloneStringPtr(inc.IconURL)
	}
	// AllowInsecureTLS / ActiveLine 保持本地选择（不因旧备份缺字段或默认值回退）。

	// 线路：按归一化 URL 并集只增不删合并，并保留 active_line 指向的线路。
	if len(inc.Lines) > 0 {
		remotes := make([]RemoteLine, 0, len(inc.Lines))
		for _, l := range inc.Lines {
			remotes = append(remotes, RemoteLine{Name: l.Name, URL: l.URL})
		}
		// 若本地原本无线路，保留本地 ActiveLine 对应的 Server，并在追加导入线路时沿用 MergeLines 语义。
		if len(merged.Lines) == 0 {
			MergeLines(&merged, remotes)
			// 补齐导入线路自带的 id / remark，确保无损合并。
			incByNorm := make(map[string]ServerLine, len(inc.Lines))
			for _, l := range inc.Lines {
				if nu := NormLineURL(l.URL); nu != "" {
					incByNorm[nu] = l
				}
			}
			for i := range merged.Lines {
				if src, ok := incByNorm[NormLineURL(merged.Lines[i].URL)]; ok {
					if strings.TrimSpace(src.ID) != "" {
						merged.Lines[i].ID = src.ID
					}
					if src.Remark != nil {
						merged.Lines[i].Remark = cloneStringPtr(src.Remark)
					}
				}
			}
		} else {
			activeURL := NormLineURL(merged.DirectLineURL())
			for _, l := range inc.Lines {
				nu := NormLineURL(l.URL)
				if nu == "" || hasLine(merged.Lines, nu) {
					continue
				}
				copied := l
				copied.Remark = cloneStringPtr(l.Remark)
				merged.Lines = append(merged.Lines, copied)
			}
			for i, l := range merged.Lines {
				if NormLineURL(l.URL) == activeURL {
					merged.ActiveLine = i
					break
				}
			}
		}
	}

	// rest（含 uhd_mode / source_kind / source）：按键级合并，incoming 缺失的键绝不抹掉本地值。
	if len(inc.rest) > 0 {
		if merged.rest == nil {
			merged.rest = make(map[string]json.RawMessage, len(inc.rest))
		}
		for rk, rv := range inc.rest {
			if len(rv) == 0 || string(bytes.TrimSpace(rv)) == "null" {
				continue
			}
			merged.rest[rk] = cloneRaw(rv)
		}
	}
	return merged
}

// AnchorActiveByCanonical 在合并前后根据活跃账号的 CanonicalKey 重定位 Active 下标。
// 仅当合并前 hadActive == false 且合并后列表非空时才指向 0。
func AnchorActiveByCanonical(c *AppConfig, prevActiveCanon string, hadActive bool) {
	if len(c.AccountList) == 0 {
		c.Active = nil
		return
	}
	if !hadActive {
		zero := 0
		c.Active = &zero
		return
	}
	if prevActiveCanon != "" {
		for i := range c.AccountList {
			if c.AccountList[i].CanonicalKey() == prevActiveCanon {
				idx := i
				c.Active = &idx
				return
			}
		}
	}
	if c.Active != nil && *c.Active >= 0 && *c.Active < len(c.AccountList) {
		return
	}
	zero := 0
	c.Active = &zero
}

func anchorActiveByCanonical(c *AppConfig, prevActiveCanon string, hadActive bool) {
	AnchorActiveByCanonical(c, prevActiveCanon, hadActive)
}

// DecodeTransferWithStats 解码扫到的字符串，并额外返回被跳过的损坏条目数。
func DecodeTransferWithStats(raw string) ([]Account, int, error) {
	s := strings.TrimSpace(raw)
	body, ok := strings.CutPrefix(s, transferPrefix)
	if !ok {
		return nil, 0, fmt.Errorf("不是 LinPlayer 配置二维码")
	}
	if len(body) > maxTransferRawBase64Bytes {
		return nil, 0, fmt.Errorf("载荷体积超过安全上限（4MB）")
	}
	gzb, err := base64.URLEncoding.DecodeString(body)
	if err != nil {
		return nil, 0, fmt.Errorf("载荷 base64 解码失败")
	}
	zr, err := gzip.NewReader(bytes.NewReader(gzb))
	if err != nil {
		return nil, 0, fmt.Errorf("载荷解压失败")
	}
	defer zr.Close()
	lr := io.LimitReader(zr, maxTransferUncompressedBytes+1)
	jsonb, err := io.ReadAll(lr)
	if err != nil {
		return nil, 0, fmt.Errorf("载荷解压失败")
	}
	if len(jsonb) > maxTransferUncompressedBytes {
		return nil, 0, fmt.Errorf("载荷解压后超过安全上限（8MB）")
	}
	var container map[string]any
	if json.Unmarshal(jsonb, &container) != nil {
		return nil, 0, fmt.Errorf("载荷 JSON 非法")
	}
	accounts, skipped := accountsFromContainerWithStats(container)
	return accounts, skipped, nil
}
