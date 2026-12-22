package player

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"time"

	"linplayer/core/httpx"
)

var (
	ebmlMagic       = []byte{0x1A, 0x45, 0xDF, 0xA3}
	mkvSegmentMagic = []byte{0x18, 0x53, 0x80, 0x67}
	mkvClusterMagic = []byte{0x1F, 0x43, 0xB6, 0x75}
	mkvCuesMagic    = []byte{0x1C, 0x53, 0xBB, 0x6B}
)

// cachedMKVPlan 描述一次流式 MKV 抽取计划：只保留极小的 EBML/Tracks 头部切片
// 与已对齐的 Cluster 起始/结束字节偏移，实际主体数据通过 64KB 缓冲流式喂给 ffmpeg stdin，
// 避免把 96MB 媒体段一次性读入内存。
type cachedMKVPlan struct {
	mkvHeader    []byte
	alignedStart int64
	byteEnd      int64
	truncated    bool
}

// planCachedMKVSpanStream 针对 Matroska（.mkv/.webm）本地只读缓存端点，
// 从 byte 0 提取 EBML/Tracks 头部，再在目标缓存区间 [spanStartRatio, spanEndRatio] 内
// 流式探查第一个 Cluster 边界对齐偏移，彻底绕开「无 Cues 索引时 -ss 遇 416 失败」且将内存峰值压至 <512KB。
//
// startHintRatio > spanStartRatio 时会从该比例附近开始对齐 Cluster，避免大文件在续译时重复卡在 span 起点前 64MB。
func planCachedMKVSpanStream(
	ctx context.Context,
	cachedURL string,
	spanStartRatio, spanEndRatio, startHintRatio float64,
) (*cachedMKVPlan, error) {
	if spanEndRatio <= spanStartRatio {
		return nil, fmt.Errorf("无效的缓存比例区间")
	}

	// 1. 渐进探查 MKV 头部（256KB → 1MB → 4MB → 8MB），绝大多数片子首包 256KB 即可命中首个 Cluster
	var (
		mkvHeader       []byte
		firstClusterOff int
		totalSize       int64
	)
	for _, probeEnd := range []int64{256*1024 - 1, 1024*1024 - 1, 4*1024*1024 - 1, 8*1024*1024 - 1} {
		headBuf, tot, err := fetchCachedRange(ctx, cachedURL, 0, probeEnd)
		if tot > 0 {
			totalSize = tot
		}
		if err != nil || len(headBuf) < 64 || !bytes.HasPrefix(headBuf, ebmlMagic) {
			return nil, fmt.Errorf("非 MKV 头或头部未缓存: %v", err)
		}
		if off, ok := findMKVFirstClusterOffset(headBuf); ok && off > 0 && off <= len(headBuf) {
			firstClusterOff = off
			// 拷贝精确头部长度，让较大的探查切片立即被 GC 回收
			mkvHeader = append([]byte(nil), headBuf[:off]...)
			break
		}
		// 若已读到当前可用缓存尾部（未填满本次探查上限），扩大探查范围也不会有更多数据
		if int64(len(headBuf)) < probeEnd+1 || (totalSize > 0 && int64(len(headBuf)) >= totalSize) {
			break
		}
	}
	if len(mkvHeader) == 0 {
		return nil, fmt.Errorf("未能定位 MKV 第一个 Cluster 边界")
	}

	// 2. 计算目标缓存区间字节范围（若指定了 startHintRatio，则从推进位置附近起拉，防止单次窗口锁死在旧位置）
	if totalSize <= 0 {
		return nil, fmt.Errorf("未知媒体总大小")
	}
	effStartRatio := spanStartRatio
	if startHintRatio > effStartRatio && startHintRatio < spanEndRatio-0.002 {
		effStartRatio = startHintRatio
	}
	byteStart := int64(effStartRatio * float64(totalSize))
	if byteStart < int64(firstClusterOff) {
		byteStart = int64(firstClusterOff)
	}
	byteEnd := int64(spanEndRatio*float64(totalSize)) - 1
	if byteEnd <= byteStart {
		return nil, fmt.Errorf("目标缓存字节区间为空")
	}
	// 单次抽取最多流式处理 96MB 已缓存数据，配合 startHintRatio 滑动推进，兼顾耗时与覆盖范围
	const maxSpanBytes = 96 * 1024 * 1024
	truncated := false
	if byteEnd-byteStart+1 > maxSpanBytes {
		byteEnd = byteStart + maxSpanBytes - 1
		truncated = true
	}

	// 3. 以 256KB 滑动窗口定位第一个对齐的 MKV Cluster，绝不把整段 96MB 读入内存
	alignedStart, ok := findAlignedMKVClusterOffset(ctx, cachedURL, byteStart, byteEnd)
	if !ok {
		return nil, fmt.Errorf("目标缓存区间内未对齐到有效 MKV Cluster")
	}
	return &cachedMKVPlan{
		mkvHeader:    mkvHeader,
		alignedStart: alignedStart,
		byteEnd:      byteEnd,
		truncated:    truncated,
	}, nil
}

