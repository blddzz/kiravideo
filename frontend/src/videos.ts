export interface Video {
  id: number
  authorId: number
  title: string
  description: string | null
  status: 'DRAFT' | 'PUBLISHED'
  sourceReady: boolean
  hlsReady: boolean
  subtitleReady: boolean
  subtitleState: 'PENDING' | 'READY' | 'NO_SPEECH'
  aiReady: boolean
  questionsReady: boolean
  createdAt: string
  updatedAt: string
}

export interface PlaybackSession {
  playlistUrl: string
  expiresAt: string
}

export interface TaskStatus {
  id: number
  type: string
  status: string
  error?: string
}

export interface SubtitleSegment {
  id: number
  text: string
  startMs: number
  endMs: number
}

export type Readiness = 'PENDING' | 'READY' | 'UNAVAILABLE' | 'FAILED'

export interface ProcessingStates {
  hls: Readiness
  subtitles: Readiness
  summary: Readiness
  questions: Readiness
}

export interface Subtitles {
  status: Readiness
  segments: SubtitleSegment[]
}

export interface VideoAi {
  status: Readiness
  summary: string | null
  chapters: { title: string; startMs: number }[]
  questionsReady: boolean
}

export interface VideoAnswer {
  answer: string
  evidence: SubtitleSegment[]
  insufficientEvidence: boolean
}

export function timecode(ms: number) {
  const total = Math.max(0, Math.floor(ms / 1000))
  const hours = Math.floor(total / 3600)
  const minutes = String(Math.floor(total / 60) % 60).padStart(2, '0')
  const seconds = String(total % 60).padStart(2, '0')
  return hours ? `${hours}:${minutes}:${seconds}` : `${minutes}:${seconds}`
}

export function dateLabel(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium' }).format(date)
}
