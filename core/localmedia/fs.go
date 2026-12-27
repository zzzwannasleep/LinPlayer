package localmedia

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/config"
	"linplayer/core/source"
)

// ErrRootOffline 表示扫描根目录当前不可访问（如 U 盘拔出、移动硬盘未挂载或网盘 Token 失效）。
// 扫描器收到此错误时必须保留已有索引与观看记录，绝不执行删除清理。
var ErrRootOffline = errors.New("localmedia: root offline or unreachable")

// FileNode 存储源中的一个文件或目录元信息（仅通过 ListDir 获取，不读取文件流）。
type FileNode struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	RelPath  string `json:"rel_path"`
	IsDir    bool   `json:"is_dir"`
	Size     int64  `json:"size"`
	ModTime  int64  `json:"mod_time"`
	ETag     string `json:"etag,omitempty"`
	ParentID string `json:"parent_id,omitempty"`
}

// FSCapabilities 描述存储源的能力与风控限速提示。
type FSCapabilities struct {
	IsRemote         bool          `json:"is_remote"`
	SupportsSubtitle bool          `json:"supports_subtitle"`
	DefaultMinDelay  time.Duration `json:"default_min_delay"`
	MaxSafeThreads   int           `json:"max_safe_threads"`
}

// MediaFS 统一存储源抽象（本地文件夹与未来网盘源均实现此接口）。
type MediaFS interface {
	Kind() string
	Capabilities() FSCapabilities

	// ProbeRoot 检查根目录是否在线/可访问。
	// 若根目录不可达或鉴权失败，应返回包裹 ErrRootOffline 的错误。
	ProbeRoot(ctx context.Context, serverID, rootID string) error

	// ListDir 列出单个目录的直接子项（仅返回目录元信息，不读取文件内容）。
	ListDir(ctx context.Context, serverID, dirID string) ([]FileNode, error)

	// ResolvePlay 仅在实际播放时调用，将文件节点解析为可播地址、Headers 与外挂字幕。
	ResolvePlay(ctx context.Context, serverID string, node FileNode) (*source.ResolvedPlay, error)
}

var (
	fsMu       sync.RWMutex
	fsRegistry = map[string]MediaFS{}
)

// RegisterFS 按 kind 注册一个 MediaFS 实现（如 "local"、"quark"、"115"）。
func RegisterFS(fs MediaFS) {
	if fs == nil || strings.TrimSpace(fs.Kind()) == "" {
		return
	}
	fsMu.Lock()
	defer fsMu.Unlock()
	fsRegistry[strings.ToLower(strings.TrimSpace(fs.Kind()))] = fs
}

// GetFS 按 kind 查找已注册的 MediaFS。
func GetFS(kind string) (MediaFS, bool) {
	fsMu.RLock()
	defer fsMu.RUnlock()
	fs, ok := fsRegistry[strings.ToLower(strings.TrimSpace(kind))]
	return fs, ok
}

