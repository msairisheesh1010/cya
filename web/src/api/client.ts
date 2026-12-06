import type { FacetValue, JobDetail, Problem, SearchResult, UserStatus } from './types'
import type { SavedSearch, SavedSearchInput } from '@/lib/savedSearch'

export class ApiError extends Error {
  readonly status: number
  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, init)
  if (!res.ok) {
    let detail = `HTTP ${res.status}`
    try {
      const p = (await res.json()) as Problem
      detail = p.detail ?? p.title ?? detail
    } catch {
      // not JSON
    }
    throw new ApiError(res.status, detail)
  }
  if (res.status === 204) return undefined as T
  return res.json() as Promise<T>
}

const json = (method: string, body: unknown): RequestInit => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body),
})

export function searchJobs(params: URLSearchParams, page: number, size: number, signal?: AbortSignal) {
  const p = new URLSearchParams(params)
  p.set('page', String(page))
  p.set('size', String(size))
  return request<SearchResult>(`/api/jobs?${p}`, { signal })
}

export function facetSearch(facet: string, facetQuery: string, params: URLSearchParams, signal?: AbortSignal) {
  const p = new URLSearchParams(params)
  p.set('facetQuery', facetQuery)
  return request<FacetValue[]>(`/api/jobs/facets/${facet}?${p}`, { signal })
}

export function getJob(id: number, signal?: AbortSignal) {
  return request<JobDetail>(`/api/jobs/${id}`, { signal })
}

export function setJobStatus(id: number, status: UserStatus | null) {
  return request<{ jobId: number; status: UserStatus | null }>(`/api/jobs/${id}/status`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ status }),
  })
}

// ------------------------------------------------------------------ saved searches

export const listSavedSearches = () => request<SavedSearch[]>('/api/saved-searches')
export const createSavedSearch = (s: SavedSearchInput) => request<SavedSearch>('/api/saved-searches', json('POST', s))
export const updateSavedSearch = (id: number, s: SavedSearchInput) =>
  request<SavedSearch>(`/api/saved-searches/${id}`, json('PUT', s))
export const deleteSavedSearch = (id: number) => request<void>(`/api/saved-searches/${id}`, { method: 'DELETE' })

// ------------------------------------------------------------------ browser push

/** Whether the server can send push (VAPID keys set), its public key, and how many browsers are subscribed. */
export type PushConfig = { enabled: boolean; publicKey: string | null; reason: string | null; subscriptions: number }
export type PushResult = { sent: number; failed: number; removed: number }

export const getPushConfig = () => request<PushConfig>('/api/push/vapid-public-key')
export const pushSubscribe = (sub: PushSubscriptionJSON) => request<PushConfig>('/api/push/subscribe', json('POST', sub))
export const pushUnsubscribe = (endpoint: string) => request<PushConfig>('/api/push/unsubscribe', json('POST', { endpoint }))
export const sendTestPush = () => request<PushResult>('/api/push/test', { method: 'POST' })
