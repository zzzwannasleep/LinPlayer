package cloudsync

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"path"
	"strings"

	"linplayer/core/httpx"
)

const (
	// SyncRootPrefix 云端同步目录前缀（SPEC §4.2）。
	SyncRootPrefix = "linplayer-sync/v1"

	// MaxBlobDownloadBytes 单个分片最大允许下载字节数（SPEC §4.1 插件单文件上限 20MB，留适当冗余）。
	MaxBlobDownloadBytes = 24 << 20
)

var (
	// ErrNotFound 远端资源不存在（HTTP 404）。
	ErrNotFound = errors.New("webdav: 资源不存在 (404)")
	// ErrUnauthorized 鉴权失败或无权限（HTTP 401/403）。
	ErrUnauthorized = errors.New("webdav: 认证失败或无访问权限")
	// ErrPreconditionFailed 乐观锁 ETag 冲突（HTTP 412）。
	ErrPreconditionFailed = errors.New("webdav: 远端已被其他设备更新 (412 Precondition Failed)")
)

// HTTPError 表示非预期 WebDAV HTTP 响应。
type HTTPError struct {
	StatusCode int
	Op         string
	Path       string
	Msg        string
}

func (e *HTTPError) Error() string {
	if e.Msg != "" {
		return fmt.Sprintf("webdav %s %s 失败 (HTTP %d): %s", e.Op, e.Path, e.StatusCode, e.Msg)
	}
	return fmt.Sprintf("webdav %s %s 失败 (HTTP %d)", e.Op, e.Path, e.StatusCode)
}

func (e *HTTPError) Unwrap() error {
	switch e.StatusCode {
	case http.StatusNotFound:
		return ErrNotFound
	case http.StatusUnauthorized, http.StatusForbidden:
		return ErrUnauthorized
	case http.StatusPreconditionFailed:
		return ErrPreconditionFailed
	}
	return nil
}

// IsAuthError 判断是否为 401/403 鉴权错误。
func IsAuthError(err error) bool {
	return errors.Is(err, ErrUnauthorized)
}

// IsNotFound 判断是否为 404。
func IsNotFound(err error) bool {
	return errors.Is(err, ErrNotFound)
}

// IsPreconditionFailed 判断是否为 412 乐观锁冲突。
func IsPreconditionFailed(err error) bool {
	return errors.Is(err, ErrPreconditionFailed)
}

// IsInsecureHTTP 判断 WebDAV endpoint 是否为非局域网明文 HTTP 地址。
func IsInsecureHTTP(endpoint string) bool {
	u, err := url.Parse(strings.TrimSpace(endpoint))
	if err != nil {
		return false
	}
	if !strings.EqualFold(u.Scheme, "http") {
		return false
	}
	host := strings.ToLower(strings.TrimSpace(u.Hostname()))
	if host == "" || host == "localhost" || strings.HasSuffix(host, ".local") {
		return false
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return true
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() {
		return false
	}
	return true
}

// NormalizeEndpoint 规范化用户填入的 WebDAV 根地址，去掉尾斜杠与重复的 /linplayer-sync/v1 后缀。
func NormalizeEndpoint(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", errors.New("WebDAV 地址不能为空")
	}
	u, err := url.Parse(s)
	if err != nil {
		return "", fmt.Errorf("WebDAV 地址格式非法: %w", err)
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return "", errors.New("WebDAV 地址仅支持 http:// 或 https://")
	}
	if u.Host == "" {
		return "", errors.New("WebDAV 地址缺少主机名")
	}
	u.RawQuery = ""
	u.Fragment = ""
	p := strings.TrimRight(u.Path, "/")
	if strings.HasSuffix(p, "/"+SyncRootPrefix) {
		p = strings.TrimSuffix(p, "/"+SyncRootPrefix)
	}
	u.Path = p
	return strings.TrimRight(u.String(), "/"), nil
}

// WebDAVClient 轻量标准 WebDAV 客户端。
//
// ★ 强制复用 httpx.Client()（严禁自建 &http.Client{}），确保开启 HTTP/SOCKS5 或
// 内置 Mihomo 代理时所有同步请求自动走全局代理出站（SYNC-DATA-SPEC §4.5.1）。
type WebDAVClient struct {
	baseURL  string // 已规范化的 WebDAV 基址（不含 /linplayer-sync/v1）
	username string
	password string
}

