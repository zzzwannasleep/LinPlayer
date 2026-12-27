package localmedia

import (
	"context"
	"errors"
	"math/rand"
	"sync"
	"sync/atomic"
	"time"
)

// ErrCircuitBroken 连续触发限流/风控达到熔断阈值后自动暂停本次扫描。
var ErrCircuitBroken = errors.New("localmedia: rate limit circuit breaker tripped")

// ErrRateLimited 供任务返回以通知调度器发生了 429 / 403 限流。
var ErrRateLimited = errors.New("localmedia: upstream rate limited")

const (
	MinScanThreads     = 2
	MaxScanThreads     = 12
	DefaultScanThreads = 2
	MaxAPIConcurrency  = 6
	CircuitBreakLimit  = 5
)

// ClampThreads 将用户配置的扫描线程数强钳在 2..12 之间。
func ClampThreads(n int) int {
	if n < MinScanThreads {
		return MinScanThreads
	}
	if n > MaxScanThreads {
		return MaxScanThreads
	}
	return n
}

// Scheduler 并发与风控调度器（SPEC §5）：
//   - 控制 ListDir 并发（2..12）与同源请求间隔抖动（远程网盘源）
//   - 控制 TMDB/AI 并发上限 min(threads, 6)
//   - 429/403 指数退避（1s -> 2s -> 4s -> 8s）+ 动态降并发至 1
//   - 连续 5 次触发限流自动熔断暂停并回调通知
type Scheduler struct {
	isRemote     bool
	minDelay     time.Duration
	maxThreads   int
	apiMax       int
	backoffBase  time.Duration // 默认 1s，测试可注入极短时间
	breakLimit   int           // 默认 5
	onTrip       func(reason string)

	mu                sync.Mutex
	effectiveThreads  int
	activeWorkers     int
	consecutiveLimits int
	tripped           bool
	lastRemoteReq     time.Time
	cond              *sync.Cond

	apiSem chan struct{}
	rng    *rand.Rand

	totalBackoffs atomic.Int64
}

// SchedulerOption 调度器可选参数。
type SchedulerOption func(*Scheduler)

// WithBackoffBase 自定义指数退避起始时长（默认 1s）。
func WithBackoffBase(d time.Duration) SchedulerOption {
	return func(s *Scheduler) {
		if d > 0 {
			s.backoffBase = d
		}
	}
}

// WithCircuitBreakLimit 自定义连续限流熔断阈值（默认 5）。
func WithCircuitBreakLimit(n int) SchedulerOption {
	return func(s *Scheduler) {
		if n > 0 {
			s.breakLimit = n
		}
	}
}

// WithCircuitTripCallback 设置熔断触发回调（可用于向前端推送提示）。
func WithCircuitTripCallback(fn func(reason string)) SchedulerOption {
	return func(s *Scheduler) {
		s.onTrip = fn
	}
}

// NewScheduler 创建调度器。
func NewScheduler(threads int, caps FSCapabilities, opts ...SchedulerOption) *Scheduler {
	t := ClampThreads(threads)
	if caps.MaxSafeThreads > 0 && t > caps.MaxSafeThreads {
		t = caps.MaxSafeThreads
	}
	if t < 1 {
		t = 1
	}
	apiMax := t
	if apiMax > MaxAPIConcurrency {
		apiMax = MaxAPIConcurrency
	}
	s := &Scheduler{
		isRemote:         caps.IsRemote,
		minDelay:         caps.DefaultMinDelay,
		maxThreads:       t,
		effectiveThreads: t,
		apiMax:           apiMax,
		backoffBase:      time.Second,
		breakLimit:       CircuitBreakLimit,
		apiSem:           make(chan struct{}, apiMax),
		rng:              rand.New(rand.NewSource(time.Now().UnixNano())),
	}
	for _, opt := range opts {
		if opt != nil {
			opt(s)
		}
	}
	s.cond = sync.NewCond(&s.mu)
	return s
}

// EffectiveThreads 返回当前生效的目录扫描并发度（限流时会被动态降至 1）。
func (s *Scheduler) EffectiveThreads() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.effectiveThreads
}

// APIConcurrency 返回 TMDB/AI 并发上限 min(threads, 6)。
func (s *Scheduler) APIConcurrency() int {
	return s.apiMax
}

// IsTripped 是否已触发熔断暂停。
func (s *Scheduler) IsTripped() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.tripped
}

// TotalBackoffs 返回累计退避次数（便于监控与单测断言）。
func (s *Scheduler) TotalBackoffs() int64 {
	return s.totalBackoffs.Load()
}

