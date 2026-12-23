/**
 * Trakt / Bangumi 同步(SPEC 17.3,D125 D363 D365)。
 *
 * 账号连接与 token 刷新**在宿主**(用户只登一次),这里经 `trakt.request` /
 * `bangumi.request` 借用 —— 插件拿不到 token。
 *
 * ☠ 同步是记账,播放是主线:**任何一条失败都不许打断看片**。
 *   上游挂了、网断了、没登录,统统只记日志与最近状态,不弹窗、不抛到宿主。
 */
import {
  definePlugin, h, Fragment, useState, useEffect, useSetting,
  trakt, ducklog, bangumi, events, settings, nav,
  View, Column, Row, Text, Button, Chip, ChipGroup, Divider, EmptyState, Switch,
} from '@linplayer/plugin-sdk'

import {
  scrobbleStart,
  scrobblePause,
  scrobbleStop,
  markBangumiEpisode,
  statusOf,
  pickNumber,
  readPlayerState,
  itemCacheKey,
  getLastSyncStatus,
  recordSyncStatus,
  type SyncStatusEntry,
} from './sync'

/** 详情页锚点块:显示这一部在两家的状态(SPEC 17.3 的第 2 层)。 */
function DetailStatus(props: { item?: any }) {
  const item = props.item || {}
  const [state, setState] = useState<any>({ loading: true })

  useEffect(() => {
    let live = true
    statusOf(item).then(
      (s) => { if (live) setState({ ...s, loading: false }) },
      (e) => { if (live) setState({ loading: false, error: String((e && e.message) || e) }) },
    )
    return () => { live = false }
  }, [item.id, item.source])

  if (state.loading) return <Text style={{ color: 'token:color.ink3' }}>同步状态查询中…</Text>
  if (state.error) return <Text style={{ color: 'token:color.ink3' }}>同步状态取不到:{state.error}</Text>
  if (!state.trakt && !state.bangumi && !state.traktError && !state.bangumiError) return null

  return (
    <Column style={{ gap: 4 }}>
      <Row style={{ gap: 10, align: 'center', paddingTop: 6, paddingBottom: 6 }}>
        {state.trakt ? <Chip label={'Trakt · ' + state.trakt} /> : null}
        {state.bangumi ? <Chip label={'Bangumi · ' + state.bangumi} /> : null}
        <Button title="管理" variant="ghost" onPress={() => nav.push('linplayer/sync:manage', { item })} />
      </Row>
      {state.traktError ? <Text style={{ color: 'token:color.ink3' }}>{state.traktError}</Text> : null}
      {state.bangumiError ? <Text style={{ color: 'token:color.ink3' }}>{state.bangumiError}</Text> : null}
    </Column>
  )
}

/** 设置分节:开关、连接状态与最近同步错误状态(不打断看片)。 */
function SettingsBlock() {
  const [on, setOn] = useSetting<boolean>('scrobble')
  const [who, setWho] = useState<any>({ loading: true })
  const [last, setLast] = useState<SyncStatusEntry | null>(() => getLastSyncStatus())

  useEffect(() => {
    let live = true
    Promise.all([
      trakt.request('GET', '/users/me').then(() => true, () => false),
      ducklog.request('GET', '/users/me?extended=full').then(() => true, () => false),
      bangumi.request('GET', '/v0/me').then(() => true, () => false),
    ]).then(([t, d, b]) => {
      if (live) {
        setWho({ trakt: t, ducklog: d, bangumi: b, loading: false })
        setLast(getLastSyncStatus())
      }
    })
    return () => { live = false }
  }, [])

  return (
    <Column style={{ gap: 6 }}>
      <Row style={{ align: 'center', gap: 10 }}>
        <Switch value={!!on} onChange={setOn} a11yLabel="播放时同步进度" />
        <Text>播放时同步进度</Text>
      </Row>
      {who.loading ? (
        <Text style={{ color: 'token:color.ink3' }}>查询已连接的账号…</Text>
      ) : (
        <Text style={{ color: 'token:color.ink3' }}>
          Trakt {who.trakt ? '已连接' : '未连接'} · Ducklog {who.ducklog ? '已连接' : '未连接'} · Bangumi {who.bangumi ? '已连接' : '未连接'}
          {who.trakt || who.ducklog || who.bangumi ? '' : ' —— 到设置里的账号页连一次'}
        </Text>
      )}
      {last ? (
        <Text style={{ color: 'token:color.ink3' }}>
          最近同步:{last.service} · {last.action} · {last.ok ? '成功' : '失败(' + (last.error || '未知错误') + ')'}
        </Text>
      ) : null}
    </Column>
  )
}