// RegisteredFSKinds 返回当前已注册的全部 MediaFS kind（按字典序排序）。
func RegisteredFSKinds() []string {
	fsMu.RLock()
	defer fsMu.RUnlock()
	out := make([]string, 0, len(fsRegistry))
	for k := range fsRegistry {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

// LocalFS 本机文件夹 MediaFS 实现（复用 core/source/local 的视频后缀与路径越狱防护）。
type LocalFS struct {
	// RootResolver 可选测试注入；为 nil 时从 config.Current() 解析 serverID 对应的本机根路径。
	RootResolver func(serverID string) string
}

// NewLocalFS 创建默认 LocalFS。
func NewLocalFS() *LocalFS { return &LocalFS{} }

func (l *LocalFS) Kind() string { return string(source.KindLocal) }

func (l *LocalFS) Capabilities() FSCapabilities {
	return FSCapabilities{
		IsRemote:         false,
		SupportsSubtitle: true,
		DefaultMinDelay:  0,
		MaxSafeThreads:   12,
	}
}

// resolveRoot 解析 serverID 对应的本机根目录绝对路径。
func (l *LocalFS) resolveRoot(serverID string) string {
	if l != nil && l.RootResolver != nil {
		if r := strings.TrimSpace(l.RootResolver(serverID)); r != "" {
			return r
		}
	}
	if acc := config.Current().Resolve(serverID); acc != nil {
		if raw := acc.RestValue("source"); len(raw) > 0 {
			var srv source.Server
			if json.Unmarshal(raw, &srv) == nil && strings.TrimSpace(srv.BaseURL) != "" {
				return strings.TrimSpace(srv.BaseURL)
			}
		}
		if strings.TrimSpace(acc.Server) != "" {
			return strings.TrimSpace(acc.Server)
		}
	}
	return strings.TrimSpace(serverID)
}

// confineLocal 把 target 限制在 root 目录之内，防止符号链接或 `..` 越狱。
func confineLocal(root, target string) (string, error) {
	rootAbs, err := filepath.Abs(strings.TrimSpace(root))
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrRootOffline, err)
	}
	rootReal, err := filepath.EvalSymlinks(rootAbs)
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrRootOffline, err)
	}
	targetPath := strings.TrimSpace(target)
	if targetPath == "" || targetPath == "." || targetPath == "/" {
		targetPath = rootReal
	} else if !filepath.IsAbs(targetPath) {
		targetPath = filepath.Join(rootReal, filepath.FromSlash(strings.TrimPrefix(targetPath, "/")))
	}
	targetAbs, err := filepath.Abs(targetPath)
	if err != nil {
		return "", fmt.Errorf("localmedia: invalid path %q: %w", target, err)
	}
	targetReal, err := filepath.EvalSymlinks(targetAbs)
	if err != nil {
		return "", err
	}
	if !pathUnder(targetReal, rootReal) {
		return "", fmt.Errorf("localmedia: path %q escapes root %q", target, root)
	}
	return targetReal, nil
}

func pathUnder(child, parent string) bool {
	rel, err := filepath.Rel(parent, child)
	if err != nil {
		return false
	}
	if rel == "." {
		return true
	}
	return rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
}

// ProbeRoot 检查本机根目录（及可选子根 rootID）是否在线且可读。
func (l *LocalFS) ProbeRoot(ctx context.Context, serverID, rootID string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	root := l.resolveRoot(serverID)
	if root == "" {
		return fmt.Errorf("%w: empty root path", ErrRootOffline)
	}
	target := root
	if strings.TrimSpace(rootID) != "" {
		target = rootID
	}
	resolved, err := confineLocal(root, target)
	if err != nil {
		if errors.Is(err, ErrRootOffline) || os.IsNotExist(err) || os.IsPermission(err) {
			return fmt.Errorf("%w: %v", ErrRootOffline, err)
		}
		return fmt.Errorf("%w: %v", ErrRootOffline, err)
	}
	st, err := os.Stat(resolved)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrRootOffline, err)
	}
	if !st.IsDir() {
		return fmt.Errorf("%w: not a directory: %s", ErrRootOffline, resolved)
	}
	// 确认目录本身可读（例如移动硬盘卸载后可能残留不可读挂载点）
	f, err := os.Open(resolved)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrRootOffline, err)
	}
	_ = f.Close()
	return nil
}