// findAlignedMKVClusterOffset 用 256KB 滑动窗口在 [byteStart, byteEnd] 内定位首个合法 MKV Cluster 绝对偏移。
func findAlignedMKVClusterOffset(ctx context.Context, cachedURL string, byteStart, byteEnd int64) (int64, bool) {
	const (
		probeChunk   = 256 * 1024
		probeOverlap = 32
	)
	scanPos := byteStart
	for scanPos+16 <= byteEnd {
		chunkEnd := scanPos + probeChunk - 1
		if chunkEnd > byteEnd {
			chunkEnd = byteEnd
		}
		probe, _, err := fetchCachedRange(ctx, cachedURL, scanPos, chunkEnd)
		if err != nil || len(probe) < 16 {
			return 0, false
		}
		if off, ok := findAlignedMKVClusterInChunk(ctx, cachedURL, probe, scanPos, byteEnd); ok {
			return scanPos + int64(off), true
		}
		// 若实际返回少于请求窗口，说明缓存到此为止（已遇 416），停止扫描
		if int64(len(probe)) < chunkEnd-scanPos+1 {
			break
		}
		step := int64(len(probe)) - probeOverlap
		if step <= 0 {
			break
		}
		scanPos += step
	}
	return 0, false
}

func findAlignedMKVClusterInChunk(
	ctx context.Context,
	cachedURL string,
	data []byte,
	baseOffset, byteEnd int64,
) (int, bool) {
	off := 0
	for off+16 < len(data) {
		idx := bytes.Index(data[off:], mkvClusterMagic)
		if idx < 0 {
			return 0, false
		}
		pos := off + idx
		_, size, hdrLen, ok := readEBMLIDAndSize(data, pos)
		if ok && size > 16 && size < 64*1024*1024 {
			nextLocal := pos + hdrLen + int(size)
			if nextLocal+4 <= len(data) {
				if bytes.Equal(data[nextLocal:nextLocal+4], mkvClusterMagic) ||
					bytes.Equal(data[nextLocal:nextLocal+4], mkvCuesMagic) {
					return pos, true
				}
			} else {
				absNext := baseOffset + int64(pos) + int64(hdrLen) + size
				if absNext+4 <= byteEnd+1 {
					// 单个 Cluster 跨越 256KB 窗口：用 4 字节微 Range 校验链式下一块魔数
					peek, _, err := fetchCachedRange(ctx, cachedURL, absNext, absNext+3)
					if err == nil && len(peek) == 4 {
						if bytes.Equal(peek, mkvClusterMagic) || bytes.Equal(peek, mkvCuesMagic) {
							return pos, true
						}
					} else if pos+hdrLen+8 < len(data) && data[pos+hdrLen] == 0xE7 {
						// 下一块超出实际已缓存边界（416），回退校验 Cluster Timestamp (0xE7) 子节点
						return pos, true
					}
				} else if pos+hdrLen+8 < len(data) && data[pos+hdrLen] == 0xE7 {
					// span 末尾最后一个未闭合 Cluster，校验紧随其后的子节点是否为 Cluster Timestamp (0xE7)
					return pos, true
				}
			}
		}
		off = pos + 4
	}
	return 0, false
}

