package clouddrive

import "linplayer/core/clouddrive/drv"

// Re-export rate limiter and singleflight credential rotator types and constructors.
type (
	RateLimitConfig   = drv.RateLimitConfig
	RateLimiter       = drv.RateLimiter
	CredentialRotator = drv.CredentialRotator
	PersistFunc       = drv.PersistFunc
)

// NewRateLimiter constructs a per-account rate limiter with jitter and 429/405 circuit breaker.
func NewRateLimiter(cfg RateLimitConfig) *RateLimiter {
	return drv.NewRateLimiter(cfg)
}

// NewCredentialRotator constructs a singleflight credential rotator.
func NewCredentialRotator(persist PersistFunc) *CredentialRotator {
	return drv.NewCredentialRotator(persist)
}
