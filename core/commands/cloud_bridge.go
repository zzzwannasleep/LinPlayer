package commands

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"linplayer/core/clouddrive"
	"linplayer/core/config"
	"linplayer/core/httpx"
	"linplayer/core/localmedia"
	"linplayer/core/net/localserve"
	"linplayer/core/source"
)

// cloudMediaFS 将 clouddrive.Driver 桥接为 localmedia.MediaFS，
// 让所有网盘零改动复用统一刮削引擎与 emby.Backend 媒体库视图。
type cloudMediaFS struct {
	drv clouddrive.Driver
}

func (f *cloudMediaFS) Kind() string {
	return string(f.drv.Kind())
}

func (f *cloudMediaFS) Capabilities() localmedia.FSCapabilities {
	meta := f.drv.Meta()
	return localmedia.FSCapabilities{
		IsRemote:         true,
		SupportsSubtitle: true,
		DefaultMinDelay:  meta.DefaultMinDelay,
		MaxSafeThreads:   meta.DefaultSafeThreads,
	}
}

func (f *cloudMediaFS) ProbeRoot(ctx context.Context, serverID, rootID string) error {
	_, srv, err := clouddrive.LoadAccountServer(serverID)
	if err != nil {
		return fmt.Errorf("%w: %v", localmedia.ErrRootOffline, err)
	}
	err = f.drv.ProbeRoot(ctx, httpx.Client(), srv, rootID)
	if err != nil {
		if errors.Is(err, clouddrive.ErrRootOffline) || errors.Is(err, clouddrive.ErrAuthExpired) {
			return fmt.Errorf("%w: %v", localmedia.ErrRootOffline, err)
		}
		return err
	}
	return nil
}

func (f *cloudMediaFS) ListDir(ctx context.Context, serverID, dirID string) ([]localmedia.FileNode, error) {
	_, srv, err := clouddrive.LoadAccountServer(serverID)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", localmedia.ErrRootOffline, err)
	}
	nodes, err := f.drv.ListDir(ctx, httpx.Client(), srv, dirID)
	if err != nil {
		if errors.Is(err, clouddrive.ErrRootOffline) || errors.Is(err, clouddrive.ErrAuthExpired) {
			return nil, fmt.Errorf("%w: %v", localmedia.ErrRootOffline, err)
		}
		return nil, err
	}
	out := make([]localmedia.FileNode, 0, len(nodes))
	for _, n := range nodes {
		out = append(out, localmedia.FileNode{
			ID:       n.ID,
			Name:     n.Name,
			RelPath:  n.RelPath,
			IsDir:    n.IsDir,
			Size:     n.Size,
			ModTime:  n.ModTime,
			ETag:     n.ETag,
			ParentID: n.ParentID,
		})
	}
	return out, nil
}

func (f *cloudMediaFS) ResolvePlay(ctx context.Context, serverID string, node localmedia.FileNode) (*source.ResolvedPlay, error) {
	_, srv, err := clouddrive.LoadAccountServer(serverID)
	if err != nil {
		return nil, err
	}
	return f.drv.ResolvePlay(ctx, httpx.Client(), srv, clouddrive.FileNode{
		ID:       node.ID,
		Name:     node.Name,
		RelPath:  node.RelPath,
		IsDir:    node.IsDir,
		Size:     node.Size,
		ModTime:  node.ModTime,
		ETag:     node.ETag,
		ParentID: node.ParentID,
	}, "")
}

func registerCloudMediaBridges() {
	for _, d := range clouddrive.AllDrivers() {
		localmedia.RegisterFS(&cloudMediaFS{drv: d})
		localmedia.RegisterBackendForKind(string(d.Kind()))
	}
}

func registerLocalImageRoots() {
	localserve.LocalImageRoots = func() []string {
		cfg := config.Current()
		if cfg == nil {
			return nil
		}
		var roots []string
		for _, acc := range cfg.AccountList {
			if acc.SourceKind() != "local" {
				continue
			}
			var src source.Server
			if raw := acc.RestValue("source"); len(raw) > 0 && json.Unmarshal(raw, &src) == nil {
				if p := strings.TrimSpace(src.BaseURL); p != "" {
					roots = append(roots, p)
					continue
				}
			}
			if p := strings.TrimSpace(acc.Server); p != "" && !strings.HasPrefix(p, "local://") {
				roots = append(roots, p)
			}
		}
		return roots
	}
}
