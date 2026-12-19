// Package cloudsync 实现基于 WebDAV 的零知识端到端加密跨设备自动同步引擎（SYNC-DATA-SPEC §4）。
package cloudsync

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"

	"golang.org/x/crypto/argon2"
	"golang.org/x/crypto/hkdf"
)

const (
	// CurrentSchemaVersion 当前客户端支持的最高云端同步 Schema 版本。
	// 若远端 manifest.json 的 schema_version 高于此值，客户端必须只读/拒写。
	CurrentSchemaVersion = 1

	// MagicLPE1 所有 .enc 分片文件的 4 字节魔数头。
	MagicLPE1 = "LPE1"
	// FormatVersion 当前 AEAD 封装格式版本。
	FormatVersion byte = 1

	// KeyLen AES-256 与主密钥长度（字节）。
	KeyLen = 32
	// SaltLen Argon2id 随机盐长度（字节）。
	SaltLen = 16

	// DefaultArgon2Time 默认 Argon2id 迭代次数（SPEC §4.3）。
	DefaultArgon2Time uint32 = 2
	// DefaultArgon2MemoryKB 默认 Argon2id 内存消耗（64 MiB，Android TV 兼容）。
	DefaultArgon2MemoryKB uint32 = 65536
	// DefaultArgon2Threads 默认 Argon2id 并行度。
	DefaultArgon2Threads uint8 = 2

	keyCheckInfo      = "linplayer-sync-key-check-v1"
	blobKeyInfoPrefix = "linplayer-sync-v1/blob/"

	localHostPrefix = "lph1:"
	localSoftPrefix = "lps1:"
	localSoftAAD    = "lps1|linplayer-cloudsync-local"
)

// ErrInvalidPassphrase 表示口令错误或无法通过 key_check 校验。
var ErrInvalidPassphrase = errors.New("同步加密口令错误")

// ErrTamperedCiphertext 表示密文头、AAD、nonce 或 GCM 验签失败。
var ErrTamperedCiphertext = errors.New("密文校验失败（口令错误、数据被篡改或分片不匹配）")

// KDFParams 记录 manifest.json 中的 Argon2id 派生参数。
type KDFParams struct {
	Time     uint32 `json:"time"`
	MemoryKB uint32 `json:"memory_kb"`
	Threads  uint8  `json:"threads"`
}

// DefaultKDFParams 返回 SPEC §4.3 规定的默认 Argon2id 参数。
func DefaultKDFParams() KDFParams {
	return KDFParams{
		Time:     DefaultArgon2Time,
		MemoryKB: DefaultArgon2MemoryKB,
		Threads:  DefaultArgon2Threads,
	}
}

// EncryptionMeta 对应 manifest.json 的 encryption 段。
type EncryptionMeta struct {
	Alg         string    `json:"alg"`
	KDF         string    `json:"kdf"`
	KDFParams   KDFParams `json:"kdf_params"`
	SaltB64     string    `json:"salt_b64"`
	KeyCheckB64 string    `json:"key_check_b64"`
}

// DeriveMasterKey 使用 Argon2id 从用户口令与随机盐派生 32 字节主密钥 MK。
func DeriveMasterKey(passphrase string, salt []byte, params KDFParams) ([]byte, error) {
	if passphrase == "" {
		return nil, errors.New("同步加密口令不能为空")
	}
	if len(salt) < 8 {
		return nil, fmt.Errorf("KDF 盐长度过短: %d", len(salt))
	}
	if params.Time == 0 {
		params.Time = DefaultArgon2Time
	}
	if params.MemoryKB == 0 {
		params.MemoryKB = DefaultArgon2MemoryKB
	}
	if params.Threads == 0 {
		params.Threads = DefaultArgon2Threads
	}
	if params.MemoryKB < 1024 {
		return nil, fmt.Errorf("KDF memory_kb 参数过小: %d", params.MemoryKB)
	}
	mk := argon2.IDKey([]byte(passphrase), salt, params.Time, params.MemoryKB, params.Threads, KeyLen)
	return mk, nil
}