/** 收藏管理页(SPEC 17.3 的第 3 层):想看单、集数进度、标记看过。 */
function ManagePage(props: { params?: any }) {
  const item = (props.params && props.params.item) || {}
  const [rows, setRows] = useState<any[]>([])
  const [tab, setTab] = useState('bangumi')
  const [hint, setHint] = useState('')
  const [loadErr, setLoadErr] = useState('')
  const [reloadSeq, setReloadSeq] = useState(0)

  useEffect(() => {
    let live = true
    setLoadErr('')
    const path = tab === 'bangumi'
      ? '/v0/users/-/collections?subject_type=2&type=3&limit=50'
      : '/sync/watchlist/shows?page=1&limit=50'
    const req = tab === 'bangumi' ? bangumi.request('GET', path) : trakt.request('GET', path)
    req.then(
      (r: any) => {
        if (!live) return
        setRows(tab === 'bangumi' ? (r && r.data) || [] : r || [])
      },
      (e: any) => {
        if (!live) return
        const msg = String((e && e.message) || e)
        setRows([])
        setLoadErr(msg)
        setHint(msg)
      },
    )
    return () => { live = false }
  }, [tab, reloadSeq])

  return (
    <Column style={{ gap: 14 }}>
      <Text style={{ fontSize: 22, fontWeight: 'bold' }}>同步与收藏</Text>
      <ChipGroup>
        {['bangumi', 'trakt'].map((t) => (
          <Chip key={t} label={t === 'bangumi' ? 'Bangumi 在看' : 'Trakt 想看'} selected={t === tab} onPress={() => setTab(t)} />
        ))}
      </ChipGroup>
      {item && item.title ? (
        <Row style={{ gap: 10, align: 'center' }}>
          <Text style={{ grow: 1 }}>当前:{item.title}</Text>
          <Button
            title="标记看过"
            onPress={() => markWatched(item).then(
              (res) => {
                if (res.failed.length > 0) {
                  const okPart = res.ok.length > 0 ? '成功:' + res.ok.join('/') + '；' : ''
                  const failPart = '失败:' + res.failed.map((f) => f.service + '(' + f.error + ')').join('、')
                  setHint('部分已标记（' + okPart + failPart + '）')
                } else {
                  setHint('已标记（' + res.ok.join(' / ') + '）')
                }
              },
              (e: any) => setHint('标不上:' + ((e && e.message) || e)),
            )}
          />
        </Row>
      ) : null}
      {hint ? <Text style={{ color: 'token:color.ink2' }}>{hint}</Text> : null}
      {loadErr ? (
        <Row style={{ gap: 10, align: 'center' }}>
          <Button title="重试" variant="ghost" onPress={() => setReloadSeq((n) => n + 1)} />
        </Row>
      ) : null}
      <Divider />
      {rows.length === 0 ? (
        <EmptyState text="这一栏是空的(没连账号时也是空的)" />
      ) : (
        <Column>
          {rows.slice(0, 50).map((r: any, i: number) => (
            <View key={i} style={{ direction: 'row', justify: 'between', paddingTop: 6, paddingBottom: 6 }}>
              <Text style={{ grow: 1, maxLines: 1 }}>{titleOf(r)}</Text>
              <Text style={{ color: 'token:color.ink3' }}>{progressOf(r)}</Text>
            </View>
          ))}
        </Column>
      )}
    </Column>
  )
}

function titleOf(r: any): string {
  if (r.subject) return r.subject.name_cn || r.subject.name || String(r.subject.id)
  if (r.show) return r.show.title || ''
  return r.name || r.title || ''
}

function progressOf(r: any): string {
  if (typeof r.ep_status === 'number') return r.ep_status + ' 话'
  if (r.listed_at) return String(r.listed_at).slice(0, 10)
  return ''
}