// ListDir 列出本机目录的直接子项。dirID 为空表示源根目录，否则可为相对路径或绝对路径。
func (l *LocalFS) ListDir(ctx context.Context, serverID, dirID string) ([]FileNode, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	root := l.resolveRoot(serverID)
	if root == "" {
		return nil, fmt.Errorf("%w: empty root path", ErrRootOffline)
	}
	rootReal, err := confineLocal(root, "")
	if err != nil {
		return nil, err
	}
	dirReal, err := confineLocal(rootReal, dirID)
	if err != nil {
		return nil, err
	}
	entries, err := os.ReadDir(dirReal)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, fmt.Errorf("%w: %v", ErrRootOffline, err)
		}
		return nil, err
	}

	parentRel := ""
	if rel, err := filepath.Rel(rootReal, dirReal); err == nil && rel != "." {
		parentRel = filepath.ToSlash(rel)
	}

	out := make([]FileNode, 0, len(entries))
	for _, de := range entries {
		name := de.Name()
		if strings.HasPrefix(name, ".") {
			continue
		}
		full := filepath.Join(dirReal, name)
		isDir := de.IsDir()
		var size, modTime int64
		if de.Type()&os.ModeSymlink != 0 {
			st, err := os.Stat(full)
			if err != nil {
				continue
			}
			// 符号链接越狱检查
			if _, err := confineLocal(rootReal, full); err != nil {
				continue
			}
			isDir = st.IsDir()
			size = st.Size()
			modTime = st.ModTime().Unix()
		} else if info, err := de.Info(); err == nil {
			size = info.Size()
			modTime = info.ModTime().Unix()
		}
		relPath := name
		if parentRel != "" {
			relPath = path.Join(parentRel, name)
		}
		out = append(out, FileNode{
			ID:       relPath,
			Name:     name,
			RelPath:  relPath,
			IsDir:    isDir,
			Size:     size,
			ModTime:  modTime,
			ParentID: parentRel,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].IsDir != out[j].IsDir {
			return out[i].IsDir
		}
		return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name)
	})
	return out, nil
}

// ResolvePlay 将本机 FileNode 解析为 mpv/Exo 可播裸路径。
func (l *LocalFS) ResolvePlay(ctx context.Context, serverID string, node FileNode) (*source.ResolvedPlay, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	root := l.resolveRoot(serverID)
	if root == "" {
		return nil, fmt.Errorf("%w: empty root path", ErrRootOffline)
	}
	target := node.ID
	if target == "" {
		target = node.RelPath
	}
	resolved, err := confineLocal(root, target)
	if err != nil {
		return nil, err
	}
	st, err := os.Stat(resolved)
	if err != nil || st.IsDir() {
		return nil, fmt.Errorf("localmedia: file not found: %s", node.RelPath)
	}
	title := node.Name
	if title == "" {
		title = filepath.Base(resolved)
	}
	rp := source.Simple(resolved, title, nil)
	return &rp, nil
}

// ResolveLocalPath 将本地源中的相对路径安全解析为绝对路径（供外挂字幕挂载与本地兜底图使用）。
func (l *LocalFS) ResolveLocalPath(serverID, relPath string) (string, error) {
	root := l.resolveRoot(serverID)
	if root == "" {
		return "", fmt.Errorf("%w: empty root path", ErrRootOffline)
	}
	return confineLocal(root, relPath)
}

// IsVideoFile 复用 core/source.IsVideoFileName。
func IsVideoFile(name string) bool {
	return source.IsVideoFileName(name)
}

var subtitleExtensions = map[string]bool{
	"ass": true,
	"ssa": true,
	"srt": true,
	"vtt": true,
	"sup": true,
}

// IsSubtitleFile 判断文件名是否为支持的外挂字幕后缀。
func IsSubtitleFile(name string) bool {
	i := strings.LastIndex(name, ".")
	if i < 0 {
		return false
	}
	return subtitleExtensions[strings.ToLower(name[i+1:])]
}

// LocalArtworkKind 判断文件名是否为同目录本地兜底图（poster / backdrop）。
func LocalArtworkKind(name string) string {
	lower := strings.ToLower(strings.TrimSpace(name))
	ext := path.Ext(lower)
	switch ext {
	case ".jpg", ".jpeg", ".png", ".webp":
	default:
		return ""
	}
	base := strings.TrimSuffix(lower, ext)
	switch base {
	case "poster", "folder", "cover":
		return "poster"
	case "fanart", "backdrop":
		return "backdrop"
	default:
		return ""
	}
}