// DoFS 在目录扫描池中执行一次源操作（如 ListDir），自动处理同源限速抖动、429/403 退避与熔断。
func (s *Scheduler) DoFS(ctx context.Context, fn func(context.Context) error) error {
	if err := s.acquireFS(ctx); err != nil {
		return err
	}
	defer s.releaseFS()

	for attempt := 0; attempt < 4; attempt++ {
		if err := s.waitRemotePace(ctx); err != nil {
			return err
		}
		err := fn(ctx)
		if err == nil {
			s.recordSuccess()
			return nil
		}
		if !errors.Is(err, ErrRateLimited) {
			return err
		}
		delay, tripped := s.recordRateLimit(attempt)
		if tripped {
			return ErrCircuitBroken
		}
		s.totalBackoffs.Add(1)
		if err := sleepCtx(ctx, delay); err != nil {
			return err
		}
	}
	return ErrRateLimited
}

// DoAPI 在 TMDB/AI 并发槽（上限 min(threads, 6)）中执行一次外部 API 调用，带 429/403 指数退避。
func (s *Scheduler) DoAPI(ctx context.Context, fn func(context.Context) error) error {
	if s.IsTripped() {
		return ErrCircuitBroken
	}
	select {
	case s.apiSem <- struct{}{}:
		defer func() { <-s.apiSem }()
	case <-ctx.Done():
		return ctx.Err()
	}

	for attempt := 0; attempt < 4; attempt++ {
		if s.IsTripped() {
			return ErrCircuitBroken
		}
		err := fn(ctx)
		if err == nil {
			s.recordSuccess()
			return nil
		}
		if !errors.Is(err, ErrRateLimited) {
			return err
		}
		delay, tripped := s.recordRateLimit(attempt)
		if tripped {
			return ErrCircuitBroken
		}
		s.totalBackoffs.Add(1)
		if err := sleepCtx(ctx, delay); err != nil {
			return err
		}
	}
	return ErrRateLimited
}

func (s *Scheduler) acquireFS(ctx context.Context) error {
	// 用独立 goroutine 监听 ctx 取消，唤醒等待中的 cond
	done := make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
			s.mu.Lock()
			s.cond.Broadcast()
			s.mu.Unlock()
		case <-done:
		}
	}()
	defer close(done)

	s.mu.Lock()
	defer s.mu.Unlock()
	for {
		if s.tripped {
			return ErrCircuitBroken
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if s.activeWorkers < s.effectiveThreads {
			s.activeWorkers++
			return nil
		}
		s.cond.Wait()
	}
}

func (s *Scheduler) releaseFS() {
	s.mu.Lock()
	if s.activeWorkers > 0 {
		s.activeWorkers--
	}
	s.cond.Signal()
	s.mu.Unlock()
}

func (s *Scheduler) waitRemotePace(ctx context.Context) error {
	if !s.isRemote || s.minDelay <= 0 {
		return nil
	}
	s.mu.Lock()
	jitter := time.Duration(0)
	if s.minDelay > 0 {
		// 0 ~ 50% 随机抖动，避免机械固定节拍触发风控
		jitter = time.Duration(s.rng.Int63n(int64(s.minDelay/2) + 1))
	}
	target := s.lastRemoteReq.Add(s.minDelay + jitter)
	now := time.Now()
	var wait time.Duration
	if target.After(now) {
		wait = target.Sub(now)
		s.lastRemoteReq = target
	} else {
		s.lastRemoteReq = now
	}
	s.mu.Unlock()
	if wait > 0 {
		return sleepCtx(ctx, wait)
	}
	return nil
}

func (s *Scheduler) recordSuccess() {
	s.mu.Lock()
	s.consecutiveLimits = 0
	s.mu.Unlock()
}

func (s *Scheduler) recordRateLimit(attempt int) (time.Duration, bool) {
	s.mu.Lock()
	s.consecutiveLimits++
	// 远程源触发限流时动态降并发至 1
	if s.isRemote && s.effectiveThreads > 1 {
		s.effectiveThreads = 1
	}
	if s.consecutiveLimits >= s.breakLimit {
		wasTripped := s.tripped
		s.tripped = true
		cb := s.onTrip
		s.cond.Broadcast()
		s.mu.Unlock()
		if !wasTripped && cb != nil {
			cb("连续触发上游限流/风控，已自动熔断暂停扫描")
		}
		return 0, true
	}
	s.mu.Unlock()

	// 指数退避：1s -> 2s -> 4s -> 8s
	shift := attempt
	if shift > 3 {
		shift = 3
	}
	delay := s.backoffBase << shift
	return delay, false
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return ctx.Err()
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}
