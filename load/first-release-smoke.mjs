import assert from 'node:assert/strict'
import { createHash, randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { setTimeout as delay } from 'node:timers/promises'

const [filePath, base = 'http://127.0.0.1:8080', expectedHeights] = process.argv.slice(2)
assert(filePath, 'Usage: node load/first-release-smoke.mjs <multipart MP4> [API origin] [expected heights]')
const file = await readFile(filePath)
const sha256 = createHash('sha256').update(file).digest('hex')
const credentials = { username: 'smoke_' + randomUUID().slice(0, 8), password: randomUUID() }

class Browser {
  cookies = new Map()

  async request(method, path, status, body, signal) {
    const headers = new Headers()
    if (this.cookies.size) headers.set('Cookie', [...this.cookies].map(pair => pair.join('=')).join('; '))
    if (method !== 'GET' && this.cookies.has('XSRF-TOKEN')) {
      headers.set('X-XSRF-TOKEN', decodeURIComponent(this.cookies.get('XSRF-TOKEN')))
    }
    if (body !== undefined) headers.set('Content-Type', 'application/json')
    const response = await fetch(base + path, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body),
      signal: signal ?? AbortSignal.timeout(20_000),
    })
    for (const header of response.headers.getSetCookie()) {
      const pair = header.split(';', 1)[0]
      const index = pair.indexOf('=')
      const value = pair.slice(index + 1)
      if (value) this.cookies.set(pair.slice(0, index), value)
      else this.cookies.delete(pair.slice(0, index))
    }
    assert([status].flat().includes(response.status), method + ' ' + path + ' returned ' + response.status)
    return response
  }

  async login(register = false) {
    await this.request('GET', '/api/auth/me', 200)
    if (register) await this.request('POST', '/api/auth/register', 201, credentials)
    await this.request('POST', '/api/auth/login', 200, credentials)
    await this.request('GET', '/api/auth/me', 200)
  }
}

async function readEvent(browser, path) {
  const controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), 10_000)
  try {
    const response = await browser.request('GET', path, 200, undefined, controller.signal)
    assert(response.headers.get('content-type')?.startsWith('text/event-stream'))
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
    let buffered = ''
    while (true) {
      const { done, value } = await reader.read()
      assert(!done, 'SSE disconnected before initial snapshot')
      buffered += value
      const line = buffered.split('\n').find(line => line.startsWith('data:'))
      if (line && buffered.includes('\n\n')) return JSON.parse(line.slice(5))
    }
  } finally {
    clearTimeout(timeout)
    controller.abort()
  }
}

const owner = new Browser()
const guest = new Browser()
await owner.login(true)
const draft = await (await owner.request('POST', '/api/videos', 201, {
  title: 'KiraVideo smoke test', description: 'Generated test input',
})).json()
const video = '/api/videos/' + draft.id
let cleanUp = true

