package clouddrive

import (
	"bytes"
	"encoding/base64"
	"fmt"
	"image"
	"image/color"
	"image/png"
)

// EncodeQRPNGBase64 encodes text into a scannable ISO/IEC 18004 QR Code (EC Level L, Byte mode)
// rendered as a PNG image and returned as a raw base64 string (no data: prefix).
func EncodeQRPNGBase64(text string, scale int) (string, error) {
	pngBytes, err := EncodeQRPNG(text, scale)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(pngBytes), nil
}

// EncodeQRPNG encodes text into a QR Code PNG image with a 4-module quiet zone.
func EncodeQRPNG(text string, scale int) ([]byte, error) {
	matrix, err := encodeQRMatrix([]byte(text))
	if err != nil {
		return nil, err
	}
	if scale <= 0 {
		scale = 6
	}
	const quiet = 4
	n := len(matrix)
	imgSize := (n + 2*quiet) * scale
	img := image.NewGray(image.Rect(0, 0, imgSize, imgSize))

	// Fill white background.
	white := color.Gray{Y: 255}
	black := color.Gray{Y: 0}
	for i := range img.Pix {
		img.Pix[i] = white.Y
	}
	for y := 0; y < n; y++ {
		for x := 0; x < n; x++ {
			if matrix[y][x] {
				px := (x + quiet) * scale
				py := (y + quiet) * scale
				for dy := 0; dy < scale; dy++ {
					rowOff := (py+dy)*img.Stride + px
					for dx := 0; dx < scale; dx++ {
						img.Pix[rowOff+dx] = black.Y
					}
				}
			}
		}
	}

	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// ---------------------------------------------------------------------------
// Minimal ISO/IEC 18004 QR Code Encoder (Versions 1..15, EC Level L, Byte mode)
// ---------------------------------------------------------------------------

type qrVersionSpec struct {
	version    int
	totalData  int
	ecPerBlock int
	g1Blocks   int
	g1Data     int
	g2Blocks   int
	g2Data     int
	align      []int
}

var qrVersionsL = []qrVersionSpec{
	{1, 19, 7, 1, 19, 0, 0, nil},
	{2, 34, 10, 1, 34, 0, 0, []int{6, 18}},
	{3, 55, 15, 1, 55, 0, 0, []int{6, 22}},
	{4, 80, 20, 1, 80, 0, 0, []int{6, 26}},
	{5, 108, 26, 1, 108, 0, 0, []int{6, 30}},
	{6, 136, 18, 2, 68, 0, 0, []int{6, 34}},
	{7, 156, 20, 2, 78, 0, 0, []int{6, 22, 38}},
	{8, 194, 24, 2, 97, 0, 0, []int{6, 24, 42}},
	{9, 232, 30, 2, 116, 0, 0, []int{6, 26, 46}},
	{10, 274, 18, 2, 68, 2, 69, []int{6, 28, 50}},
	{11, 324, 20, 4, 81, 0, 0, []int{6, 30, 54}},
	{12, 370, 24, 2, 92, 2, 93, []int{6, 32, 58}},
	{13, 428, 26, 4, 107, 0, 0, []int{6, 34, 62}},
	{14, 461, 30, 3, 115, 1, 116, []int{6, 26, 46, 66}},
	{15, 523, 22, 5, 87, 1, 88, []int{6, 26, 48, 70}},
}

func selectQRVersion(dataLen int) (*qrVersionSpec, error) {
	for i := range qrVersionsL {
		v := &qrVersionsL[i]
		// Header: 4 bits mode + (8 or 16) bits length + 8*dataLen bits
		ccBits := 8
		if v.version >= 10 {
			ccBits = 16
		}
		neededBits := 4 + ccBits + dataLen*8
		if neededBits <= v.totalData*8 {
			return v, nil
		}
	}
	return nil, fmt.Errorf("qr payload too long (%d bytes)", dataLen)
}

func encodeQRMatrix(data []byte) ([][]bool, error) {
	spec, err := selectQRVersion(len(data))
	if err != nil {
		return nil, err
	}

	// Build bit stream: Byte mode (0100) + length + payload + terminator + pad bytes.
	bits := make([]bool, 0, spec.totalData*8)
	appendBits := func(val, count int) {
		for i := count - 1; i >= 0; i-- {
			bits = append(bits, ((val>>i)&1) != 0)
		}
	}
	appendBits(0b0100, 4)
	if spec.version >= 10 {
		appendBits(len(data), 16)
	} else {
		appendBits(len(data), 8)
	}
	for _, b := range data {
		appendBits(int(b), 8)
	}
	maxBits := spec.totalData * 8
	for i := 0; i < 4 && len(bits) < maxBits; i++ {
		bits = append(bits, false)
	}
	for len(bits)%8 != 0 {
		bits = append(bits, false)
	}
	codewords := make([]byte, 0, spec.totalData)
	for i := 0; i < len(bits); i += 8 {
		var b byte
		for j := 0; j < 8; j++ {
			if bits[i+j] {
				b |= 1 << (7 - j)
			}
		}
		codewords = append(codewords, b)
	}
	padBytes := []byte{0xEC, 0x11}
	for i := 0; len(codewords) < spec.totalData; i++ {
		codewords = append(codewords, padBytes[i%2])
	}

	// Split into blocks and compute Reed-Solomon EC codewords.
	totalBlocks := spec.g1Blocks + spec.g2Blocks
	dataBlocks := make([][]byte, 0, totalBlocks)
	ecBlocks := make([][]byte, 0, totalBlocks)
	off := 0
	for i := 0; i < spec.g1Blocks; i++ {
		blk := codewords[off : off+spec.g1Data]
		off += spec.g1Data
		dataBlocks = append(dataBlocks, blk)
		ecBlocks = append(ecBlocks, rsCompute(blk, spec.ecPerBlock))
	}
	for i := 0; i < spec.g2Blocks; i++ {
		blk := codewords[off : off+spec.g2Data]
		off += spec.g2Data
		dataBlocks = append(dataBlocks, blk)
		ecBlocks = append(ecBlocks, rsCompute(blk, spec.ecPerBlock))
	}

	// Interleave data and EC codewords.
	maxDataLen := spec.g1Data
	if spec.g2Data > maxDataLen {
		maxDataLen = spec.g2Data
	}
	finalCW := make([]byte, 0, spec.totalData+totalBlocks*spec.ecPerBlock)
	for i := 0; i < maxDataLen; i++ {
		for _, blk := range dataBlocks {
			if i < len(blk) {
				finalCW = append(finalCW, blk[i])
			}
		}
	}
	for i := 0; i < spec.ecPerBlock; i++ {
		for _, ec := range ecBlocks {
			finalCW = append(finalCW, ec[i])
		}
	}

	// Initialize matrix and function-module mask.
	size := spec.version*4 + 17
	modules := make([][]bool, size)
	isFunc := make([][]bool, size)
	for i := range modules {
		modules[i] = make([]bool, size)
		isFunc[i] = make([]bool, size)
	}
	setFunc := func(x, y int, dark bool) {
		modules[y][x] = dark
		isFunc[y][x] = true
	}

	// Timing patterns.
	for i := 0; i < size; i++ {
		setFunc(6, i, i%2 == 0)
		setFunc(i, 6, i%2 == 0)
	}

	// Finder patterns + separators.
	drawFinder := func(cx, cy int) {
		for dy := -4; dy <= 4; dy++ {
			for dx := -4; dx <= 4; dx++ {
				x, y := cx+dx, cy+dy
				if x < 0 || y < 0 || x >= size || y >= size {
					continue
				}
				dist := maxInt(absInt(dx), absInt(dy))
				dark := dist != 2 && dist != 4
				setFunc(x, y, dark)
			}
		}
	}
	drawFinder(3, 3)
	drawFinder(size-4, 3)
	drawFinder(3, size-4)

	// Alignment patterns.
	for i, cy := range spec.align {
		for j, cx := range spec.align {
			if (i == 0 && j == 0) || (i == 0 && j == len(spec.align)-1) || (i == len(spec.align)-1 && j == 0) {
				continue
			}
			for dy := -2; dy <= 2; dy++ {
				for dx := -2; dx <= 2; dx++ {
					dist := maxInt(absInt(dx), absInt(dy))
					setFunc(cx+dx, cy+dy, dist != 1)
				}
			}
		}
	}

	// Dark module + reserve format info areas.
	setFunc(8, size-8, true)
	for i := 0; i <= 8; i++ {
		if i != 6 {
			isFunc[8][i] = true
			isFunc[i][8] = true
		}
	}
	for i := 0; i < 8; i++ {
		isFunc[8][size-1-i] = true
		isFunc[size-1-i][8] = true
	}

	// Version info for Version >= 7.
	if spec.version >= 7 {
		vBits := qrVersionInfoBits(spec.version)
		for i := 0; i < 18; i++ {
			bit := ((vBits >> i) & 1) != 0
			a := size - 11 + i%3
			b := i / 3
			setFunc(a, b, bit)
			setFunc(b, a, bit)
		}
	}

	// Place data bits in zig-zag columns.
	bitIdx := 0
	totalBits := len(finalCW) * 8
	for right := size - 1; right >= 1; right -= 2 {
		if right == 6 {
			right = 5
		}
		upward := ((right + 1) & 2) == 0
		for vert := 0; vert < size; vert++ {
			y := vert
			if upward {
				y = size - 1 - vert
			}
			for j := 0; j < 2; j++ {
				x := right - j
				if !isFunc[y][x] {
					dark := false
					if bitIdx < totalBits {
						dark = ((finalCW[bitIdx>>3] >> (7 - (bitIdx & 7))) & 1) != 0
						bitIdx++
					}
					modules[y][x] = dark
				}
			}
		}
	}

	// Evaluate masks 0..7 and choose the lowest penalty mask.
	bestMask := 0
	bestPenalty := 1 << 30
	for mask := 0; mask < 8; mask++ {
		cand := applyQRMask(modules, isFunc, mask)
		writeFormatInfo(cand, mask)
		p := qrPenaltyScore(cand)
		if p < bestPenalty {
			bestPenalty = p
			bestMask = mask
		}
	}
	final := applyQRMask(modules, isFunc, bestMask)
	writeFormatInfo(final, bestMask)
	return final, nil
}

func applyQRMask(modules, isFunc [][]bool, mask int) [][]bool {
	n := len(modules)
	out := make([][]bool, n)
	for y := 0; y < n; y++ {
		out[y] = make([]bool, n)
		for x := 0; x < n; x++ {
			v := modules[y][x]
			if !isFunc[y][x] && qrMaskBit(mask, x, y) {
				v = !v
			}
			out[y][x] = v
		}
	}
	return out
}

func qrMaskBit(mask, x, y int) bool {
	switch mask {
	case 0:
		return (x+y)%2 == 0
	case 1:
		return y%2 == 0
	case 2:
		return x%3 == 0
	case 3:
		return (x+y)%3 == 0
	case 4:
		return (y/2+x/3)%2 == 0
	case 5:
		return (x*y)%2+(x*y)%3 == 0
	case 6:
		return ((x*y)%2+(x*y)%3)%2 == 0
	case 7:
		return ((x+y)%2+(x*y)%3)%2 == 0
	default:
		return false
	}
}

func writeFormatInfo(m [][]bool, mask int) {
	// EC Level L = 01 (bits 4..3), mask = bits 2..0
	data := (0b01 << 3) | (mask & 7)
	rem := data
	for i := 0; i < 10; i++ {
		rem = (rem << 1) ^ ((rem >> 9) * 0x537)
	}
	bits := ((data << 10) | rem) ^ 0x5412

	n := len(m)
	// First copy around top-left finder
	for i := 0; i <= 5; i++ {
		m[8][i] = ((bits >> (14 - i)) & 1) != 0
	}
	m[8][7] = ((bits >> 8) & 1) != 0
	m[8][8] = ((bits >> 7) & 1) != 0
	m[7][8] = ((bits >> 6) & 1) != 0
	for i := 0; i < 6; i++ {
		m[5-i][8] = ((bits >> (5 - i)) & 1) != 0
	}
	// Second copy around bottom-left and top-right finders
	for i := 0; i < 7; i++ {
		m[n-1-i][8] = ((bits >> (14 - i)) & 1) != 0
	}
	for i := 0; i < 8; i++ {
		m[8][n-8+i] = ((bits >> (7 - i)) & 1) != 0
	}
}

func qrVersionInfoBits(ver int) int {
	rem := ver
	for i := 0; i < 12; i++ {
		rem = (rem << 1) ^ ((rem >> 11) * 0x1F25)
	}
	return (ver << 12) | rem
}

func qrPenaltyScore(m [][]bool) int {
	n := len(m)
	score := 0
	// Adjacent modules in row/col having same color.
	for y := 0; y < n; y++ {
		runColor := m[y][0]
		runLen := 1
		for x := 1; x < n; x++ {
			if m[y][x] == runColor {
				runLen++
				if runLen == 5 {
					score += 3
				} else if runLen > 5 {
					score++
				}
			} else {
				runColor = m[y][x]
				runLen = 1
			}
		}
	}
	for x := 0; x < n; x++ {
		runColor := m[0][x]
		runLen := 1
		for y := 1; y < n; y++ {
			if m[y][x] == runColor {
				runLen++
				if runLen == 5 {
					score += 3
				} else if runLen > 5 {
					score++
				}
			} else {
				runColor = m[y][x]
				runLen = 1
			}
		}
	}
	// 2x2 blocks of same color.
	for y := 0; y < n-1; y++ {
		for x := 0; x < n-1; x++ {
			c := m[y][x]
			if c == m[y][x+1] && c == m[y+1][x] && c == m[y+1][x+1] {
				score += 3
			}
		}
	}
	// Dark module balance.
	dark := 0
	for y := 0; y < n; y++ {
		for x := 0; x < n; x++ {
			if m[y][x] {
				dark++
			}
		}
	}
	total := n * n
	k := absInt(dark*20-total*10) / total
	score += k * 10
	return score
}

// Reed-Solomon over GF(256) with primitive polynomial 0x11D.
func rsCompute(data []byte, degree int) []byte {
	gen := rsGenerator(degree)
	rem := make([]byte, degree)
	for _, b := range data {
		factor := b ^ rem[0]
		copy(rem, rem[1:])
		rem[degree-1] = 0
		for i := 0; i < degree; i++ {
			rem[i] ^= gfMul(gen[i], factor)
		}
	}
	return rem
}

func rsGenerator(degree int) []byte {
	res := make([]byte, degree)
	res[degree-1] = 1
	root := byte(1)
	for i := 0; i < degree; i++ {
		for j := 0; j < degree; j++ {
			res[j] = gfMul(res[j], root)
			if j+1 < degree {
				res[j] ^= res[j+1]
			}
		}
		root = gfMul(root, 0x02)
	}
	return res
}

func gfMul(x, y byte) byte {
	var z byte
	for i := 7; i >= 0; i-- {
		z = (z << 1) ^ ((z >> 7) * 0x1D)
		z ^= ((y >> i) & 1) * x
	}
	return z
}

func absInt(v int) int {
	if v < 0 {
		return -v
	}
	return v
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}
