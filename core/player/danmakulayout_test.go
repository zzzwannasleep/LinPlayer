package player

import (
	"strings"
	"testing"
)

func testStyle() dmStyle {
	return dmStyle{
		Area: 1.0, Scale: 1.0, Opacity: 1.0, Speed: 1.0,
		TopLines: 10, BottomLines: 10,
	}
}

// 同一条轨道上,两条滚动弹幕**不许在屏幕上同时出现却撞在一起**。
//
// 这是分轨的全部意义。判据取「后一条进场时,前一条的尾巴必须已经进了画面」——
// 不满足就是屏幕上两行字叠在一起。
func TestRollLanesNeverCollide(t *testing.T) {
	in := make([]danmakuItem, 0, 200)
	for i := 0; i < 200; i++ {
		in = append(in, danmakuItem{
			Time: float64(i) * 0.05, Mode: 1, Count: 1,
			Text: strings.Repeat("弹", 8+i%20),
		})
	}
	s := testStyle()
	out := layout(in, s)
	if len(out) == 0 {
		t.Fatal("一条都没排上,分轨等于把弹幕全丢了")
	}
	roll := rollSeconds / s.Speed
	resX := float64(danmakuResX)
	last := map[int]danmakuItem{}
	for _, d := range out {
		prev, ok := last[d.lane]
		if ok {
			// 条件 1: 后一条进场时,前一条尾巴已进入画面且保持 >= rollMinGap 间距
			tailIn := prev.Time + (prev.w+rollMinGap)/(resX+prev.w)*roll
			if d.Time < tailIn-1e-9 {
				t.Fatalf("第 %d 轨进场撞了:前一条 %.3fs 尾巴+间距要到 %.3fs,后一条 %.3fs 就来了",
					d.lane, prev.Time, tailIn, d.Time)
			}
			// 条件 2: 前一条完全离开左边缘时,后一条头部仍距左边缘 >= rollMinGap(防长弹幕追尾短弹幕)
			noCatchup := prev.Time + (d.w+rollMinGap)/(resX+d.w)*roll
			if d.Time < noCatchup-1e-9 {
				t.Fatalf("第 %d 轨追尾撞了:后一条(宽 %.1f)在 %.3fs 进场会追上 %.3fs 的前一条(需 >= %.3fs)",
					d.lane, d.w, d.Time, prev.Time, noCatchup)
			}
		}
		last[d.lane] = d
	}
}

// 双条件防追尾专项校验:短弹幕之后紧跟一条很长的快弹幕,即便短弹幕尾巴已进画面,
// 也绝不能排到同一轨(否则长弹幕会在离开屏幕前撞穿短弹幕)。
func TestRollLanesPreventRearEndCollision(t *testing.T) {
	s := testStyle()
	shortItem := danmakuItem{Time: 0.0, Mode: 1, Count: 1, Text: "哈"}
	// 短弹幕宽度 = 40px, (40+48)/(1920+40)*8 ≈ 0.359s 尾巴+间距就已进画面;
	// 长弹幕(30 个汉字)宽度 = 1200px, 防追尾要求 t2 >= (1200+48)/(1920+1200)*8 = 3.20s。
	// 在 t = 1.0s 进场满足条件 1,但会追尾,必须换到另一轨。
	longItem := danmakuItem{Time: 1.0, Mode: 1, Count: 1, Text: strings.Repeat("长", 30)}
	out := layout([]danmakuItem{shortItem, longItem}, s)
	if len(out) != 2 {
		t.Fatalf("两条都该排上,实得 %d 条", len(out))
	}
	if out[0].lane == out[1].lane {
		t.Fatalf("长弹幕在 t=1.0s 进场会追尾短弹幕,不该排在同一轨 %d", out[0].lane)
	}
	// 等到 t = 3.25s(>= 3.20s)再进场时,两条全程间距 >= 48px,允许复用第 0 轨
	safeLong := danmakuItem{Time: 3.25, Mode: 1, Count: 1, Text: strings.Repeat("长", 30)}
	outSafe := layout([]danmakuItem{shortItem, safeLong}, s)
	if len(outSafe) != 2 || outSafe[0].lane != outSafe[1].lane {
		t.Fatalf("满足双条件防追尾后应能复用同轨,实得 %+v", outSafe)
	}
}