// streamCachedRangeToWriter 用固定 64KB 缓冲将本地缓存字节区间 [start, end] 直接流式拷贝到 dst（如 ffmpeg stdin）。
func streamCachedRangeToWriter(ctx context.Context, dst io.Writer, u string, start, end int64) error {
	client := httpx.PreloadClient()
	buf := make([]byte, 64*1024)
	cur := start
	for cur <= end {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			return err
		}
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", cur, end))
		resp, err := client.Do(req)
		if err != nil {
			return err
		}
		if resp.StatusCode == http.StatusRequestedRangeNotSatisfiable {
			_ = resp.Body.Close()
			return nil
		}
		if resp.StatusCode != http.StatusPartialContent && resp.StatusCode != http.StatusOK {
			_ = resp.Body.Close()
			return fmt.Errorf("HTTP %d", resp.StatusCode)
		}
		remaining := end - cur + 1
		n, copyErr := io.CopyBuffer(dst, io.LimitReader(resp.Body, remaining), buf)
		_ = resp.Body.Close()
		if n <= 0 || copyErr != nil {
			return copyErr
		}
		cur += n
		if resp.StatusCode == http.StatusOK {
			return nil
		}
	}
	return nil
}

func extractSubtitleFromCachedMKVSpan(
	ctx context.Context,
	ffmpegBin, cachedURL string,
	ffIndex int64,
	subOrder int,
	outFmt string,
	spanStartRatio, spanEndRatio, startHintRatio float64,
) (string, bool, error) {
	plan, err := planCachedMKVSpanStream(ctx, cachedURL, spanStartRatio, spanEndRatio, startHintRatio)
	if err != nil {
		return "", false, err
	}

	// 3. 通过 pipe:0 流式将 [MKV Header] + [Aligned Clusters] 喂给 FFmpeg，零 seek、保留原时间戳
	runCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()

	mapSpec := "0:s:0"
	if ffIndex >= 0 {
		mapSpec = fmt.Sprintf("0:%d", ffIndex)
	} else if subOrder >= 0 {
		mapSpec = fmt.Sprintf("0:s:%d", subOrder)
	}
	muxFmt, codecArg := "srt", "srt"
	switch strings.ToLower(outFmt) {
	case "ass":
		muxFmt, codecArg = "ass", "ass"
	case "vtt":
		muxFmt, codecArg = "webvtt", "webvtt"
	}

	args := []string{
		"-nostdin", "-hide_banner", "-loglevel", "error",
		"-i", "pipe:0",
		"-copyts",
		"-map", mapSpec, "-vn", "-an", "-c:s", codecArg, "-f", muxFmt, "pipe:1",
	}
	cmd := exec.CommandContext(runCtx, ffmpegBin, args...)
	hideCmdWindow(cmd)

	stdinPipe, err := cmd.StdinPipe()
	if err != nil {
		return "", false, err
	}
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr

	if err := cmd.Start(); err != nil {
		_ = stdinPipe.Close()
		return "", false, err
	}

	feedDone := make(chan struct{})
	go func() {
		defer close(feedDone)
		defer stdinPipe.Close()
		if _, wErr := stdinPipe.Write(plan.mkvHeader); wErr != nil {
			return
		}
		_ = streamCachedRangeToWriter(runCtx, stdinPipe, cachedURL, plan.alignedStart, plan.byteEnd)
	}()

	waitErr := cmd.Wait()
	cancel()
	<-feedDone
	out := strings.TrimSpace(stdout.String())
	if out != "" {
		return out, plan.truncated, nil
	}
	if waitErr != nil {
		msg := strings.TrimSpace(stderr.String())
		if len(msg) > 240 {
			msg = msg[len(msg)-240:]
		}
		if msg != "" {
			return "", false, fmt.Errorf("%v (%s)", waitErr, msg)
		}
		return "", false, waitErr
	}
	return "", false, fmt.Errorf("目标缓存区间内未抽取出任何字幕内容")
}

