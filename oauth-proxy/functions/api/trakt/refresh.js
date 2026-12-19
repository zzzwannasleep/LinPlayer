// POST /api/trakt/refresh   body: { refresh_token }
// 用 refresh_token 换新令牌。注入 client_secret，并原样透传上游状态码。
// 客户端参数缺失或 JSON 非法时返回 422 + invalid_request，与上游 400/401 语义区分。

function jsonError(status, error, code, message) {
  return new Response(JSON.stringify({ error, code, message }), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

export async function onRequestPost({ env, request }) {
  if (!env.TRAKT_CLIENT_ID || !env.TRAKT_CLIENT_SECRET) {
    return jsonError(500, 'server_misconfigured', 'MISSING_TRAKT_CONFIG', '代理服务缺少 Trakt 凭据配置');
  }

  let input;
  try {
    input = await request.json();
  } catch {
    return jsonError(422, 'invalid_request', 'INVALID_JSON', '请求体必须是有效的 JSON 对象');
  }
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    return jsonError(422, 'invalid_request', 'INVALID_JSON', '请求体必须是有效的 JSON 对象');
  }

  const refreshToken = typeof input.refresh_token === 'string' ? input.refresh_token.trim() : '';
  if (!refreshToken) {
    return jsonError(422, 'invalid_request', 'MISSING_REFRESH_TOKEN', '缺少有效的 refresh_token 参数');
  }

  let upstream;
  try {
    upstream = await fetch('https://auth.trakt.tv/oauth/token', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'User-Agent': 'LinPlayer/2.0',
        'trakt-api-version': '2',
        'trakt-api-key': env.TRAKT_CLIENT_ID,
      },
      body: JSON.stringify({
        refresh_token: refreshToken,
        client_id: env.TRAKT_CLIENT_ID,
        client_secret: env.TRAKT_CLIENT_SECRET,
        redirect_uri: 'urn:ietf:wg:oauth:2.0:oob',
        grant_type: 'refresh_token',
      }),
    });
  } catch {
    return jsonError(502, 'upstream_error', 'UPSTREAM_UNREACHABLE', '无法连接 Trakt 认证服务');
  }

  const body = await upstream.text();
  const headers = {
    'Content-Type': upstream.headers.get('Content-Type') || 'application/json',
  };
  const retryAfter = upstream.headers.get('Retry-After');
  if (retryAfter) {
    headers['Retry-After'] = retryAfter;
  }
  return new Response(body, {
    status: upstream.status,
    headers,
  });
}