// 宽度估算与 font_size = 40 对齐:CJK 40、ASCII 22、加粗 ×1.08。
func TestTextWidthAlignedWithFontSize(t *testing.T) {
	if got := textWidth("弹幕", 1.0, false); got != 80.0 {
		t.Fatalf("2 个 CJK 字应为 80.0,实得 %.2f", got)
	}
	if got := textWidth("ab12", 1.0, false); got != 88.0 {
		t.Fatalf("4 个 ASCII 字应为 88.0,实得 %.2f", got)
	}
	if got := textWidth("弹a", 1.5, true); got < (62.0*1.08*1.5)-1e-6 || got > (62.0*1.08*1.5)+1e-6 {
		t.Fatalf("混合+缩放+加粗估算错误,实得 %.4f", got)
	}
}

// feedComment 透传上游去重的 Count,且 <=0 兜底为 1。
func TestDanmakuSetPreservesCount(t *testing.T) {
	n := danmakuSet([]feedComment{
		{Time: 1.0, Text: "草", Mode: 1, Color: 0xFFFFFF, Count: 5},
		{Time: 2.0, Text: "好", Mode: 1, Color: 0xFFFFFF, Count: 0},
		{Time: 3.0, Text: "赞", Mode: 1, Color: 0xFFFFFF, Count: -2},
	})
	if n != 3 {
		t.Fatalf("期望 3 条,实得 %d", n)
	}
	styMu.RLock()
	raw := append([]danmakuItem(nil), dmRaw...)
	styMu.RUnlock()
	if raw[0].Count != 5 || raw[1].Count != 1 || raw[2].Count != 1 {
		t.Fatalf("Count 透传/兜底错误: %+v", raw)
	}
}

// 显示范围调小 = 轨道数跟着少。四分之一屏时轨道号不许越过 1080*0.25/54。
func TestAreaLimitsRollLanes(t *testing.T) {
	// 密到一定挤满:间隔 0.02 秒,而一条长弹幕要 0.5 秒尾巴才进画面
	in := make([]danmakuItem, 0, 300)
	for i := 0; i < 300; i++ {
		in = append(in, danmakuItem{
			Time: float64(i) * 0.02, Mode: 1, Count: 1, Text: strings.Repeat("长", 20),
		})
	}
	s := testStyle()
	s.Area = 0.25
	max := 0
	for _, d := range layout(in, s) {
		if d.lane > max {
			max = d.lane
		}
	}
	want := int(float64(danmakuResY)*0.25/laneHeight) - 1 // = 4
	if max > want {
		t.Fatalf("四分之一屏该只有 %d..%d 轨,实得最大 %d 轨", 0, want, max)
	}
	if max == 0 {
		t.Fatal("只用了一条轨:范围限制生效过头了,弹幕会全挤在一行")
	}
}

// 置顶行数设成 0 = 这一类**一条都不显示**。
//
// ★ 这一条最容易写错成「回默认值 10」——0 在别的数值项上确实是「没设」,
//   但在行数上它是用户真会选的一档。
func TestZeroTopLinesDropsTopDanmaku(t *testing.T) {
	in := []danmakuItem{
		{Time: 1, Mode: 5, Count: 1, Text: "顶"},
		{Time: 2, Mode: 4, Count: 1, Text: "底"},
		{Time: 3, Mode: 1, Count: 1, Text: "滚"},
	}
	s := testStyle()
	s.TopLines = 0
	for _, d := range layout(in, s) {
		if d.Mode == 5 {
			t.Fatal("置顶行数是 0,顶部弹幕还是排上了")
		}
	}
	// 另外两类不许受连累
	kinds := map[int]bool{}
	for _, d := range layout(in, s) {
		kinds[d.Mode] = true
	}
	if !kinds[4] || !kinds[1] {
		t.Fatalf("关掉置顶把别的类型也带走了:实得 %v", kinds)
	}
}

