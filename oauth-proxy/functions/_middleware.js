// 全局中间件：为 /api/* 提供 CORS、轻量速率限制、共享密钥校验、请求体大小上限与统一错误响应。
//
// 说明：
// - LinPlayer 客户端直接发请求（非浏览器），CORS 主要用于浏览器/curl 调试。
// - LINPLAYER_PROXY_KEY 是「可选」的共享密钥：设置后，只有携带相同
//   X-LinPlayer-Key 头的请求才被放行，可挡掉大部分顺手刷你代理的脚本。
//   它本身也随客户端分发、可被提取，只是再加一道门槛，并非强鉴权。
// - 速率限制使用 isolate 内存固定窗口（best-effort），按 IP + 路由维度限流；
//   如需全局强一致限流，可配合 Cloudflare Rate Limiting 规则或 KV/Durable Objects。

const RATE_WINDOW_MS = 60 * 1000;
const DEFAULT_RATE_LIMIT = 60;
const MAX_RATE_BUCKETS = 2000;
const HARD_MAX_RATE_BUCKETS = 5000;

const ROUTE_RATE_LIMITS = {
  '/api/trakt/token': 30,
  '/api/trakt/device': 10,
  '/api/trakt/refresh': 15,
  '/api/trakt/revoke': 15,
  '/api/bangumi/token': 15,
  '/api/bangumi/refresh': 15,
  '/api/afdian/verify': 15,
  '/api/report': 5,
};

const DEFAULT_MAX_BODY_BYTES = 64 * 1024;
const OAUTH_MAX_BODY_BYTES = 16 * 1024;
const REPORT_MAX_BODY_BYTES = 1 << 20; // 与 /api/report 的 MAX_BYTES 保持一致

const rateBuckets = new Map();

function corsHeaders() {
  return {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, X-LinPlayer-Key',
    'Access-Control-Max-Age': '86400',
  };
}

function errorResponse(status, error, code, message, extraHeaders = {}) {
  return new Response(JSON.stringify({ error, code, message }), {
    status,
    headers: {
      'Content-Type': 'application/json',
      ...corsHeaders(),
      ...extraHeaders,
    },
  });
}

function normalizeRoute(pathname) {
  if (pathname.length > 1 && pathname.endsWith('/')) {
    return pathname.replace(/\/+$/, '');
  }
  return pathname;
}

function getClientIP(request) {
  const cfIP = request.headers.get('CF-Connecting-IP');
  if (cfIP) return cfIP.trim();
  const forwarded = request.headers.get('X-Forwarded-For');
  if (forwarded) {
    const first = forwarded.split(',')[0].trim();
    if (first) return first;
  }
  return 'unknown';
}

function getRateLimit(route) {
  return ROUTE_RATE_LIMITS[route] || DEFAULT_RATE_LIMIT;
}

function getMaxBodyBytes(route) {
  if (route === '/api/report') return REPORT_MAX_BODY_BYTES;
  if (
    route.startsWith('/api/trakt/') ||
    route.startsWith('/api/bangumi/') ||
    route.startsWith('/api/afdian/')
  ) {
    return OAUTH_MAX_BODY_BYTES;
  }
  return DEFAULT_MAX_BODY_BYTES;
}

function pruneRateBuckets(now) {
  if (rateBuckets.size <= MAX_RATE_BUCKETS) return;
  for (const [k, v] of rateBuckets) {
    if (now >= v.resetAt) {
      rateBuckets.delete(k);
    }
  }
  if (rateBuckets.size > HARD_MAX_RATE_BUCKETS) {
    const overflow = rateBuckets.size - HARD_MAX_RATE_BUCKETS;
    let removed = 0;
    for (const k of rateBuckets.keys()) {
      rateBuckets.delete(k);
      removed += 1;
      if (removed >= overflow) break;
    }
  }
}