// extractAudioFromCachedMKVSpan 从只读缓存 MKV 的中段区间抽取出 [startSec, startSec+durSec] 的 16kHz 单声道 WAV。
func extractAudioFromCachedMKVSpan(
	ctx context.Context,
	ffmpegBin, cachedURL string,
	spanStartRatio, spanEndRatio, startHintRatio float64,
	startSec, durSec float64,
	outWav string,
) error {
	plan, err := planCachedMKVSpanStream(ctx, cachedURL, spanStartRatio, spanEndRatio, startHintRatio)
	if err != nil {
		return err
	}
	runCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()

	args := []string{
		"-nostdin", "-y", "-hide_banner", "-loglevel", "error",
		"-i", "pipe:0",
		"-copyts",
		"-ss", strconv.FormatFloat(startSec, 'f', 3, 64),
		"-t", strconv.FormatFloat(durSec, 'f', 3, 64),
		"-vn", "-ar", "16000", "-ac", "1", "-f", "wav", outWav,
	}
	cmd := exec.CommandContext(runCtx, ffmpegBin, args...)
	hideCmdWindow(cmd)
	stdinPipe, err := cmd.StdinPipe()
	if err != nil {
		return err
	}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		_ = stdinPipe.Close()
		return err
	}
	feedDone := make(chan struct{})
	go func() {
		defer close(feedDone)
		defer stdinPipe.Close()
		if _, wErr := stdinPipe.Write(plan.mkvHeader); wErr != nil {
			return
		}
		_ = streamCachedRangeToWriter(runCtx, stdinPipe, cachedURL, plan.alignedStart, plan.byteEnd)
	}()
	waitErr := cmd.Wait()
	cancel()
	<-feedDone
	if waitErr != nil {
		return fmt.Errorf("ffmpeg 缓存音频切片失败: %v (%s)", waitErr, strings.TrimSpace(stderr.String()))
	}
	if st, err := os.Stat(outWav); err != nil || st.Size() < 1024 {
		return fmt.Errorf("缓存音频切片为空")
	}
	return nil
}

// fetchCachedRange 从只读缓存端点按小字节区间拉取探查数据，并在首包返回 totalSize。
// 若单次请求被缓存分片截断（返回小于请求尾部的 206），会继续按已读偏移续拉直到 end 或遇 416 为止。
func fetchCachedRange(ctx context.Context, u string, start, end int64) ([]byte, int64, error) {
	reqCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()

	client := httpx.PreloadClient()
	var buf bytes.Buffer
	copyBuf := make([]byte, 64*1024)
	cur := start
	var totalSize int64

	for cur <= end {
		req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, u, nil)
		if err != nil {
			return nil, totalSize, err
		}
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", cur, end))
		resp, err := client.Do(req)
		if err != nil {
			if buf.Len() > 0 {
				return buf.Bytes(), totalSize, nil
			}
			return nil, totalSize, err
		}
		if resp.StatusCode == http.StatusRequestedRangeNotSatisfiable {
			_ = resp.Body.Close()
			break
		}
		if resp.StatusCode != http.StatusPartialContent && resp.StatusCode != http.StatusOK {
			_ = resp.Body.Close()
			if buf.Len() > 0 {
				return buf.Bytes(), totalSize, nil
			}
			return nil, totalSize, fmt.Errorf("HTTP %d", resp.StatusCode)
		}
		if totalSize == 0 {
			if cr := resp.Header.Get("Content-Range"); cr != "" {
				if slash := strings.LastIndexByte(cr, '/'); slash >= 0 {
					if tot, err := strconv.ParseInt(strings.TrimSpace(cr[slash+1:]), 10, 64); err == nil {
						totalSize = tot
					}
				}
			}
			if totalSize == 0 && resp.ContentLength > 0 && resp.StatusCode == http.StatusOK {
				totalSize = resp.ContentLength
			}
		}
		remaining := end - cur + 1
		n, readErr := io.CopyBuffer(&buf, io.LimitReader(resp.Body, remaining), copyBuf)
		_ = resp.Body.Close()
		if n <= 0 || readErr != nil {
			break
		}
		cur += n
		if resp.StatusCode == http.StatusOK {
			break
		}
	}
	if buf.Len() == 0 {
		return nil, totalSize, fmt.Errorf("空响应")
	}
	return buf.Bytes(), totalSize, nil
}

