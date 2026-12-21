import type { ProcessingStates } from './videos'

const states = new Set(['PENDING', 'READY', 'UNAVAILABLE', 'FAILED'])

export function processingStates(value: unknown): ProcessingStates | undefined {
  if (!value || typeof value !== 'object') return
  const item = value as Record<string, unknown>
  if (['hls', 'subtitles', 'summary', 'questions'].every(key => typeof item[key] === 'string' && states.has(item[key]))) {
    return item as unknown as ProcessingStates
  }
}

export function needsStatusFallback(connection: string, checkedAt: number, openedAt: number, now: number) {
  return connection !== 'live' || now - Math.max(checkedAt, openedAt) >= 60000
}