// 合并重复弹幕:窗口内同文本同类型合成一条,带 xN。
func TestMergeSameCounts(t *testing.T) {
	in := []danmakuItem{
		{Time: 1.0, Mode: 1, Count: 1, Text: "草"},
		{Time: 2.0, Mode: 1, Count: 1, Text: "草"},
		{Time: 3.0, Mode: 1, Count: 1, Text: "草"},
		{Time: 30.0, Mode: 1, Count: 1, Text: "草"}, // 窗口外,自成一条
		{Time: 1.5, Mode: 5, Count: 1, Text: "草"}, // 类型不同,不合并
	}
	out := mergeSame(in, 10.0)
	if len(out) != 3 {
		t.Fatalf("该合成 3 条(窗口内的 3 条草 / 窗口外那条 / 顶部那条),实得 %d 条", len(out))
	}
	got := map[string]int{}
	for _, d := range out {
		got[displayText(d)]++
	}
	if got["草 ×3"] != 1 {
		t.Fatalf("没合出「草 ×3」,实得 %v", got)
	}
	if got["草"] != 2 {
		t.Fatalf("窗口外那条和顶部那条不该带次数,实得 %v", got)
	}
}

// 热力图归一化到峰值:最热那一格恰好是 1,其余都在 [0,1]。
func TestHeatmapNormalizes(t *testing.T) {
	styMu.Lock()
	dmRaw = []danmakuItem{
		{Time: 1}, {Time: 2}, // 前 10% 两条
		{Time: 55}, {Time: 56}, {Time: 57}, {Time: 58}, // 中间四条 = 峰
	}
	styMu.Unlock()
	h := danmakuHeatmap(10, 100)
	if len(h) != 10 {
		t.Fatalf("要 10 格,实得 %d 格", len(h))
	}
	peak := 0.0
	for _, v := range h {
		if v < 0 || v > 1 {
			t.Fatalf("密度越界:%v", h)
		}
		if v > peak {
			peak = v
		}
	}
	if peak != 1.0 {
		t.Fatalf("最热那一格该正好是 1,实得 %.3f(%v)", peak, h)
	}
	if h[5] != 1.0 {
		t.Fatalf("峰该落在第 5 格(55~60 秒),实得 %v", h)
	}
}

// 交给 UI 的那份必须**已经把设置折算进去**:缩放折进字号和行高,
// 速度折进滚动时长。不折的话两端各折一遍,而两边折法只要差一点点,
// 同一集弹幕在 PC 和手机上就排得不一样。
func TestLayoutReplyFoldsStyleIn(t *testing.T) {
	s := testStyle()
	s.Scale = 2.0
	s.Speed = 2.0
	s.Opacity = 0.5
	s.Bold = true
	styMu.Lock()
	sty = s
	styMu.Unlock()
	dmMu.Lock()
	dmItems = []danmakuItem{{Time: 1, Mode: 5, Count: 1, Text: "样", Color: 0xFF0000, w: 52, lane: 3}}
	dmMu.Unlock()

	r := danmakuLayoutReply()
	if got := r["font_size"].(float64); got != 80 {
		t.Fatalf("缩放 2× 该给 80 号字,实得 %v", got)
	}
	if got := r["lane_height"].(float64); got != laneHeight*2 {
		t.Fatalf("行高没跟着缩放走,实得 %v", got)
	}
	if got := r["roll_seconds"].(float64); got != rollSeconds/2 {
		t.Fatalf("速度 2× 该把滚动时长折半,实得 %v", got)
	}
	if r["opacity"].(float64) != 0.5 || r["bold"].(bool) != true {
		t.Fatalf("透明度 / 粗体没带出去:%v %v", r["opacity"], r["bold"])
	}
}

// 颜色**原样是 RGB** 交给 UI。
//
// ☠ 上一版走 ASS,那边的颜色是 BGR,于是核心层在出口处做了一次红蓝对调。
// 现在出口是两端的画笔(都吃 RGB),那次对调必须消失 —— 留着的表现是
// 红色弹幕变蓝,而白色灰色看不出来,能活很久。判据只能用纯红。
func TestLayoutReplyKeepsRgb(t *testing.T) {
	styMu.Lock()
	sty = testStyle()
	styMu.Unlock()
	dmMu.Lock()
	dmItems = []danmakuItem{{Time: 0, Mode: 5, Count: 1, Text: "红", Color: 0xFF0000, w: 26}}
	dmMu.Unlock()

	it := danmakuLayoutReply()["items"].([]map[string]any)
	if got := it[0]["c"].(uint32); got != 0xFF0000 {
		t.Fatalf("红色该原样是 0xFF0000,实得 %#06X", got)
	}
}