// ComputeKeyCheck 计算 HMAC-SHA256(MK, "linplayer-sync-key-check-v1") 并以 base64 编码，
// 用于在输入口令后立即判断对错而不暴露口令本身。
func ComputeKeyCheck(masterKey []byte) string {
	mac := hmac.New(sha256.New, masterKey)
	_, _ = mac.Write([]byte(keyCheckInfo))
	return base64.StdEncoding.EncodeToString(mac.Sum(nil))
}

// VerifyKeyCheck 以恒定时间校验口令派生的主密钥是否匹配 manifest.json 中的 key_check。
func VerifyKeyCheck(masterKey []byte, expectedB64 string) bool {
	if len(masterKey) != KeyLen || strings.TrimSpace(expectedB64) == "" {
		return false
	}
	got, err := base64.StdEncoding.DecodeString(ComputeKeyCheck(masterKey))
	if err != nil {
		return false
	}
	want, err := base64.StdEncoding.DecodeString(strings.TrimSpace(expectedB64))
	if err != nil {
		return false
	}
	return hmac.Equal(got, want)
}

// NewEncryptionMeta 生成全新的随机盐并派生主密钥与 EncryptionMeta。
func NewEncryptionMeta(passphrase string, params KDFParams) (EncryptionMeta, []byte, error) {
	if params.Time == 0 {
		params.Time = DefaultArgon2Time
	}
	if params.MemoryKB == 0 {
		params.MemoryKB = DefaultArgon2MemoryKB
	}
	if params.Threads == 0 {
		params.Threads = DefaultArgon2Threads
	}
	salt := make([]byte, SaltLen)
	if _, err := rand.Read(salt); err != nil {
		return EncryptionMeta{}, nil, err
	}
	mk, err := DeriveMasterKey(passphrase, salt, params)
	if err != nil {
		return EncryptionMeta{}, nil, err
	}
	meta := EncryptionMeta{
		Alg:         "aes-256-gcm",
		KDF:         "argon2id",
		KDFParams:   params,
		SaltB64:     base64.StdEncoding.EncodeToString(salt),
		KeyCheckB64: ComputeKeyCheck(mk),
	}
	return meta, mk, nil
}

// UnlockMasterKey 根据 manifest.json 的 EncryptionMeta 解锁并校验主密钥。
func UnlockMasterKey(passphrase string, meta EncryptionMeta) ([]byte, error) {
	if meta.Alg != "" && strings.ToLower(meta.Alg) != "aes-256-gcm" {
		return nil, fmt.Errorf("不支持的加密算法: %s", meta.Alg)
	}
	if meta.KDF != "" && strings.ToLower(meta.KDF) != "argon2id" {
		return nil, fmt.Errorf("不支持的 KDF 算法: %s", meta.KDF)
	}
	salt, err := base64.StdEncoding.DecodeString(strings.TrimSpace(meta.SaltB64))
	if err != nil {
		return nil, fmt.Errorf("解码 KDF 盐失败: %w", err)
	}
	mk, err := DeriveMasterKey(passphrase, salt, meta.KDFParams)
	if err != nil {
		return nil, err
	}
	if !VerifyKeyCheck(mk, meta.KeyCheckB64) {
		return nil, ErrInvalidPassphrase
	}
	return mk, nil
}

// DeriveBlobKey 使用 HKDF-SHA256 从主密钥派生分片专属 32 字节加密子密钥。
func DeriveBlobKey(masterKey []byte, blobName string) ([]byte, error) {
	if len(masterKey) != KeyLen {
		return nil, fmt.Errorf("主密钥长度非法: %d", len(masterKey))
	}
	info := []byte(blobKeyInfoPrefix + blobName)
	r := hkdf.Expand(sha256.New, masterKey, info)
	key := make([]byte, KeyLen)
	if _, err := io.ReadFull(r, key); err != nil {
		return nil, err
	}
	return key, nil
}