// NewWebDAVClient 构造 WebDAVClient。
func NewWebDAVClient(endpoint, username, password string) (*WebDAVClient, error) {
	base, err := NormalizeEndpoint(endpoint)
	if err != nil {
		return nil, err
	}
	return &WebDAVClient{
		baseURL:  base,
		username: strings.TrimSpace(username),
		password: password,
	}, nil
}

// BaseURL 返回规范化后的 WebDAV 基址。
func (c *WebDAVClient) BaseURL() string { return c.baseURL }

func (c *WebDAVClient) resolveURL(relPath string, isDir bool) (string, error) {
	u, err := url.Parse(c.baseURL)
	if err != nil {
		return "", err
	}
	clean := strings.TrimLeft(relPath, "/")
	if clean != "" {
		clean = strings.TrimLeft(path.Clean("/"+clean), "/")
	}
	if strings.Contains(clean, "..") {
		return "", fmt.Errorf("webdav: 非法相对路径 %q", relPath)
	}
	basePath := strings.TrimRight(u.Path, "/")
	var full string
	if clean == "" {
		full = basePath
	} else {
		full = basePath + "/" + clean
	}
	if isDir && !strings.HasSuffix(full, "/") {
		full += "/"
	}
	if full == "" {
		full = "/"
	}
	u.Path = full
	return u.String(), nil
}

func (c *WebDAVClient) syncRel(sub string) string {
	sub = strings.TrimLeft(sub, "/")
	if sub == "" {
		return SyncRootPrefix
	}
	return SyncRootPrefix + "/" + sub
}

func (c *WebDAVClient) do(ctx context.Context, method, relPath string, isDir bool, body []byte, hdr http.Header) (*http.Response, error) {
	target, err := c.resolveURL(relPath, isDir)
	if err != nil {
		return nil, err
	}
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, target, rd)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.ContentLength = int64(len(body))
	}
	if c.username != "" || c.password != "" {
		req.SetBasicAuth(c.username, c.password)
	}
	for k, vs := range hdr {
		for _, v := range vs {
			req.Header.Add(k, v)
		}
	}
	// ★ 唯一合法出口：复用 httpx.Client()（自动支持代理、UA、空闲超时与 TLS 策略）。
	return httpx.Client().Do(req)
}

func readCapped(r io.Reader, limit int64) ([]byte, error) {
	lr := io.LimitReader(r, limit+1)
	b, err := io.ReadAll(lr)
	if err != nil {
		return nil, err
	}
	if int64(len(b)) > limit {
		return nil, fmt.Errorf("webdav: 响应体超过安全上限 (%d bytes)", limit)
	}
	return b, nil
}

func mapStatusErr(op, relPath string, status int, body []byte) error {
	msg := strings.TrimSpace(string(body))
	if len(msg) > 200 {
		msg = msg[:200]
	}
	return &HTTPError{StatusCode: status, Op: op, Path: relPath, Msg: msg}
}

// PropfindTest 发送 PROPFIND Depth: 0 测试 WebDAV 连通性与认证权限。
func (c *WebDAVClient) PropfindTest(ctx context.Context) error {
	hdr := http.Header{}
	hdr.Set("Depth", "0")
	hdr.Set("Content-Type", "application/xml; charset=utf-8")
	resp, err := c.do(ctx, "PROPFIND", "", true, nil, hdr)
	if err != nil {
		return fmt.Errorf("webdav 连接失败: %w", err)
	}
	defer resp.Body.Close()
	body, _ := readCapped(resp.Body, 4096)
	switch resp.StatusCode {
	case http.StatusOK, http.StatusMultiStatus, http.StatusNoContent:
		return nil
	case http.StatusMethodNotAllowed:
		// 少数极简服务器禁用 PROPFIND，退回 HEAD/OPTIONS 探测
		headResp, herr := c.do(ctx, http.MethodHead, "", true, nil, nil)
		if herr != nil {
			return fmt.Errorf("webdav 连接失败: %w", herr)
		}
		defer headResp.Body.Close()
		if headResp.StatusCode == http.StatusUnauthorized || headResp.StatusCode == http.StatusForbidden {
			return mapStatusErr("HEAD", "/", headResp.StatusCode, nil)
		}
		if headResp.StatusCode >= 200 && headResp.StatusCode < 400 {
			return nil
		}
		return mapStatusErr("HEAD", "/", headResp.StatusCode, nil)
	default:
		return mapStatusErr("PROPFIND", "/", resp.StatusCode, body)
	}
}