interface MarkWatchedResult {
  ok: string[]
  failed: { service: string; error: string }[]
}

/** 标「看过」:两家各走各的,单集按 episodes 提交,部分失败如实返回不误报「已标记」。 */
async function markWatched(item: any): Promise<MarkWatchedResult> {
  const ids = item.externalIds || {}
  const jobs: { service: string; promise: Promise<any> }[] = []
  if (ids.bangumi) {
    jobs.push({
      service: 'Bangumi',
      promise: bangumi.request('POST', '/v0/users/-/collections/' + ids.bangumi, { type: 2 }),
    })
  }
  if (ids.imdb || ids.tmdb) {
    const picked = pickIds(ids)
    const body: any = item.kind === 'movie'
      ? { movies: [{ ids: picked }] }
      : item.kind === 'episode'
        ? { episodes: [{ ids: picked }] }
        : { shows: [{ ids: picked }] }
    jobs.push({
      service: 'Trakt',
      promise: trakt.request('POST', '/sync/history', body),
    })
  }
  if (jobs.length === 0) throw new Error('这一条没有 TMDB / IMDb / Bangumi id,对不上上游的条目')

  const rs = await Promise.allSettled(jobs.map((j) => j.promise))
  const ok: string[] = []
  const failed: { service: string; error: string }[] = []
  rs.forEach((r, idx) => {
    const svc = jobs[idx].service
    if (r.status === 'fulfilled') {
      ok.push(svc)
      recordSyncStatus({ service: svc.toLowerCase() as 'trakt' | 'bangumi', action: 'markWatched', itemTitle: item.title, ok: true })
    } else {
      const msg = String((r.reason && r.reason.message) || r.reason || '未知错误')
      failed.push({ service: svc, error: msg })
      recordSyncStatus({ service: svc.toLowerCase() as 'trakt' | 'bangumi', action: 'markWatched', itemTitle: item.title, ok: false, error: msg })
    }
  })

  if (ok.length === 0) {
    throw new Error(failed.map((f) => f.service + ':' + f.error).join('；') || '两家都没标上')
  }
  return { ok, failed }
}

function pickIds(ids: any) {
  const out: any = {}
  if (ids.imdb) out.imdb = ids.imdb
  if (ids.tmdb) out.tmdb = Number(ids.tmdb) || ids.tmdb
  return out
}

export default definePlugin({
  async activate(ctx) {
    /* 进度同步挂在播放事件上(SPEC 17.3 的第 1 层)。
       ☠ 不订阅 time-pos 逐帧算:那是每秒四次把插件叫醒,而 scrobble 只要
         「开始 / 暂停 / 停止」三个时刻。停止时的百分比优先用事件载荷,严格保留 0 秒。 */
    ctx.subscriptions.push(events.on('player.start', (np) => void scrobbleStart(np)))
    ctx.subscriptions.push(events.on('player.pause', (np) => void scrobblePause(np)))
    ctx.subscriptions.push(events.on('player.resume', (np) => void scrobbleStart(np)))
    ctx.subscriptions.push(events.on('player.end', (np) => void onEnd(np)))
    ctx.subscriptions.push(events.on('player.episodeChange', (np) => void scrobbleStart(np)))
  },

  pages: { manage: ManagePage },
  blocks: { detailStatus: DetailStatus, settingsBlock: SettingsBlock },
})

const END_DEDUP_MS = 3000
let lastEndKey = ''
let lastEndAt = 0

async function onEnd(np: any) {
  const item = (np && np.item) || {}
  const key = itemCacheKey(item)
  const now = Date.now()
  if (key && key === lastEndKey && now - lastEndAt < END_DEDUP_MS) {
    return
  }
  if (key) {
    lastEndKey = key
    lastEndAt = now
  }

  await scrobbleStop(np)
  const pct = percentOf(np)
  const threshold = pickNumber(Number(settings.get('threshold')), 80) || 80
  if (pct >= threshold) await markBangumiEpisode(np)
}

function percentOf(np: any): number {
  const st = readPlayerState()
  const d = pickNumber(np && np.durationSec, st && st.duration)
  const p = pickNumber(np && np.positionSec, st && st.position)
  return d > 0 ? Math.round((p / d) * 100) : 0
}