function checkRateLimit(request, route, now = Date.now()) {
  pruneRateBuckets(now);
  const ip = getClientIP(request);
  const key = `${ip}:${route}`;
  const limit = getRateLimit(route);
  let bucket = rateBuckets.get(key);
  if (!bucket || now >= bucket.resetAt) {
    bucket = { count: 0, resetAt: now + RATE_WINDOW_MS };
    rateBuckets.set(key, bucket);
  }
  bucket.count += 1;
  if (bucket.count > limit) {
    const retryAfter = Math.max(1, Math.ceil((bucket.resetAt - now) / 1000));
    return { allowed: false, retryAfter };
  }
  return { allowed: true, retryAfter: 0 };
}

function timingSafeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.byteLength !== bb.byteLength) return false;
  let diff = 0;
  for (let i = 0; i < ab.byteLength; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

async function readBodyWithLimit(request, maxBytes) {
  const cl = request.headers.get('Content-Length');
  if (cl !== null && cl !== '') {
    const parsed = Number(cl);
    if (!Number.isFinite(parsed) || parsed < 0) {
      return {
        ok: false,
        response: errorResponse(400, 'invalid_body', 'INVALID_CONTENT_LENGTH', '无效的 Content-Length 请求头'),
      };
    }
    if (parsed > maxBytes) {
      return {
        ok: false,
        response: errorResponse(
          413,
          'payload_too_large',
          'PAYLOAD_TOO_LARGE',
          `请求体超过允许上限（${maxBytes} 字节）`,
        ),
      };
    }
  }

  if (!request.body) {
    return { ok: true, request };
  }

  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        return {
          ok: false,
          response: errorResponse(
            413,
            'payload_too_large',
            'PAYLOAD_TOO_LARGE',
            `请求体超过允许上限（${maxBytes} 字节）`,
          ),
        };
      }
      chunks.push(value);
    }
  } catch {
    return {
      ok: false,
      response: errorResponse(400, 'invalid_body', 'INVALID_BODY', '请求体读取失败'),
    };
  }

  const body = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    body.set(chunk, offset);
    offset += chunk.byteLength;
  }
  const headers = new Headers(request.headers);
  headers.set('Content-Length', String(total));
  const rebuilt = new Request(request.url, {
    method: request.method,
    headers,
    body,
  });
  return { ok: true, request: rebuilt };
}

export async function onRequest(context) {
  const { request, env, next } = context;
  const url = new URL(request.url);
  const route = normalizeRoute(url.pathname);

  if (request.method === 'OPTIONS') {
    return new Response(null, { status: 204, headers: corsHeaders() });
  }

  let nextRequest = request;
  if (route.startsWith('/api/')) {
    const rl = checkRateLimit(request, route);
    if (!rl.allowed) {
      return errorResponse(429, 'rate_limited', 'RATE_LIMITED', '请求过于频繁，请稍后重试', {
        'Retry-After': String(rl.retryAfter),
      });
    }

    const required = env.LINPLAYER_PROXY_KEY;
    if (required) {
      const got = request.headers.get('X-LinPlayer-Key') || '';
      if (!timingSafeEqual(got, required)) {
        return errorResponse(401, 'unauthorized', 'UNAUTHORIZED', '缺少或无效的代理访问密钥');
      }
    }

    if (request.method !== 'GET' && request.method !== 'HEAD') {
      const bodyCheck = await readBodyWithLimit(request, getMaxBodyBytes(route));
      if (!bodyCheck.ok) {
        return bodyCheck.response;
      }
      nextRequest = bodyCheck.request;
    }
  }

  let res;
  try {
    res = nextRequest === request ? await next() : await next(nextRequest);
  } catch {
    return errorResponse(500, 'internal_error', 'INTERNAL_ERROR', '代理服务内部错误');
  }
  const out = new Response(res.body, res);
  for (const [k, v] of Object.entries(corsHeaders())) {
    out.headers.set(k, v);
  }
  return out;
}