// MkCol 创建单个目录（幂等：已存在 405/200/301/302 视为成功）。
func (c *WebDAVClient) MkCol(ctx context.Context, relDir string) error {
	resp, err := c.do(ctx, "MKCOL", relDir, true, nil, nil)
	if err != nil {
		return fmt.Errorf("webdav MKCOL %s 失败: %w", relDir, err)
	}
	defer resp.Body.Close()
	body, _ := readCapped(resp.Body, 4096)
	switch resp.StatusCode {
	case http.StatusCreated, http.StatusOK, http.StatusNoContent,
		http.StatusMethodNotAllowed, http.StatusMovedPermanently, http.StatusFound:
		return nil
	default:
		return mapStatusErr("MKCOL", relDir, resp.StatusCode, body)
	}
}

// EnsureDirs 自动创建 /linplayer-sync/v1/ 目录树。
func (c *WebDAVClient) EnsureDirs(ctx context.Context) error {
	dirs := []string{
		"linplayer-sync",
		SyncRootPrefix,
		c.syncRel("devices"),
		c.syncRel("blobs"),
		c.syncRel("plugins"),
		c.syncRel("plugins/kv"),
		c.syncRel("plugins/data"),
	}
	for _, d := range dirs {
		if err := c.MkCol(ctx, d); err != nil {
			return err
		}
	}
	return nil
}

// Get 下载同步根下的文件，返回字节内容与 ETag。
func (c *WebDAVClient) Get(ctx context.Context, subPath string) ([]byte, string, error) {
	rel := c.syncRel(subPath)
	resp, err := c.do(ctx, http.MethodGet, rel, false, nil, nil)
	if err != nil {
		return nil, "", fmt.Errorf("webdav GET %s 失败: %w", subPath, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		body, _ := readCapped(resp.Body, 4096)
		return nil, "", mapStatusErr("GET", subPath, resp.StatusCode, body)
	}
	data, err := readCapped(resp.Body, MaxBlobDownloadBytes)
	if err != nil {
		return nil, "", err
	}
	return data, strings.TrimSpace(resp.Header.Get("ETag")), nil
}

// Head 探测同步根下的文件是否存在并读取其 ETag。
func (c *WebDAVClient) Head(ctx context.Context, subPath string) (etag string, exists bool, err error) {
	rel := c.syncRel(subPath)
	resp, err := c.do(ctx, http.MethodHead, rel, false, nil, nil)
	if err != nil {
		return "", false, fmt.Errorf("webdav HEAD %s 失败: %w", subPath, err)
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusOK:
		return strings.TrimSpace(resp.Header.Get("ETag")), true, nil
	case http.StatusNotFound:
		return "", false, nil
	default:
		return "", false, mapStatusErr("HEAD", subPath, resp.StatusCode, nil)
	}
}

// Put 上传文件到同步根下；若 ifMatch 非空则附带 If-Match 乐观锁请求头。
func (c *WebDAVClient) Put(ctx context.Context, subPath string, data []byte, contentType string, ifMatch string) (string, error) {
	rel := c.syncRel(subPath)
	hdr := http.Header{}
	if contentType != "" {
		hdr.Set("Content-Type", contentType)
	} else {
		hdr.Set("Content-Type", "application/octet-stream")
	}
	if strings.TrimSpace(ifMatch) != "" {
		hdr.Set("If-Match", strings.TrimSpace(ifMatch))
	}
	resp, err := c.do(ctx, http.MethodPut, rel, false, data, hdr)
	if err != nil {
		return "", fmt.Errorf("webdav PUT %s 失败: %w", subPath, err)
	}
	defer resp.Body.Close()
	body, _ := readCapped(resp.Body, 4096)
	switch resp.StatusCode {
	case http.StatusOK, http.StatusCreated, http.StatusNoContent:
		etag := strings.TrimSpace(resp.Header.Get("ETag"))
		if etag == "" {
			if he, ok, herr := c.Head(ctx, subPath); herr == nil && ok {
				etag = he
			}
		}
		return etag, nil
	default:
		return "", mapStatusErr("PUT", subPath, resp.StatusCode, body)
	}
}

// Delete 删除同步根下的文件（404 视为成功）。
func (c *WebDAVClient) Delete(ctx context.Context, subPath string) error {
	rel := c.syncRel(subPath)
	resp, err := c.do(ctx, http.MethodDelete, rel, false, nil, nil)
	if err != nil {
		return fmt.Errorf("webdav DELETE %s 失败: %w", subPath, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound || (resp.StatusCode >= 200 && resp.StatusCode < 300) {
		return nil
	}
	body, _ := readCapped(resp.Body, 4096)
	return mapStatusErr("DELETE", subPath, resp.StatusCode, body)
}
