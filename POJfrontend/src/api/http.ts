export class ApiError extends Error {
  readonly status: number

  constructor(status: number) {
    super(`HTTP ${status}`)
    this.name = 'ApiError'
    this.status = status
  }
}

type ApiOptions = RequestInit & { token?: string }

let unauthorizedHandler: ((requestToken: string) => void) | undefined

export function setUnauthorizedHandler(handler: (requestToken: string) => void) {
  unauthorizedHandler = handler
}

export async function request(path: string, options: ApiOptions = {}): Promise<Response> {
  const { token, ...init } = options
  const headers = new Headers(init.headers)
  if (!headers.has('Accept')) headers.set('Accept', 'application/json')

  if (token) headers.set('Authorization', `Bearer ${token}`)

  const response = await fetch(path, { ...init, headers })
  if (!response.ok) {
    if (response.status === 401 && token) unauthorizedHandler?.(token)
    throw new ApiError(response.status)
  }

  return response
}

export async function requestJson<T>(path: string, options: ApiOptions = {}): Promise<T> {
  const response = await request(path, options)
  return (await response.json()) as T
}