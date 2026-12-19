//go:build !windows

package rt

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"runtime"
	"strconv"
	"sync"
)

const (
	// masterKeyMagicSoft 软件回退 AEAD 封装头（LPK1 + 16B salt + 12B nonce + AES-256-GCM 密文+tag）。
	masterKeyMagicSoft = "LPK1"
	// masterKeyMagicHost 宿主密钥库（如 Android Keystore）封装头（LPK2 + 宿主返回密文）。
	masterKeyMagicHost = "LPK2"
	softSaltLen        = 16
)

var (
	softAAD = []byte("LPK1|linplayer-plugin-master")

	hostProtectorMu sync.RWMutex
	hostProtectFn   func([]byte) ([]byte, error)
	hostUnprotectFn func([]byte) ([]byte, error)
)

// RegisterMasterKeyProtector 注册宿主级主密钥保护钩子（例如 Android Keystore 桥接）。
// 传入 nil, nil 可清除已注册钩子（主要供测试使用）。
func RegisterMasterKeyProtector(protectFn, unprotectFn func([]byte) ([]byte, error)) {
	hostProtectorMu.Lock()
	hostProtectFn = protectFn
	hostUnprotectFn = unprotectFn
	hostProtectorMu.Unlock()
}

// KeystoreLevel 返回当前非 Windows 平台的主密钥保护等级。
func KeystoreLevel() string {
	hostProtectorMu.RLock()
	hasHost := hostProtectFn != nil && hostUnprotectFn != nil
	hostProtectorMu.RUnlock()
	if hasHost {
		return "hardware"
	}
	return "software_fallback"
}

func currentHostProtector() (func([]byte) ([]byte, error), func([]byte) ([]byte, error)) {
	hostProtectorMu.RLock()
	defer hostProtectorMu.RUnlock()
	return hostProtectFn, hostUnprotectFn
}

func protect(b []byte) ([]byte, error) {
	if pFn, uFn := currentHostProtector(); pFn != nil && uFn != nil {
		wrapped, err := pFn(append([]byte(nil), b...))
		if err != nil {
			return nil, fmt.Errorf("宿主主密钥保护失败: %w", err)
		}
		out := make([]byte, len(masterKeyMagicHost)+len(wrapped))
		copy(out, masterKeyMagicHost)
		copy(out[len(masterKeyMagicHost):], wrapped)
		return out, nil
	}
	return protectSoftware(b)
}

func unprotect(b []byte) ([]byte, error) {
	switch {
	case len(b) >= len(masterKeyMagicHost) && string(b[:len(masterKeyMagicHost)]) == masterKeyMagicHost:
		_, uFn := currentHostProtector()
		if uFn == nil {
			return nil, errors.New("主密钥使用宿主密钥库封装（LPK2），但当前未注册解封回调")
		}
		plain, err := uFn(append([]byte(nil), b[len(masterKeyMagicHost):]...))
		if err != nil {
			return nil, fmt.Errorf("宿主主密钥解封失败: %w", err)
		}
		if len(plain) != 32 {
			return nil, fmt.Errorf("宿主主密钥长度非法: %d", len(plain))
		}
		return plain, nil

	case len(b) >= len(masterKeyMagicSoft) && string(b[:len(masterKeyMagicSoft)]) == masterKeyMagicSoft:
		return unprotectSoftware(b)

	case len(b) == 32:
		// 兼容旧版明文 32 字节 .key，调用方可通过 needsReprotect(b) 自动迁移到 LPK1/LPK2。
		return append([]byte(nil), b...), nil

	default:
		return nil, errors.New("未识别的主密钥文件格式")
	}
}

// needsReprotect 判断已成功解出的 .key 文件是否需要重新封装（例如旧版明文，或从 LPK1 升级到 LPK2）。
func needsReprotect(raw []byte) bool {
	if len(raw) == 32 && !bytes.HasPrefix(raw, []byte(masterKeyMagicSoft)) && !bytes.HasPrefix(raw, []byte(masterKeyMagicHost)) {
		return true
	}
	if bytes.HasPrefix(raw, []byte(masterKeyMagicSoft)) {
		pFn, uFn := currentHostProtector()
		return pFn != nil && uFn != nil
	}
	return false
}

func protectSoftware(plain []byte) ([]byte, error) {
	salt := make([]byte, softSaltLen)
	if _, err := rand.Read(salt); err != nil {
		return nil, err
	}
	kek := deriveSoftwareKEK(salt)
	blk, err := aes.NewCipher(kek)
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
	header := make([]byte, 0, len(masterKeyMagicSoft)+softSaltLen+len(nonce))
	header = append(header, masterKeyMagicSoft...)
	header = append(header, salt...)
	header = append(header, nonce...)
	return gcm.Seal(header, nonce, plain, softAAD), nil
}

func unprotectSoftware(b []byte) ([]byte, error) {
	prefixLen := len(masterKeyMagicSoft) + softSaltLen
	if len(b) < prefixLen {
		return nil, errors.New("软件封装主密钥数据过短")
	}
	salt := b[len(masterKeyMagicSoft):prefixLen]
	kek := deriveSoftwareKEK(salt)
	blk, err := aes.NewCipher(kek)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, err
	}
	nonceEnd := prefixLen + gcm.NonceSize()
	if len(b) < nonceEnd+gcm.Overhead() {
		return nil, errors.New("软件封装主密钥密文不完整")
	}
	plain, err := gcm.Open(nil, b[prefixLen:nonceEnd], b[nonceEnd:], softAAD)
	if err != nil {
		return nil, fmt.Errorf("软件封装主密钥解密失败: %w", err)
	}
	if len(plain) != 32 {
		return nil, fmt.Errorf("软件封装主密钥长度非法: %d", len(plain))
	}
	return plain, nil
}

// deriveSoftwareKEK 基于设备/环境信息与每文件随机盐派生 32 字节 AES-256-GCM 密钥（HKDF-SHA256）。
func deriveSoftwareKEK(salt []byte) []byte {
	var ikm bytes.Buffer
	ikm.WriteString("linplayer-plugin-key-v1|")
	ikm.WriteString(runtime.GOOS)
	ikm.WriteByte('|')
	ikm.WriteString(runtime.GOARCH)
	ikm.WriteByte('|')
	ikm.WriteString(strconv.Itoa(os.Getuid()))
	ikm.WriteByte('|')
	if host, err := os.Hostname(); err == nil {
		ikm.WriteString(host)
	}
	ikm.WriteByte('|')
	if mid := readMachineID(); mid != "" {
		ikm.WriteString(mid)
	}
	ikm.WriteByte('|')
	ikm.WriteString(os.Getenv("USER"))
	ikm.WriteByte('|')
	ikm.WriteString(os.Getenv("HOME"))

	// HKDF-Extract: PRK = HMAC-SHA256(salt, IKM)
	ext := hmac.New(sha256.New, salt)
	_, _ = ext.Write(ikm.Bytes())
	prk := ext.Sum(nil)

	// HKDF-Expand (32 bytes, T(1)): OKM = HMAC-SHA256(PRK, info || 0x01)
	exp := hmac.New(sha256.New, prk)
	_, _ = exp.Write([]byte("linplayer-rt-master-kek-v1"))
	_, _ = exp.Write([]byte{0x01})
	return exp.Sum(nil)
}

func readMachineID() string {
	for _, p := range []string{"/etc/machine-id", "/var/lib/dbus/machine-id"} {
		b, err := os.ReadFile(p)
		if err == nil {
			s := string(bytes.TrimSpace(b))
			if s != "" {
				return s
			}
		}
	}
	return ""
}