try {
  await guest.request('GET', video, 404)
  await guest.request('GET', video + '/events', 404)
  assert(Array.isArray((await readEvent(owner, video + '/events')).tasks))
  const upload = await (await owner.request('POST', video + '/uploads', 201, {
    requestKey: randomUUID(), fileSize: file.length, sha256,
  })).json()
  const parts = Math.ceil(file.length / upload.partSize)
  assert(parts >= 2, 'The sample must be larger than the configured part size')
  const session = '/api/uploads/' + upload.id
  const incomplete = await (await owner.request('POST', session + '/complete', 409)).json()
  assert.equal(incomplete.missingParts.length, parts)

  async function putPart(browser, partNumber) {
    const { url } = await (await browser.request('POST', session + '/parts/presign', 200, { partNumber })).json()
    const start = (partNumber - 1) * upload.partSize
    const response = await fetch(url, {
      method: 'PUT', body: file.subarray(start, start + upload.partSize), signal: AbortSignal.timeout(25_000),
    })
    assert.equal(response.status, 200)
  }

  await putPart(owner, 1)
  const resumed = new Browser()
  await resumed.login()
  assert.equal((await (await resumed.request('GET', session, 200)).json()).sha256, sha256)
  const uploaded = await (await resumed.request('GET', session + '/parts', 200)).json()
  assert.deepEqual(uploaded.parts.map(part => part.partNumber), [1])
  for (let part = 2; part <= parts; part++) await putPart(resumed, part)

  await Promise.all([owner, resumed].map(browser => browser.request('POST', session + '/complete', [200, 202])))
  assert.equal((await (await owner.request('GET', session, 200)).json()).status, 'COMPLETED')
  const end = Date.now() + 120_000
  let playback
  while (Date.now() < end) {
    const response = await owner.request('GET', video + '/playback', [200, 409])
    if (response.ok) {
      playback = await response.json()
      break
    }
    await delay(1000)
  }
  assert(playback, 'The Worker did not publish HLS before the deadline')
  await guest.request('GET', playback.playlistUrl, 404)
  const master = await (await owner.request('GET', playback.playlistUrl, 200)).text()
  const heights = [...master.matchAll(/RESOLUTION=\d+x(\d+)/g)].map(match => Number(match[1]))
  const variants = master.split('\n').filter(line => line.endsWith('.m3u8'))
  assert.deepEqual(variants, heights.length === 3 ? ['high.m3u8', 'mid.m3u8', 'low.m3u8'] : ['high.m3u8', 'low.m3u8'])
  assert.equal(variants.length, heights.length)
  assert(heights[0] <= 1080 && heights.every((height, index) => height > (heights[index + 1] ?? 0)))
  if (expectedHeights) assert.deepEqual(heights, expectedHeights.split(',').map(Number))

  await owner.request('POST', video + '/publish', 200)
  assert.equal((await readEvent(guest, video + '/events')).tasks, undefined)
  const signatures = []
  for (const name of variants) {
    const index = video + '/hls/' + name
    const playlist = await (await guest.request('GET', index, 200)).text()
    const url = playlist.split('\n').find(line => line.startsWith('http'))
    assert(url, 'Playlist has no signed segment')
    const segment = await fetch(url, { signal: AbortSignal.timeout(10_000) })
    assert.equal(segment.status, 200)
    assert((await segment.arrayBuffer()).byteLength > 0)
    const unsigned = new URL(url)
    unsigned.search = ''
    const denied = await fetch(unsigned, { signal: AbortSignal.timeout(10_000) })
    assert.equal(denied.status, 403)
    signatures.push(url)
  }

  const subscription = new AbortController()
  const deadline = setTimeout(() => subscription.abort(), 20_000)
  try {
    const live = await guest.request('GET', video + '/events', 200, undefined, subscription.signal)
    const events = live.body.getReader()
    assert.equal((await events.read()).done, false)
    await owner.request('POST', video + '/unpublish', 200)
    // A previously published playlist can remain visible for the rest of the 5s snapshot window.
    const snapshotDeadline = performance.now() + 5_000
    await guest.request('GET', video + '/events', 404)
    for (const url of signatures) {
      const segment = await fetch(url, { signal: AbortSignal.timeout(10_000) })
      assert.equal(segment.status, 200)
      await segment.body.cancel()
    }
    while (!(await events.read()).done) {
      // The existing guest subscription must close after it loses access.
    }
    const remaining = snapshotDeadline - performance.now()
    if (remaining > 0) await delay(Math.ceil(remaining))
    await guest.request('GET', playback.playlistUrl, 404)
    await guest.request('GET', video + '/hls/low.m3u8', 404)
  } finally {
    clearTimeout(deadline)
    subscription.abort()
  }
  console.log('PASS: multipart resume, concurrent completion, HLS renditions, SSE privacy, unpublish and existing signatures')
} catch (error) {
  cleanUp = false
  console.error('Smoke test stopped at video ' + draft.id)
  throw error
} finally {
  if (cleanUp) await owner.request('DELETE', video, 204)
}
