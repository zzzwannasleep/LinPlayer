package localserve

import (
	"crypto/subtle"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

// LocalImageRoots 返回当前已登记的本地媒体库根目录列表。
// 由 core/commands 在启动时注入（避免 localserve 反向依赖 config）。
var LocalImageRoots func() []string

var allowedLocalImageExts = map[string]bool{
	".jpg":  true,
	".jpeg": true,
	".png":  true,
	".webp": true,
	".gif":  true,
	".bmp":  true,
	".avif": true,
}

// LocalImageURL 构造本地兜底海报/背景图在数据通道上的访问地址。
func (s *Server) LocalImageURL(absPath string) string {
	return s.BaseURL() + "/local-img?src=" + url.QueryEscape(absPath) + "&token=" + url.QueryEscape(s.Token)
}

// handleLocalImg 安全读取已登记本地库目录内的本地海报/背景图片。
// 严格校验 token + 图片后缀 + EvalSymlinks 目录围栏，防止任意文件读取。
func (s *Server) handleLocalImg(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	tok := r.Header.Get("X-LP-Token")
	if tok == "" {
		tok = r.URL.Query().Get("token")
	}
	if subtle.ConstantTimeCompare([]byte(tok), []byte(s.Token)) != 1 {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	src := strings.TrimSpace(r.URL.Query().Get("src"))
	if src == "" {
		http.Error(w, "missing src", http.StatusBadRequest)
		return
	}
	ext := strings.ToLower(filepath.Ext(src))
	if !allowedLocalImageExts[ext] {
		http.Error(w, "forbidden extension", http.StatusForbidden)
		return
	}
	if LocalImageRoots == nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	roots := LocalImageRoots()
	if len(roots) == 0 {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	targetReal, err := realLocalPath(src)
	if err != nil {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	allowed := false
	for _, root := range roots {
		root = strings.TrimSpace(root)
		if root == "" {
			continue
		}
		rootReal, err := realLocalPath(root)
		if err != nil {
			continue
		}
		if pathUnder(targetReal, rootReal) {
			allowed = true
			break
		}
	}
	if !allowed {
		http.Error(w, "forbidden path", http.StatusForbidden)
		return
	}
	st, err := os.Stat(targetReal)
	if err != nil || st.IsDir() || st.Size() <= 0 || st.Size() > maxOneImage {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	b, err := os.ReadFile(targetReal)
	if err != nil || len(b) == 0 {
		http.Error(w, "read failed", http.StatusInternalServerError)
		return
	}
	writeImage(w, b, false, true)
}

func realLocalPath(p string) (string, error) {
	abs, err := filepath.Abs(p)
	if err != nil {
		return "", err
	}
	eval, err := filepath.EvalSymlinks(abs)
	if err != nil {
		return "", err
	}
	return filepath.Clean(eval), nil
}

func pathUnder(target, root string) bool {
	if runtime.GOOS == "windows" {
		target = strings.ToLower(target)
		root = strings.ToLower(root)
	}
	if target == root {
		return true
	}
	sep := string(filepath.Separator)
	if !strings.HasSuffix(root, sep) {
		root += sep
	}
	return strings.HasPrefix(target, root)
}