func blobAAD(schemaVersion int, blobName string) []byte {
	return []byte("LPE1|schema=" + strconv.Itoa(schemaVersion) + "|blob=" + blobName)
}

// EncryptBlob 按 SPEC §4.3 封装格式对分片进行 AES-256-GCM 认证加密：
// [4B magic "LPE1"][1B version=1][12B random nonce][AES-256-GCM ciphertext + 16B tag]
// AAD = "LPE1|schema=<schemaVersion>|blob=<blobName>"
func EncryptBlob(masterKey []byte, schemaVersion int, blobName string, plaintext []byte) ([]byte, error) {
	if strings.TrimSpace(blobName) == "" {
		return nil, errors.New("分片名不能为空")
	}
	key, err := DeriveBlobKey(masterKey, blobName)
	if err != nil {
		return nil, err
	}
	blk, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	header := make([]byte, 0, len(MagicLPE1)+1+len(nonce))
	header = append(header, MagicLPE1...)
	header = append(header, FormatVersion)
	header = append(header, nonce...)
	aad := blobAAD(schemaVersion, blobName)
	return gcm.Seal(header, nonce, plaintext, aad), nil
}

// DecryptBlob 解封并验证 LPE1 分片密文；任意篡改、错口令、错分片名或错 schema 均返回明确错误。
func DecryptBlob(masterKey []byte, schemaVersion int, blobName string, sealed []byte) ([]byte, error) {
	if len(sealed) < len(MagicLPE1)+1 {
		return nil, ErrTamperedCiphertext
	}
	if string(sealed[:len(MagicLPE1)]) != MagicLPE1 {
		return nil, fmt.Errorf("%w: 魔数不匹配", ErrTamperedCiphertext)
	}
	if sealed[len(MagicLPE1)] != FormatVersion {
		return nil, fmt.Errorf("%w: 不支持的密文格式版本 %d", ErrTamperedCiphertext, sealed[len(MagicLPE1)])
	}
	key, err := DeriveBlobKey(masterKey, blobName)
	if err != nil {
		return nil, err
	}
	blk, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, err
	}
	nonceStart := len(MagicLPE1) + 1
	nonceEnd := nonceStart + gcm.NonceSize()
	if len(sealed) < nonceEnd+gcm.Overhead() {
		return nil, fmt.Errorf("%w: 密文长度不完整", ErrTamperedCiphertext)
	}
	nonce := sealed[nonceStart:nonceEnd]
	ct := sealed[nonceEnd:]
	plain, err := gcm.Open(nil, nonce, ct, blobAAD(schemaVersion, blobName))
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrTamperedCiphertext, err)
	}
	return plain, nil
}

// SHA256Hex 返回字节切片的小写 SHA-256 十六进制摘要。
func SHA256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// ---------------------------------------------------------------- 本地凭据持久化保护

var (
	secretProtectorMu sync.RWMutex
	hostProtectFn     func([]byte) ([]byte, error)
	hostUnprotectFn   func([]byte) ([]byte, error)
)

// RegisterSecretProtector 注册宿主系统密钥库保护钩子（如 DPAPI / Android Keystore / OS Keyring）。
// 传入 nil, nil 可清除（主要供测试使用）。
func RegisterSecretProtector(protectFn, unprotectFn func([]byte) ([]byte, error)) {
	secretProtectorMu.Lock()
	hostProtectFn = protectFn
	hostUnprotectFn = unprotectFn
	secretProtectorMu.Unlock()
}

func currentSecretProtector() (func([]byte) ([]byte, error), func([]byte) ([]byte, error)) {
	secretProtectorMu.RLock()
	defer secretProtectorMu.RUnlock()
	return hostProtectFn, hostUnprotectFn
}

