import http from 'k6/http'
import { check, sleep } from 'k6'
import { Rate } from 'k6/metrics'

const base = (__ENV.LOAD_BASE_URL || 'http://127.0.0.1:48080').replace(/\/$/, '')
const mode = __ENV.LOAD_MODE || 'mixed'
const rate = Number(__ENV.LOAD_RATE || 0)
const vus = Number(__ENV.LOAD_VUS || 10)
const duration = __ENV.LOAD_DURATION || '30s'
const think = Number(__ENV.LOAD_THINK_MS || 0) / 1000
const contentFailed = new Rate('content_failed')
const scenario = rate > 0
  ? { executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration,
    preAllocatedVUs: Number(__ENV.LOAD_PREALLOCATED_VUS || 100), maxVUs: Number(__ENV.LOAD_MAX_VUS || 800) }
  : { executor: 'constant-vus', vus, duration }

export const options = {
  scenarios: { capacity: scenario },
  discardResponseBodies: false,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    content_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<500', 'p(99)<1000'],
    ...Object.fromEntries((mode === 'mixed' ? ['catalog', 'detail', 'search'] : [mode])
      .map(name => [`http_req_duration{name:${name}}`, ['p(95)<500', 'p(99)<1000']])),
    ...(rate > 0 ? { dropped_iterations: ['count==0'] } : {}),
  },
}

export default function () {
  const roll = Math.random()
  const selected = mode === 'mixed' ? (roll < 0.6 ? 'catalog' : roll < 0.9 ? 'detail' : 'search') : mode
  let path
  let title
  if (selected === 'detail') {
    path = '/api/videos/10000'
    title = 'detail'
  } else if (selected === 'playback') {
    path = '/api/videos/10000/playback'
    title = 'playback'
  } else if (selected === 'search' || selected === 'search-miss') {
    const term = selected === 'search-miss' ? 'absentfixtureword' : 'fixture'
    path = `/api/videos?page=true&q=${term}&captions=true`
    title = selected
  } else {
    path = '/api/videos?page=true'
    title = 'catalog'
  }
  const response = http.get(base + path, { tags: { name: title }, timeout: '10s' })
  let valid = false
  if (response.status === 200) {
    try {
      const body = response.json()
      if (selected === 'playback') {
        valid = body.playlistUrl === '/api/videos/10000/hls/master.m3u8'
      } else if (selected === 'detail') {
        valid = body.id === 10000 && body.status === 'PUBLISHED'
      } else if (selected === 'search-miss') {
        valid = body.items.length === 0 && body.nextCursor === null
      } else {
        valid = body.items.length === 24 && body.items.every(video => video.status === 'PUBLISHED')
      }
    } catch {}
  }
  contentFailed.add(!valid)
  check(response, { 'response contains expected public videos': () => valid })
  if (think > 0) sleep(think)
}

export function handleSummary(data) {
  return {
    [`/results/${__ENV.LOAD_RUN || 'capacity'}.json`]: JSON.stringify(data, null, 2),
    stdout: JSON.stringify({
      mode, vus: rate ? null : vus, targetRps: rate || null, duration,
      requests: data.metrics.http_reqs.values.count,
      rps: data.metrics.http_reqs.values.rate,
      p95: data.metrics.http_req_duration.values['p(95)'],
      p99: data.metrics.http_req_duration.values['p(99)'],
      errors: data.metrics.http_req_failed.values.rate,
      contentErrors: data.metrics.content_failed.values.rate,
      dropped: data.metrics.dropped_iterations?.values.count || 0,
    }) + '\n',
  }
}
