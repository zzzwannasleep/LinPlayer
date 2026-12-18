// POST /api/trakt/revoke   body: { token }
// 撤销 Trakt 令牌（退出登录时调用，帮免费用户释放社区应用连接名额）。注入 client_secret。
export async function onRequestPost({ env, request }) {
  const input = await request.json().catch(() => ({}));
  const token = input.token;
  if (!token) {
    return new Response(JSON.stringify({ error: 'token required' }), {
      status: 400,
      headers: { 'Content-Type': 'application/json' },
    });
  }
  const upstream = await fetch('https://auth.trakt.tv/oauth/revoke', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'User-Agent': 'Linplayer/1.0.0',
      'trakt-api-version': '2',
      'trakt-api-key': env.TRAKT_CLIENT_ID,
    },
    body: JSON.stringify({
      token,
      client_id: env.TRAKT_CLIENT_ID,
      client_secret: env.TRAKT_CLIENT_SECRET,
    }),
  });
  const body = await upstream.text();
  return new Response(body, {
    status: upstream.status,
    headers: { 'Content-Type': 'application/json' },
  });
}