// ProtectLocalSecret 在本地状态文件落盘前加密保护 WebDAV 密码与同步口令，避免明文保存。
func ProtectLocalSecret(plain string) (string, error) {
	if plain == "" {
		return "", nil
	}
	if pFn, uFn := currentSecretProtector(); pFn != nil && uFn != nil {
		wrapped, err := pFn([]byte(plain))
		if err != nil {
			return "", fmt.Errorf("宿主密钥库加密失败: %w", err)
		}
		return localHostPrefix + base64.StdEncoding.EncodeToString(wrapped), nil
	}
	salt := make([]byte, SaltLen)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	kek := deriveLocalFallbackKEK(salt)
	blk, err := aes.NewCipher(kek)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	buf := make([]byte, 0, SaltLen+len(nonce)+len(plain)+gcm.Overhead())
	buf = append(buf, salt...)
	buf = append(buf, nonce...)
	sealed := gcm.Seal(buf, nonce, []byte(plain), []byte(localSoftAAD))
	return localSoftPrefix + base64.StdEncoding.EncodeToString(sealed), nil
}

// UnprotectLocalSecret 解密本地保存的 WebDAV 密码或同步口令。
func UnprotectLocalSecret(stored string) (string, error) {
	if stored == "" {
		return "", nil
	}
	switch {
	case strings.HasPrefix(stored, localHostPrefix):
		_, uFn := currentSecretProtector()
		if uFn == nil {
			return "", errors.New("本地同步凭据使用宿主密钥库加密，但当前未注册解封钩子")
		}
		raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(stored, localHostPrefix))
		if err != nil {
			return "", fmt.Errorf("解码本地加密凭据失败: %w", err)
		}
		plain, err := uFn(raw)
		if err != nil {
			return "", fmt.Errorf("宿主密钥库解密失败: %w", err)
		}
		return string(plain), nil

	case strings.HasPrefix(stored, localSoftPrefix):
		raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(stored, localSoftPrefix))
		if err != nil {
			return "", fmt.Errorf("解码本地加密凭据失败: %w", err)
		}
		if len(raw) < SaltLen {
			return "", errors.New("本地加密凭据数据过短")
		}
		salt := raw[:SaltLen]
		kek := deriveLocalFallbackKEK(salt)
		blk, err := aes.NewCipher(kek)
		if err != nil {
			return "", err
		}
		gcm, err := cipher.NewGCM(blk)
		if err != nil {
			return "", err
		}
		nonceEnd := SaltLen + gcm.NonceSize()
		if len(raw) < nonceEnd+gcm.Overhead() {
			return "", errors.New("本地加密凭据密文不完整")
		}
		plain, err := gcm.Open(nil, raw[SaltLen:nonceEnd], raw[nonceEnd:], []byte(localSoftAAD))
		if err != nil {
			return "", fmt.Errorf("本地加密凭据验签失败: %w", err)
		}
		return string(plain), nil

	default:
		return "", errors.New("未识别的本地凭据加密格式")
	}
}

func deriveLocalFallbackKEK(salt []byte) []byte {
	var b strings.Builder
	b.WriteString("linplayer-cloudsync-local-v1|")
	b.WriteString(runtime.GOOS)
	b.WriteByte('|')
	b.WriteString(runtime.GOARCH)
	b.WriteByte('|')
	b.WriteString(strconv.Itoa(os.Getuid()))
	b.WriteByte('|')
	if host, err := os.Hostname(); err == nil {
		b.WriteString(host)
	}
	b.WriteByte('|')
	b.WriteString(os.Getenv("USER"))
	b.WriteByte('|')
	b.WriteString(os.Getenv("USERNAME"))
	b.WriteByte('|')
	b.WriteString(os.Getenv("HOME"))
	b.WriteByte('|')
	b.WriteString(os.Getenv("USERPROFILE"))
	prk := hkdf.Extract(sha256.New, []byte(b.String()), salt)
	r := hkdf.Expand(sha256.New, prk, []byte("linplayer-cloudsync-local-kek-v1"))
	key := make([]byte, KeyLen)
	_, _ = io.ReadFull(r, key)
	return key
}