// findMKVFirstClusterOffset 在 MKV 头部字节中按 EBML 顶层元素解析出第一个 Cluster 的起始偏移。
func findMKVFirstClusterOffset(data []byte) (int, bool) {
	if len(data) < 16 || !bytes.HasPrefix(data, ebmlMagic) {
		return 0, false
	}
	_, ebmlHdrLen, ok := readEBMLElementHeader(data, 0)
	if !ok {
		return 0, false
	}
	// 读取 EBML Header 的 size 以跳到 Segment
	_, ebmlSize, hdrLen, ok := readEBMLIDAndSize(data, 0)
	if !ok {
		return 0, false
	}
	pos := hdrLen + int(ebmlSize)
	if pos < ebmlHdrLen || pos+8 >= len(data) {
		return 0, false
	}
	if !bytes.HasPrefix(data[pos:], mkvSegmentMagic) {
		return 0, false
	}
	_, _, segHdrLen, ok := readEBMLIDAndSize(data, pos)
	if !ok {
		return 0, false
	}
	pos += segHdrLen
	for pos+4 < len(data) {
		id, size, elHdrLen, ok := readEBMLIDAndSize(data, pos)
		if !ok {
			break
		}
		if bytes.Equal(id, mkvClusterMagic) {
			return pos, true
		}
		if size <= 0 || size > int64(len(data)-pos-elHdrLen) {
			break
		}
		pos += elHdrLen + int(size)
	}
	return 0, false
}

// findAlignedMKVCluster 在任意中间缓存片段中搜索第一个可验证链式长度的 MKV Cluster 起点。
func findAlignedMKVCluster(data []byte) (int, bool) {
	off := 0
	for off+16 < len(data) {
		idx := bytes.Index(data[off:], mkvClusterMagic)
		if idx < 0 {
			return 0, false
		}
		pos := off + idx
		_, size, hdrLen, ok := readEBMLIDAndSize(data, pos)
		if ok && size > 16 && size < 64*1024*1024 {
			nextPos := pos + hdrLen + int(size)
			if nextPos+4 <= len(data) {
				if bytes.Equal(data[nextPos:nextPos+4], mkvClusterMagic) ||
					bytes.Equal(data[nextPos:nextPos+4], mkvCuesMagic) {
					return pos, true
				}
			} else if pos+hdrLen+8 < len(data) && data[pos+hdrLen] == 0xE7 {
				// 若 span 只剩最后一个未闭合 Cluster，校验紧随其后的子节点是否为 Cluster Timestamp (0xE7)
				return pos, true
			}
		}
		off = pos + 4
	}
	return 0, false
}

func readEBMLElementHeader(data []byte, pos int) ([]byte, int, bool) {
	id, _, hdrLen, ok := readEBMLIDAndSize(data, pos)
	return id, hdrLen, ok
}

func readEBMLIDAndSize(data []byte, pos int) (id []byte, size int64, hdrLen int, ok bool) {
	if pos >= len(data) {
		return nil, 0, 0, false
	}
	idLen := vintLen(data[pos])
	if idLen == 0 || pos+idLen >= len(data) {
		return nil, 0, 0, false
	}
	id = data[pos : pos+idLen]
	sizePos := pos + idLen
	sLen := vintLen(data[sizePos])
	if sLen == 0 || sizePos+sLen > len(data) {
		return nil, 0, 0, false
	}
	var val uint64
	mask := byte(0xFF >> uint(sLen))
	val = uint64(data[sizePos] & mask)
	for i := 1; i < sLen; i++ {
		val = (val << 8) | uint64(data[sizePos+i])
	}
	// unknown size (all 1s)
	allOnes := (uint64(1) << uint(7*sLen)) - 1
	if val == allOnes {
		return id, -1, idLen + sLen, true
	}
	return id, int64(val), idLen + sLen, true
}

func vintLen(b byte) int {
	for i := 0; i < 8; i++ {
		if b&(0x80>>uint(i)) != 0 {
			return i + 1
		}
	}
	return 0
}

func binarySearchSpanForTime(spans [][2]float64, dur, tStart, tEnd float64) (float64, float64, bool) {
	if len(spans) == 0 || dur <= 0 {
		return 0, 0, false
	}
	for _, sp := range spans {
		s := sp[0] * dur
		e := sp[1] * dur
		if tStart >= s-2 && tStart <= e+2 {
			return sp[0], sp[1], true
		}
		if tEnd > s && tStart < e {
			return sp[0], sp[1], true
		}
	}
	return 0, 0, false
}

// unused placeholder to keep encoding/binary import if needed later
var _ = binary.BigEndian
