package drv

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"net/http"
	"sync"
	"time"
)

// RateLimitConfig configures per-account throttling and circuit breaking.
type RateLimitConfig struct {
	MinDelay         time.Duration // minimum delay between requests
	MaxJitter        time.Duration // additional random jitter in [0, MaxJitter)
	MaxQPS           float64       // optional QPS cap (<=0 means disabled)
	CircuitThreshold int           // consecutive 429/405 responses to trip breaker (default 2)
	CircuitCooldown  time.Duration // how long the breaker stays open (default 60s)
}

type accountLimiter struct {
	mu           sync.Mutex
	lastReq      time.Time
	tokens       float64
	lastRefill   time.Time
	throttleHits int
	openUntil    time.Time
}

// RateLimiter enforces per-account min-delay + random jitter, QPS cap, and 429/405 circuit breaking.
type RateLimiter struct {
	cfg RateLimitConfig
	mu  sync.Mutex
	acc map[string]*accountLimiter
	now func() time.Time // injectable for tests
}

// NewRateLimiter creates a per-account RateLimiter with safe defaults.
func NewRateLimiter(cfg RateLimitConfig) *RateLimiter {
	if cfg.CircuitThreshold <= 0 {
		cfg.CircuitThreshold = 2
	}
	if cfg.CircuitCooldown <= 0 {
		cfg.CircuitCooldown = 60 * time.Second
	}
	return &RateLimiter{
		cfg: cfg,
		acc: map[string]*accountLimiter{},
		now: time.Now,
	}
}

// SetClock overrides the time source (used in unit tests).
func (rl *RateLimiter) SetClock(fn func() time.Time) {
	rl.mu.Lock()
	defer rl.mu.Unlock()
	if fn == nil {
		rl.now = time.Now
	} else {
		rl.now = fn
	}
}

func (rl *RateLimiter) get(serverID string) *accountLimiter {
	rl.mu.Lock()
	defer rl.mu.Unlock()
	al, ok := rl.acc[serverID]
	if !ok {
		al = &accountLimiter{tokens: 1, lastRefill: rl.now()}
		rl.acc[serverID] = al
	}
	return al
}

