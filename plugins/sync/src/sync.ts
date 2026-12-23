/**
 * 同步这一半的纯逻辑(SPEC 17.3 的第 1 层与条目对应)。
 *
 * ☠ **播放中不弹窗打断看片**:同步是记账,播放是主线。把上报失败弹给用户,
 *   只会在网断的时候不停打断看片 —— 但不再静默吞掉:每一条都进 console，
 *   并记录最近状态到 `sync:lastStatus` / `sync:recentLogs` 供设置面板感知。
 */
import { trakt, ducklog, bangumi, player, storage, settings, servers } from '@linplayer/plugin-sdk'

export interface SyncStatusEntry {
  service: 'trakt' | 'ducklog' | 'bangumi' | 'sync'
  action: string
  itemTitle?: string
  ok: boolean
  error?: string
  at: number
}

const LAST_STATUS_KEY = 'sync:lastStatus'
const RECENT_LOGS_KEY = 'sync:recentLogs'
const MAX_RECENT_LOGS = 20

/** 严格数值选择器：保留合法的 0，不把 0 当成 falsy 回退到旧值。 */
export function pickNumber(primary: unknown, fallback: unknown): number {
  if (typeof primary === 'number' && Number.isFinite(primary) && primary >= 0) return primary
  if (typeof fallback === 'number' && Number.isFinite(fallback) && fallback >= 0) return fallback
  return 0
}

/** 安全读取播放器快照（避免外部内核或未起播时抛错打断同步流程）。 */
export function readPlayerState(): any {
  try {
    return player.state() as any
  } catch {
    return null
  }
}

/** 记录最近一次同步状态与滚动日志（绝不向外抛错）。 */
export function recordSyncStatus(entry: Omit<SyncStatusEntry, 'at'> & { at?: number }) {
  const full: SyncStatusEntry = {
    service: entry.service,
    action: entry.action,
    itemTitle: entry.itemTitle,
    ok: entry.ok,
    error: entry.error,
    at: entry.at ?? Date.now(),
  }
  try {
    storage.set(LAST_STATUS_KEY, full)
    const prev = storage.get(RECENT_LOGS_KEY)
    const list = Array.isArray(prev) ? prev.slice(0, MAX_RECENT_LOGS - 1) : []
    list.unshift(full)
    storage.set(RECENT_LOGS_KEY, list)
  } catch {
    // 存储异常也不得影响主线播放
  }
}

export function getLastSyncStatus(): SyncStatusEntry | null {
  try {
    const v = storage.get(LAST_STATUS_KEY)
    return v && typeof v === 'object' ? (v as SyncStatusEntry) : null
  } catch {
    return null
  }
}

export function getRecentSyncLogs(): SyncStatusEntry[] {
  try {
    const v = storage.get(RECENT_LOGS_KEY)
    return Array.isArray(v) ? (v as SyncStatusEntry[]) : []
  } catch {
    return []
  }
}

/** 生成条目记忆键：优先 item.id，缺失时回落标题+季集，避免退化为全局空键 'match:'/'bgm:'。 */
export function itemCacheKey(item: any): string | null {
  if (!item || typeof item !== 'object') return null
  if (item.id !== undefined && item.id !== null) {
    const id = String(item.id).trim()
    if (id) return id
  }
  const baseTitle = String(item.seriesName || item.title || '').trim()
  if (!baseTitle) return null
  const s = item.seasonNo !== undefined && item.seasonNo !== null ? String(item.seasonNo) : ''
  const e = item.episodeNo !== undefined && item.episodeNo !== null ? String(item.episodeNo) : ''
  return 'title:' + baseTitle + ':s' + s + ':e' + e
}

/** 条目对应:优先外部 id,没有再按记忆匹配(SPEC 17.3 末段)。 */
function idsOf(item: any): { kind: 'movie' | 'episode'; ids: any } | null {
  const ext = (item && item.externalIds) || {}
  const ids: any = {}
  if (ext.imdb) ids.imdb = ext.imdb
  if (ext.tmdb) ids.tmdb = Number(ext.tmdb) || ext.tmdb
  if (Object.keys(ids).length === 0) return null
  return { kind: item.kind === 'movie' ? 'movie' : 'episode', ids }
}

function rememberedMatch(item: any): any {
  const key = itemCacheKey(item)
  if (!key) return undefined
  return storage.get('match:' + key)
}

function rememberedBangumi(item: any): any {
  const key = itemCacheKey(item)
  if (!key) return undefined
  return storage.get('bgm:' + key)
}

export function remember(keyOrItem: any, value: any) {
  const key = typeof keyOrItem === 'string' ? keyOrItem.trim() : itemCacheKey(keyOrItem)
  if (!key) return
  storage.set('match:' + key, value)
}

export function rememberBangumi(keyOrItem: any, value: any) {
  const key = typeof keyOrItem === 'string' ? keyOrItem.trim() : itemCacheKey(keyOrItem)
  if (!key) return
  storage.set('bgm:' + key, value)
}

