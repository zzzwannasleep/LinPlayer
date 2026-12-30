package subtitles

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
)

const (
	maxBMPWidth  = 4096
	maxBMPHeight = 4096
)

// DecodeBMP 使用纯 Go 标准库解码 1bpp / 4bpp / 8bpp（调色板）及 24bpp / 32bpp 未压缩 BMP
// （支持正高度 bottom-up 与负高度 top-down，支持 BITMAPINFOHEADER 与 BITMAPCOREHEADER）。
func DecodeBMP(data []byte) (image.Image, error) {
	if len(data) < 26 {
		return nil, errors.New("bmp: data too short")
	}
	if data[0] != 'B' || data[1] != 'M' {
		return nil, errors.New("bmp: invalid signature")
	}
	pixelOffset := int(binary.LittleEndian.Uint32(data[10:14]))
	dibSize := int(binary.LittleEndian.Uint32(data[14:18]))
	if pixelOffset < 14+dibSize || pixelOffset > len(data) {
		return nil, errors.New("bmp: invalid pixel offset")
	}

	var (
		width       int
		height      int
		topDown     bool
		bpp         int
		compression uint32
		colorsUsed  int
		paletteOff  = 14 + dibSize
		paletteStep = 4
	)

	switch {
	case dibSize == 12:
		if len(data) < 26 {
			return nil, errors.New("bmp: truncated core header")
		}
		width = int(binary.LittleEndian.Uint16(data[18:20]))
		height = int(binary.LittleEndian.Uint16(data[20:22]))
		bpp = int(binary.LittleEndian.Uint16(data[24:26]))
		paletteStep = 3
	case dibSize >= 40:
		if len(data) < 54 {
			return nil, errors.New("bmp: truncated info header")
		}
		w := int32(binary.LittleEndian.Uint32(data[18:22]))
		h := int32(binary.LittleEndian.Uint32(data[22:26]))
		if h < 0 {
			topDown = true
			h = -h
		}
		width = int(w)
		height = int(h)
		bpp = int(binary.LittleEndian.Uint16(data[28:30]))
		compression = binary.LittleEndian.Uint32(data[30:34])
		colorsUsed = int(binary.LittleEndian.Uint32(data[46:50]))
	default:
		return nil, fmt.Errorf("bmp: unsupported DIB header size %d", dibSize)
	}

	if width <= 0 || height <= 0 || width > maxBMPWidth || height > maxBMPHeight {
		return nil, fmt.Errorf("bmp: invalid dimensions %dx%d", width, height)
	}
	if compression != 0 {
		return nil, fmt.Errorf("bmp: unsupported compression %d", compression)
	}

	var palette []color.RGBA
	if bpp <= 8 {
		numColors := colorsUsed
		if numColors == 0 {
			numColors = 1 << uint(bpp)
		}
		maxAvail := (pixelOffset - paletteOff) / paletteStep
		if numColors > maxAvail {
			numColors = maxAvail
		}
		if numColors <= 0 {
			return nil, errors.New("bmp: missing color palette")
		}
		palette = make([]color.RGBA, numColors)
		for i := 0; i < numColors; i++ {
			off := paletteOff + i*paletteStep
			palette[i] = color.RGBA{
				R: data[off+2],
				G: data[off+1],
				B: data[off],
				A: 0xff,
			}
		}
	}

	// 每行字节数按 4 字节对齐。
	rowStride := ((width*bpp + 31) / 32) * 4
	if pixelOffset+rowStride*height > len(data) {
		return nil, errors.New("bmp: truncated pixel data")
	}

	img := image.NewRGBA(image.Rect(0, 0, width, height))
	for row := 0; row < height; row++ {
		srcRow := row
		if !topDown {
			srcRow = height - 1 - row
		}
		rowStart := pixelOffset + srcRow*rowStride
		rowBytes := data[rowStart : rowStart+rowStride]

		switch bpp {
		case 1:
			for x := 0; x < width; x++ {
				b := rowBytes[x>>3]
				idx := int((b >> uint(7-(x&7))) & 1)
				if idx < len(palette) {
					img.SetRGBA(x, row, palette[idx])
				}
			}
		case 4:
			for x := 0; x < width; x++ {
				b := rowBytes[x>>1]
				var idx int
				if x&1 == 0 {
					idx = int((b >> 4) & 0x0f)
				} else {
					idx = int(b & 0x0f)
				}
				if idx < len(palette) {
					img.SetRGBA(x, row, palette[idx])
				}
			}
		case 8:
			for x := 0; x < width; x++ {
				idx := int(rowBytes[x])
				if idx < len(palette) {
					img.SetRGBA(x, row, palette[idx])
				}
			}
		case 24:
			for x := 0; x < width; x++ {
				off := x * 3
				img.SetRGBA(x, row, color.RGBA{
					R: rowBytes[off+2],
					G: rowBytes[off+1],
					B: rowBytes[off],
					A: 0xff,
				})
			}
		case 32:
			for x := 0; x < width; x++ {
				off := x * 4
				a := rowBytes[off+3]
				if a == 0 {
					a = 0xff
				}
				img.SetRGBA(x, row, color.RGBA{
					R: rowBytes[off+2],
					G: rowBytes[off+1],
					B: rowBytes[off],
					A: a,
				})
			}
		default:
			return nil, fmt.Errorf("bmp: unsupported bits per pixel %d", bpp)
		}
	}

	return img, nil
}

// BMPToPNGDataURI 将 BMP 原始字节解码并转为 PNG Data URI（data:image/png;base64,...）。
func BMPToPNGDataURI(bmpData []byte) (string, error) {
	img, err := DecodeBMP(bmpData)
	if err != nil {
		return "", err
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		return "", err
	}
	return "data:image/png;base64," + base64.StdEncoding.EncodeToString(buf.Bytes()), nil
}