// Wait blocks until the request is permitted for serverID, or returns ErrCircuitOpen / ctx.Err().
func (rl *RateLimiter) Wait(ctx context.Context, serverID string) error {
	if rl == nil {
		return nil
	}
	al := rl.get(serverID)
	al.mu.Lock()
	now := rl.now()

	if !al.openUntil.IsZero() && now.Before(al.openUntil) {
		rem := al.openUntil.Sub(now)
		al.mu.Unlock()
		return fmt.Errorf("%w: cooldown %s remaining", ErrCircuitOpen, rem.Round(time.Second))
	}

	var wait time.Duration
	if !al.lastReq.IsZero() && rl.cfg.MinDelay > 0 {
		target := rl.cfg.MinDelay + randDuration(rl.cfg.MaxJitter)
		elapsed := now.Sub(al.lastReq)
		if elapsed < target {
			wait = target - elapsed
		}
	}

	if rl.cfg.MaxQPS > 0 {
		elapsedSec := now.Sub(al.lastRefill).Seconds()
		al.tokens += elapsedSec * rl.cfg.MaxQPS
		if al.tokens > 1.0 {
			al.tokens = 1.0
		}
		al.lastRefill = now
		if al.tokens < 1.0 {
			need := time.Duration(((1.0 - al.tokens) / rl.cfg.MaxQPS) * float64(time.Second))
			if need > wait {
				wait = need
			}
			al.tokens = 0
		} else {
			al.tokens -= 1.0
		}
	}

	al.lastReq = now.Add(wait)
	al.mu.Unlock()

	if wait <= 0 {
		return nil
	}
	t := time.NewTimer(wait)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// RecordStatus updates circuit breaker state based on upstream HTTP status code.
// Returns true if the circuit breaker is now tripped.
func (rl *RateLimiter) RecordStatus(serverID string, statusCode int) bool {
	if rl == nil {
		return false
	}
	al := rl.get(serverID)
	al.mu.Lock()
	defer al.mu.Unlock()

	if statusCode == http.StatusTooManyRequests || statusCode == http.StatusMethodNotAllowed {
		al.throttleHits++
		if al.throttleHits >= rl.cfg.CircuitThreshold {
			al.openUntil = rl.now().Add(rl.cfg.CircuitCooldown)
			return true
		}
		return false
	}
	if statusCode >= 200 && statusCode < 400 {
		al.throttleHits = 0
	}
	return false
}

// TripCircuit immediately opens the circuit breaker for serverID (e.g. on 115 risk control error code).
func (rl *RateLimiter) TripCircuit(serverID string) {
	if rl == nil {
		return
	}
	al := rl.get(serverID)
	al.mu.Lock()
	defer al.mu.Unlock()
	al.throttleHits = rl.cfg.CircuitThreshold
	al.openUntil = rl.now().Add(rl.cfg.CircuitCooldown)
}

// IsCircuitOpen reports whether the circuit breaker is currently open for serverID.
func (rl *RateLimiter) IsCircuitOpen(serverID string) bool {
	if rl == nil {
		return false
	}
	al := rl.get(serverID)
	al.mu.Lock()
	defer al.mu.Unlock()
	return !al.openUntil.IsZero() && rl.now().Before(al.openUntil)
}

// Reset clears throttle history and closes the circuit breaker for serverID.
func (rl *RateLimiter) Reset(serverID string) {
	if rl == nil {
		return
	}
	al := rl.get(serverID)
	al.mu.Lock()
	defer al.mu.Unlock()
	al.throttleHits = 0
	al.openUntil = time.Time{}
}

func randDuration(max time.Duration) time.Duration {
	if max <= 0 {
		return 0
	}
	var b [8]byte
	_, _ = rand.Read(b[:])
	n := binary.LittleEndian.Uint64(b[:])
	return time.Duration(n % uint64(max))
}

// ---------------------------------------------------------------------------
// Singleflight CredentialRotator
// ---------------------------------------------------------------------------

type refreshCall struct {
	wg      sync.WaitGroup
	updates map[string]string
	err     error
}

// PersistFunc is called atomically after a credential refresh succeeds to write
// updated Extra fields back to persistent config storage.
type PersistFunc func(serverID string, updates map[string]string) error

// CredentialRotator provides per-server_id singleflight locking for credential
// refreshes (preventing concurrent 401s from invalidating one-time refresh_tokens)
// and implements source.CredentialRotator.
type CredentialRotator struct {
	mu       sync.Mutex
	inflight map[string]*refreshCall
	pending  map[string]map[string]string
	persist  PersistFunc
}

// NewCredentialRotator creates a new singleflight credential rotator.
func NewCredentialRotator(persist PersistFunc) *CredentialRotator {
	return &CredentialRotator{
		inflight: map[string]*refreshCall{},
		pending:  map[string]map[string]string{},
		persist:  persist,
	}
}

// SetPersist sets or replaces the atomic persistence callback.
func (cr *CredentialRotator) SetPersist(fn PersistFunc) {
	cr.mu.Lock()
	defer cr.mu.Unlock()
	cr.persist = fn
}

// Refresh executes fn at most once concurrently for serverID.
// Other goroutines calling Refresh for the same serverID while a refresh is in flight
// wait for the first refresh to complete and receive its result.
func (cr *CredentialRotator) Refresh(serverID string, fn func() (map[string]string, error)) (map[string]string, error) {
	cr.mu.Lock()
	if call, ok := cr.inflight[serverID]; ok {
		cr.mu.Unlock()
		call.wg.Wait()
		return cloneMap(call.updates), call.err
	}
	call := &refreshCall{}
	call.wg.Add(1)
	cr.inflight[serverID] = call
	persistFn := cr.persist
	cr.mu.Unlock()

	updates, err := fn()
	if err == nil && len(updates) > 0 {
		cr.mu.Lock()
		if cr.pending[serverID] == nil {
			cr.pending[serverID] = map[string]string{}
		}
		for k, v := range updates {
			cr.pending[serverID][k] = v
		}
		cr.mu.Unlock()
		if persistFn != nil {
			_ = persistFn(serverID, cloneMap(updates))
		}
	}

	call.updates = updates
	call.err = err
	call.wg.Done()

	cr.mu.Lock()
	delete(cr.inflight, serverID)
	cr.mu.Unlock()

	return cloneMap(updates), err
}

// Record stores rotated credentials directly (e.g. when a driver refreshes inline)
// and invokes the persistence callback.
func (cr *CredentialRotator) Record(serverID string, updates map[string]string) {
	if len(updates) == 0 {
		return
	}
	cr.mu.Lock()
	if cr.pending[serverID] == nil {
		cr.pending[serverID] = map[string]string{}
	}
	for k, v := range updates {
		cr.pending[serverID][k] = v
	}
	persistFn := cr.persist
	cr.mu.Unlock()

	if persistFn != nil {
		_ = persistFn(serverID, cloneMap(updates))
	}
}

// TakeRotatedCredentials implements source.CredentialRotator.
func (cr *CredentialRotator) TakeRotatedCredentials(serverID string) map[string]string {
	cr.mu.Lock()
	defer cr.mu.Unlock()
	m := cr.pending[serverID]
	if len(m) == 0 {
		return nil
	}
	delete(cr.pending, serverID)
	return m
}

func cloneMap(in map[string]string) map[string]string {
	if in == nil {
		return nil
	}
	out := make(map[string]string, len(in))
	for k, v := range in {
		out[k] = v
	}
	return out
}
