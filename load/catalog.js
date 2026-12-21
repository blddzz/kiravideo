import http from 'k6/http'
import { check, sleep } from 'k6'

const baseUrl = (__ENV.LOAD_BASE_URL || 'http://127.0.0.1:8088').replace(/\/$/, '')
const videoId = __ENV.LOAD_VIDEO_ID
const maxP95 = Number(__ENV.LOAD_MAX_P95_MS || 1000)

export const options = {
  vus: Number(__ENV.LOAD_VUS || 5),
  duration: __ENV.LOAD_DURATION || '30s',
  thresholds: {
    checks: ['rate>0.99'],
    http_req_failed: ['rate<0.01'],
    http_req_duration: [`p(95)<${maxP95}`],
  },
}

export default function () {
  const catalog = http.get(`${baseUrl}/api/videos`, { tags: { name: 'GET /api/videos' } })
  check(catalog, {
    'catalog returns HTTP 200': (response) => response.status === 200,
    'catalog returns a video array': (response) => response.status === 200 && Array.isArray(response.json()),
  })

  if (videoId) {
    const detail = http.get(`${baseUrl}/api/videos/${encodeURIComponent(videoId)}`, {
      tags: { name: 'GET /api/videos/{id}' },
    })
    check(detail, { 'public video returns HTTP 200': (response) => response.status === 200 })
  }

  sleep(0.2)
}