function enabled(): boolean {
  const v = settings.get('scrobble')
  return v === undefined ? true : !!v
}

/** 接入 manifest.json 声明的 servers 白名单设置项（留空 = 全部服务器）。 */
export function isServerAllowed(): boolean {
  const raw = settings.get('servers')
  if (typeof raw !== 'string') return true
  const allow = raw
    .split(/[,，]/)
    .map((s) => s.trim().toLowerCase())
    .filter(Boolean)
  if (allow.length === 0) return true
  let cur: any = null
  try {
    cur = servers.current()
  } catch {
    return true
  }
  if (!cur) return true
  const curName = String(cur.name || '').trim().toLowerCase()
  const curId = String(cur.id || '').trim().toLowerCase()
  return allow.some((entry) => entry === curName || entry === curId)
}

function errMsg(e: any): string {
  return String((e && e.message) || e || '未知错误')
}

function isNeedLogin(e: any): boolean {
  return !!(e && e.kind === 'needLogin')
}

function isNotFound(e: any): boolean {
  const kind = e && e.kind
  if (kind === 'notFound') return true
  const msg = errMsg(e)
  return /\b404\b/.test(msg)
}

async function scrobble(action: 'start' | 'pause' | 'stop', np: any) {
  if (!enabled()) return
  if (!isServerAllowed()) {
    console.log('scrobble 跳过:当前服务器不在 servers 白名单中')
    return
  }
  const item = (np && np.item) || {}
  const m = idsOf(item) || rememberedMatch(item)
  if (!m) {
    console.log('scrobble 跳过:这一条没有 TMDB / IMDb id,对不上 Trakt 的条目')
    return
  }
  // 进度优先用事件里带的(那是这一刻的真值);播放器状态是兜底。严格保留 0 秒!
  const st = readPlayerState()
  const d = pickNumber(np && np.durationSec, st && st.duration)
  const p = pickNumber(np && np.positionSec, st && st.position)
  const progress = d > 0 ? Math.min(100, Math.max(0, (p / d) * 100)) : 0
  const body: any = { progress }
  if (m.kind === 'movie') body.movie = { ids: m.ids }
  else body.episode = { ids: m.ids }
  const targets: Array<{ service: 'trakt' | 'ducklog'; client: { request: typeof trakt.request } }> = [
    { service: 'trakt', client: trakt },
    { service: 'ducklog', client: ducklog },
  ]
  await Promise.all(
    targets.map(async ({ service, client }) => {
      try {
        await client.request('POST', '/scrobble/' + action, body)
        recordSyncStatus({
          service,
          action: 'scrobble/' + action,
          itemTitle: item.title || item.seriesName,
          ok: true,
        })
      } catch (e: any) {
        if (isNeedLogin(e)) return
        const msg = errMsg(e)
        // 409 是服务端说「这条刚上报过」,不是错;其余记录最近状态供设置面板感知
        console.log(service + ' scrobble ' + action + ' 没成功:' + msg)
        if (!/\b409\b/.test(msg)) {
          recordSyncStatus({
            service,
            action: 'scrobble/' + action,
            itemTitle: item.title || item.seriesName,
            ok: false,
            error: msg,
          })
        }
      }
    }),
  )
}

export const scrobbleStart = (np: any) => scrobble('start', np)
export const scrobblePause = (np: any) => scrobble('pause', np)
export const scrobbleStop = (np: any) => scrobble('stop', np)

/**
 * Bangumi:播完达阈值时**先把条目设成「在看」再标单集**(SPEC 17.3 第 1 层)。
 *
 * ☠ 顺序不能反:没有收藏关系时直接标单集,Bangumi 回 404。
 * ☠ 先查询一次收藏状态:若已经是「看过」(type === 2)则不再降回「在看」(type === 3)。
 * ☠ 单集那条路径里 subject 那一位**必须是字面量 `-`**。
 */
export async function markBangumiEpisode(np: any) {
  if (!enabled()) return
  if (!isServerAllowed()) {
    console.log('Bangumi 标记跳过:当前服务器不在 servers 白名单中')
    return
  }
  const item = (np && np.item) || {}
  const subject = (item.externalIds && item.externalIds.bangumi) || rememberedBangumi(item)
  const episode = item.bangumiEpisodeId || (np && np.episodeId)
  if (!subject) return

  let skipSetWatching = false
  try {
    const cur: any = await bangumi.request('GET', '/v0/users/-/collections/' + subject)
    if (cur && (cur.type === 2 || cur.type === 3)) {
      skipSetWatching = true
    }
  } catch (e: any) {
    // 404 = 尚未收藏，继续设在看；其余错误也继续尝试以免漏标
    if (!isNotFound(e)) {
      console.log('Bangumi 查询收藏状态没成功:' + errMsg(e))
    }
  }

  if (!skipSetWatching) {
    try {
      await bangumi.request('POST', '/v0/users/-/collections/' + subject, { type: 3 })
      recordSyncStatus({
        service: 'bangumi',
        action: 'setWatching',
        itemTitle: item.title || item.seriesName,
        ok: true,
      })
    } catch (e: any) {
      const msg = errMsg(e)
      console.log('Bangumi 设「在看」没成功:' + msg)
      recordSyncStatus({
        service: 'bangumi',
        action: 'setWatching',
        itemTitle: item.title || item.seriesName,
        ok: false,
        error: msg,
      })
    }
  }

  if (!episode) return
  try {
    await bangumi.request('PUT', '/v0/users/-/collections/-/episodes/' + episode, { type: 2 })
    recordSyncStatus({
      service: 'bangumi',
      action: 'markEpisode',
      itemTitle: item.title || item.seriesName,
      ok: true,
    })
  } catch (e: any) {
    const msg = errMsg(e)
    console.log('Bangumi 标单集没成功:' + msg)
    recordSyncStatus({
      service: 'bangumi',
      action: 'markEpisode',
      itemTitle: item.title || item.seriesName,
      ok: false,
      error: msg,
    })
  }
}

