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

	"linplayer/core/net/tlspolicy"
)

var (
	ebmlMagic       = []byte{0x1A, 0x45, 0xDF, 0xA3}
	mkvSegmentMagic = []byte{0x18, 0x53, 0x80, 0x67}
	mkvClusterMagic = []byte{0x1F, 0x43, 0xB6, 0x75}
	mkvCuesMagic    = []byte{0x1C, 0x53, 0xBB, 0x6B}
)

// extractSubtitleFromCachedMKVSpan 针对 Matroska（.mkv/.webm）本地只读缓存端点，
// 从 byte 0 提取 EBML/Tracks 头部，再拼接目标缓存区间 [spanStartRatio, spanEndRatio] 内
// 按 Cluster 边界对齐的字节流直接喂给 ffmpeg pipe:0，彻底绕开「无 Cues 索引时 -ss 遇 416 失败」的问题。
//
// startHintRatio > spanStartRatio 时会从该比例附近开始对齐 Cluster，避免大文件在续译时重复卡在 span 起点前 64MB。
func buildCachedMKVSpanStream(
	ctx context.Context,
	cachedURL string,
	spanStartRatio, spanEndRatio, startHintRatio float64,
) (mkvHeader []byte, clusterStream []byte, truncated bool, err error) {
	if spanEndRatio <= spanStartRatio {
		return nil, nil, false, fmt.Errorf("无效的缓存比例区间")
	}

	// 1. 拉取前 4MB（若头很大最多拉到 8MB）定位第一个 Cluster 之前的完整 MKV 头部
	headBuf, totalSize, err := fetchCachedRange(ctx, cachedURL, 0, 4*1024*1024-1)
	if err != nil || len(headBuf) < 64 || !bytes.HasPrefix(headBuf, ebmlMagic) {
		return nil, nil, false, fmt.Errorf("非 MKV 头或头部未缓存: %v", err)
	}
	firstClusterOff, ok := findMKVFirstClusterOffset(headBuf)
	if !ok && totalSize > int64(len(headBuf)) {
		headBuf2, _, err2 := fetchCachedRange(ctx, cachedURL, 0, 8*1024*1024-1)
		if err2 == nil && len(headBuf2) > len(headBuf) {
			headBuf = headBuf2
			firstClusterOff, ok = findMKVFirstClusterOffset(headBuf)
		}
	}
	if !ok || firstClusterOff <= 0 || firstClusterOff > len(headBuf) {
		return nil, nil, false, fmt.Errorf("未能定位 MKV 第一个 Cluster 边界")
	}
	mkvHeader = headBuf[:firstClusterOff]

	// 2. 拉取目标缓存区间对应的字节（若指定了 startHintRatio，则从推进位置附近起拉，防止单次窗口锁死在旧位置）
	if totalSize <= 0 {
		return nil, nil, false, fmt.Errorf("未知媒体总大小")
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
		return nil, nil, false, fmt.Errorf("目标缓存字节区间为空")
	}
	// 单次抽取最多拉取 96MB 已缓存数据，配合 startHintRatio 滑动推进，兼顾内存与覆盖范围
	const maxSpanBytes = 96 * 1024 * 1024
	if byteEnd-byteStart+1 > maxSpanBytes {
		byteEnd = byteStart + maxSpanBytes - 1
		truncated = true
	}

	spanData, _, err := fetchCachedRange(ctx, cachedURL, byteStart, byteEnd)
	if err != nil || len(spanData) < 32 {
		return nil, nil, false, fmt.Errorf("读取目标缓存区间失败: %v", err)
	}
	clusterOff, ok := findAlignedMKVCluster(spanData)
	if !ok {
		return nil, nil, false, fmt.Errorf("目标缓存区间内未对齐到有效 MKV Cluster")
	}
	return mkvHeader, spanData[clusterOff:], truncated, nil
}

func extractSubtitleFromCachedMKVSpan(
	ctx context.Context,
	ffmpegBin, cachedURL string,
	ffIndex int64,
	subOrder int,
	outFmt string,
	spanStartRatio, spanEndRatio, startHintRatio float64,
) (string, bool, error) {
	mkvHeader, clusterStream, truncated, err := buildCachedMKVSpanStream(ctx, cachedURL, spanStartRatio, spanEndRatio, startHintRatio)
	if err != nil {
		return "", false, err
	}

	// 3. 通过 pipe:0 将 [MKV Header] + [Aligned Clusters] 喂给 FFmpeg，零 seek、保留原时间戳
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

	pr, pw := io.Pipe()
	cmd.Stdin = pr
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr

	if err := cmd.Start(); err != nil {
		_ = pr.Close()
		_ = pw.Close()
		return "", false, err
	}

	go func() {
		_, _ = pw.Write(mkvHeader)
		_, _ = pw.Write(clusterStream)
		_ = pw.Close()
	}()

	waitErr := cmd.Wait()
	out := strings.TrimSpace(stdout.String())
	if out != "" {
		return out, truncated, nil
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
	mkvHeader, clusterStream, _, err := buildCachedMKVSpanStream(ctx, cachedURL, spanStartRatio, spanEndRatio, startHintRatio)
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
	pr, pw := io.Pipe()
	cmd.Stdin = pr
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		_ = pr.Close()
		_ = pw.Close()
		return err
	}
	go func() {
		_, _ = pw.Write(mkvHeader)
		_, _ = pw.Write(clusterStream)
		_ = pw.Close()
	}()
	if err := cmd.Wait(); err != nil {
		return fmt.Errorf("ffmpeg 缓存音频切片失败: %v (%s)", err, strings.TrimSpace(stderr.String()))
	}
	if st, err := os.Stat(outWav); err != nil || st.Size() < 1024 {
		return fmt.Errorf("缓存音频切片为空")
	}
	return nil
}

// fetchCachedRange 从只读缓存端点按字节区间拉取数据，并在首包返回 totalSize。
// 若单次请求被缓存分片截断（返回小于请求尾部的 206），会继续按已读偏移续拉直到 byteEnd 或遇 416 为止。
func fetchCachedRange(ctx context.Context, u string, start, end int64) ([]byte, int64, error) {
	reqCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()

	client := &http.Client{Timeout: 15 * time.Second, Transport: tlspolicy.Transport()}
	var buf bytes.Buffer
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
		n, readErr := io.Copy(&buf, resp.Body)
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
