import { sha256 } from '@noble/hashes/sha2.js'
import { bytesToHex } from '@noble/hashes/utils.js'
import { request } from './api'

export type UploadStatus = 'INITIALIZING' | 'UPLOADING' | 'MERGING' | 'COMPLETED' | 'CANCELLED' | 'EXPIRED' | 'FAILED'

export interface UploadSession {
  id: number
  status: UploadStatus
  partSize: number
  fileSize: number
  sha256: string
  missingParts?: number[]
}

export interface UploadLimits {
  maxBytes: number
  maxDurationSeconds: number
}

export interface ResumeRecord {
  id?: number
  requestKey: string
  fileSize: number
  sha256: string
}

export function readResume(key: string): ResumeRecord | null {
  try {
    const raw = localStorage.getItem(key)
    if (!raw) return null
    const data = JSON.parse(raw)
    if (typeof data?.requestKey === 'string' && /^[A-Za-z0-9._-]{1,96}$/.test(data.requestKey)
      && Number.isSafeInteger(data.fileSize) && data.fileSize > 0 && /^[a-f0-9]{64}$/.test(data.sha256)
      && (data.id === undefined || (Number.isSafeInteger(data.id) && data.id > 0))) {
      return data
    }
  } catch {
    // Storage can be unavailable when the browser blocks site data.
  }
  return null
}

export function saveResume(key: string, record: ResumeRecord | null) {
  try {
    if (record) localStorage.setItem(key, JSON.stringify(record))
    else localStorage.removeItem(key)
    return true
  } catch {
    return false
  }
}

export function newRequestKey() {
  return bytesToHex(crypto.getRandomValues(new Uint8Array(24)))
}

export async function fingerprint(file: File, signal: AbortSignal, progress: (fraction: number) => void) {
  const hash = sha256.create()
  const chunkSize = 4 * 1024 * 1024
  try {
    for (let start = 0; start < file.size; start += chunkSize) {
      signal.throwIfAborted()
      const end = Math.min(start + chunkSize, file.size)
      const bytes = await file.slice(start, end).arrayBuffer()
      signal.throwIfAborted()
      hash.update(new Uint8Array(bytes))
      progress(end / file.size)
    }
    return bytesToHex(hash.digest())
  } finally {
    hash.destroy()
  }
}

export function readDuration(file: File, signal: AbortSignal) {
  signal.throwIfAborted()
  return new Promise<number>((resolve, reject) => {
    const video = document.createElement('video')
    const source = URL.createObjectURL(file)
    const timeout = window.setTimeout(() => finish(() => reject(new Error('读取视频信息超时，请检查文件。'))), 15000)
    function finish(settle: () => void) {
      clearTimeout(timeout)
      signal.removeEventListener('abort', abort)
      video.onloadedmetadata = null
      video.onerror = null
      video.removeAttribute('src')
      video.load()
      URL.revokeObjectURL(source)
      settle()
    }
    function abort() {
      finish(() => reject(signal.reason))
    }
    signal.addEventListener('abort', abort, { once: true })
    video.preload = 'metadata'
    video.onloadedmetadata = () => {
      const duration = video.duration
      if (Number.isFinite(duration) && duration > 0) finish(() => resolve(duration))
      else finish(() => reject(new Error('无法读取视频时长，请选择有效的 MP4 文件。')))
    }
    video.onerror = () => finish(() => reject(new Error('无法打开此视频，请选择浏览器能读取的 MP4 文件。')))
    video.src = source
  })
}

export async function sendMissingParts(
  session: UploadSession,
  file: File,
  signal: AbortSignal,
  progress: (bytes: number) => void,
) {
  const endpoint = `/api/uploads/${session.id}/parts`
  const uploaded = await request<{ parts: { partNumber: number; size: number }[] }>(endpoint, { signal })
  const sizes = new Map(uploaded.parts.map(part => [part.partNumber, part.size]))
  const missing: { start: number; end: number; partNumber: number }[] = []
  let committed = 0
  for (let start = 0; start < file.size; start += session.partSize) {
    const end = Math.min(start + session.partSize, file.size)
    const partNumber = start / session.partSize + 1
    if (sizes.get(partNumber) === end - start) committed += end - start
    else missing.push({ start, end, partNumber })
  }
  progress(committed)
  const failed = new AbortController()
  const transfer = AbortSignal.any([signal, failed.signal])
  const work = missing.values()

  async function uploadParts() {
    try {
      for (const { start, end, partNumber } of work) {
        transfer.throwIfAborted()
        const part = file.slice(start, end)
        for (let attempt = 0; attempt < 2; attempt++) {
          const { url } = await request<{ url: string }>(`${endpoint}/presign`, {
            method: 'POST', json: { partNumber }, signal: transfer,
          })
          const result = await fetch(url, { method: 'PUT', body: part, signal: transfer,
            credentials: 'omit', referrerPolicy: 'no-referrer' })
          if (result.ok) break
          if (attempt || ![401, 403].includes(result.status)) {
            throw new Error(`第 ${partNumber} 个分片上传失败（HTTP ${result.status}）。可以重试，已传分片会保留。`)
          }
        }
        transfer.throwIfAborted()
        committed += end - start
        progress(committed)
      }
    } catch (reason) {
      failed.abort(reason)
    }
  }

  await Promise.all(Array.from({ length: Math.min(3, missing.length) }, uploadParts))
  transfer.throwIfAborted()
}