export interface StatusResult {
  trakt?: string
  bangumi?: string
  traktError?: string
  bangumiError?: string
}

/** 详情页要显示的两行状态。区分「在看 / 已看过 / 未看 / 未连接 / 网络错误」。 */
export async function statusOf(item: any): Promise<StatusResult> {
  const out: StatusResult = {}
  const ext = (item && item.externalIds) || {}
  if (ext.imdb || ext.tmdb) {
    let traktFailed = false
    try {
      const playbackPath = item.kind === 'movie'
        ? '/sync/playback/movies?limit=100'
        : '/sync/playback/episodes?limit=100'
      const playback: any = await trakt.request('GET', playbackPath)
      if (Array.isArray(playback)) {
        const hit = playback.find((x: any) => sameIds(x, ext))
        if (hit) {
          out.trakt = '看到 ' + Math.round(hit.progress || 0) + '%'
        }
      }
    } catch (e: any) {
      traktFailed = true
      if (!isNeedLogin(e)) {
        out.traktError = 'Trakt 状态查询失败:' + errMsg(e)
      }
    }

    if (!out.trakt && !traktFailed) {
      const watchedHit = await checkTraktWatched(item, ext)
      if (watchedHit === true) {
        out.trakt = '已看过'
      } else if (watchedHit === false) {
        out.trakt = '未看'
      }
      // watchedHit === null 说明查询已看历史出错，不误报「还没看过」
    }
  }
  if (ext.bangumi) {
    try {
      const r: any = await bangumi.request('GET', '/v0/users/-/collections/' + ext.bangumi)
      if (r && r.type === 2) {
        out.bangumi = '看过'
      } else if (r && r.type === 3) {
        out.bangumi = typeof r.ep_status === 'number' ? '在看 ' + r.ep_status + ' 话' : '在看'
      } else if (r && r.type === 1) {
        out.bangumi = '想看'
      } else if (r && r.type === 4) {
        out.bangumi = '搁置'
      } else if (r && r.type === 5) {
        out.bangumi = '抛弃'
      } else if (r && typeof r.ep_status === 'number') {
        out.bangumi = '在看 ' + r.ep_status + ' 话'
      }
    } catch (e: any) {
      if (isNotFound(e)) {
        out.bangumi = '未收藏'
      } else if (!isNeedLogin(e)) {
        out.bangumiError = 'Bangumi 状态查询失败:' + errMsg(e)
      }
    }
  }
  return out
}

async function checkTraktWatched(item: any, ext: any): Promise<boolean | null> {
  try {
    if (item.kind === 'movie') {
      const watched: any = await trakt.request('GET', '/sync/watched/movies')
      if (!Array.isArray(watched)) return null
      return watched.some((x: any) => sameIds(x, ext))
    }
    const watched: any = await trakt.request('GET', '/sync/watched/shows')
    if (!Array.isArray(watched)) return null
    return watched.some((x: any) => {
      if (sameIds(x, ext)) return true
      if (item.kind === 'episode' && Array.isArray(x && x.seasons)) {
        return x.seasons.some((s: any) =>
          Array.isArray(s && s.episodes) && s.episodes.some((ep: any) => {
            if (typeof item.seasonNo === 'number' && typeof item.episodeNo === 'number') {
              return s.number === item.seasonNo && ep.number === item.episodeNo && sameIds(x, ext)
            }
            return false
          }),
        )
      }
      return false
    })
  } catch (e: any) {
    if (!isNeedLogin(e)) {
      console.log('Trakt 已看状态查询失败:' + errMsg(e))
    }
    return null
  }
}

function sameIds(x: any, ext: any): boolean {
  const ids =
    (x && x.episode && x.episode.ids) ||
    (x && x.movie && x.movie.ids) ||
    (x && x.show && x.show.ids) ||
    (x && x.ids) ||
    {}
  if (ext.imdb && ids.imdb) return ids.imdb === ext.imdb
  if (ext.tmdb && ids.tmdb) return String(ids.tmdb) === String(ext.tmdb)
  return false
}
