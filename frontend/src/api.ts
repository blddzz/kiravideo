export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly body: unknown,
  ) {
    super(problemDetail(body) || ({
      401: '请登录后继续。',
      403: '当前操作没有权限，请刷新页面后重试。',
      404: '找不到该内容，或当前账号无法查看。',
      409: '当前状态无法执行此操作，请刷新后重试。',
      429: '操作太频繁，请稍后再试。',
    }[status] ?? '服务暂时无法处理此请求，请稍后重试。'))
  }
}

function problemDetail(body: unknown) {
  if (body && typeof body === 'object' && 'detail' in body && typeof body.detail === 'string') {
    return body.detail
  }
}

export function errorMessage(error: unknown) {
  if (error instanceof TypeError) return '网络连接中断，请检查连接后重试。'
  return error instanceof Error ? error.message : '操作失败，请稍后重试。'
}

function csrfCookie() {
  const value = document.cookie.split('; ').find(cookie => cookie.startsWith('XSRF-TOKEN='))
  return value && decodeURIComponent(value.slice('XSRF-TOKEN='.length))
}

export async function request<T>(
  path: string,
  options: { method?: string; json?: unknown; form?: FormData; signal?: AbortSignal; headers?: HeadersInit } = {},
): Promise<T> {
  const method = options.method ?? 'GET'
  const headers = new Headers(options.headers)
  headers.set('Accept', 'application/json')
  if (options.json !== undefined) headers.set('Content-Type', 'application/json')
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method)) {
    if (!csrfCookie()) await request('/api/auth/me', { signal: options.signal })
    const token = csrfCookie()
    if (!token) throw new Error('无法建立安全会话，请刷新页面后重试。')
    headers.set('X-XSRF-TOKEN', token)
  }
  const response = await fetch(path, {
    method,
    headers,
    credentials: 'same-origin',
    cache: 'no-store',
    body: options.json === undefined ? options.form : JSON.stringify(options.json),
    signal: options.signal,
  })
  const body = response.headers.get('content-type')?.includes('json')
    ? await response.json()
    : undefined
  if (!response.ok) throw new ApiError(response.status, body)
  return body as T
}
