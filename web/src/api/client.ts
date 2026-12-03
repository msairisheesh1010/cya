import type { FacetValue, JobDetail, Problem, SearchResult, UserStatus } from './types'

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
  return res.json() as Promise<T>
}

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
