import { openAsBlob } from 'node:fs'

const apiKey = process.env.SILICONFLOW_API_KEY?.trim()
const audioPath = process.argv[2]
if (!apiKey || !audioPath) {
  console.error('Set SILICONFLOW_API_KEY, then run: node load/siliconflow-smoke.mjs <speech.mp3>')
  process.exit(1)
}

const endpoint = URL.parse(process.env.SILICONFLOW_BASE_URL || 'https://api.siliconflow.cn/v1')
const loopback = ['127.0.0.1', 'localhost', '[::1]'].includes(endpoint?.hostname)
if (!endpoint || endpoint.username || endpoint.password || endpoint.search || endpoint.hash
    || !(endpoint.protocol === 'https:' || (endpoint.protocol === 'http:' && loopback))) {
  console.error('Use an HTTPS service address or a loopback test endpoint.')
  process.exit(1)
}
endpoint.pathname = endpoint.pathname.replace(/\/?$/, '/')

const audio = await openAsBlob(audioPath, { type: 'audio/mpeg' }).catch(() => null)
if (!audio || audio.size === 0 || audio.size > 50_000_000) {
  console.error('Provide a readable nonempty MP3 sample within the published 50 MB upload limit.')
  process.exit(1)
}

const transcription = new FormData()
transcription.append('file', audio, 'speech.mp3')
transcription.append('model', process.env.SILICONFLOW_TRANSCRIPTION_MODEL || 'XingChenAGI/XingChenASR-V3.2-Ultra')
transcription.append('response_format', 'verbose_json')

function check(condition, message) {
  if (!condition) throw new Error(message)
}

async function probe(name, path, input, verify) {
  const headers = { Authorization: 'Bearer ' + apiKey }
  const multipart = input instanceof FormData
  if (!multipart) headers['Content-Type'] = 'application/json'
  let response
  try {
    response = await fetch(new URL(path, endpoint), {
      method: 'POST',
      headers,
      body: multipart ? input : JSON.stringify(input),
      redirect: 'error',
      signal: AbortSignal.timeout(multipart ? 300_000 : 60_000),
    })
  } catch {
    return { name, ok: false, error: 'Connection failed or timed out' }
  }
  if (!response.ok) {
    await response.body?.cancel().catch(() => undefined)
    return { name, ok: false, status: response.status }
  }
  const payload = await response.json().catch(() => null)
  if (!payload) return { name, ok: false, error: 'Response was not a JSON object' }
  try {
    return { name, ok: true, ...verify(payload) }
  } catch (error) {
    return { name, ok: false, error: error.message }
  }
}

const results = await Promise.all([
  probe('transcription', 'audio/transcriptions', transcription, payload => {
    const segments = payload.segments
    check(Array.isArray(segments) && segments.length > 0, 'Speech sample returned no timestamp segments')
    check(segments.every(segment => segment && typeof segment.text === 'string'), 'Segment is missing text')
    const spoken = segments.filter(segment => segment.text.trim())
    check(spoken.length > 0 && spoken.every(({ start, end }) => Number.isFinite(start)
      && Number.isFinite(end) && start >= 0 && Math.round(end * 1000) > Math.round(start * 1000)),
    'Segment has invalid start or end timestamps')
    return { audioBytes: audio.size, segments: spoken.length, firstStart: Math.min(...spoken.map(s => s.start)),
      lastEnd: Math.max(...spoken.map(s => s.end)) }
  }),
  probe('chat', 'chat/completions', {
    model: process.env.SILICONFLOW_CHAT_MODEL || 'Qwen/Qwen2.5-7B-Instruct',
    messages: [{ role: 'user', content: '只输出这个 JSON 对象，不要解释：{"answer":"ok"}' }],
    max_tokens: 256,
  }, payload => {
    const content = payload.choices?.[0]?.message?.content
    check(typeof content === 'string', 'Chat response had no text')
    let answer
    try {
      answer = JSON.parse(content.trim().replace(/^\x60{3}json\s*|\s*\x60{3}$/g, ''))
    } catch {
      throw new Error('Chat response was not valid JSON')
    }
    check(answer?.answer === 'ok', 'Chat response did not match the requested JSON')
    return { structuredOutput: true }
  }),
  probe('embedding', 'embeddings', {
    model: process.env.SILICONFLOW_EMBEDDING_MODEL || 'BAAI/bge-m3',
    input: ['Java 线程池', '怎样复用工作线程？'],
  }, payload => {
    check(Array.isArray(payload.data) && payload.data.length === 2, 'Embedding batch returned the wrong number of entries')
    const byIndex = new Map(payload.data.map(entry => [entry?.index, entry?.embedding]))
    const first = byIndex.get(0)
    const second = byIndex.get(1)
    check(Array.isArray(first) && first.length > 0 && Array.isArray(second) && second.length === first.length
      && first.every(Number.isFinite) && second.every(Number.isFinite), 'Embedding vectors had invalid dimensions or values')
    return { dimensions: first.length }
  }),
])

console.log(JSON.stringify(results, null, 2))
if (results.some(result => !result.ok)) process.exitCode = 1
