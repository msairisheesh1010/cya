import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ApiError } from './client'
import type { Problem } from './types'

export type Outcome = 'RESOLVED' | 'UNSUPPORTED' | 'UNRESOLVED' | 'ERROR'

export type Evidence = { platform: string; where: string; value: string }

export type Resolution = {
  outcome: Outcome
  detail: string | null
  detection: {
    inputUrl: string
    finalUrl: string
    status: 'RESOLVED' | 'UNSUPPORTED' | 'UNRESOLVED'
    platform: string | null
    sourceType: string | null
    config: Record<string, string> | null
    confidence: 'HIGH' | 'MEDIUM' | 'LOW' | null
    evidence: Evidence[]
    notes: string[]
    usedBrowser: boolean
  }
  probe: { status: string; jobCount: number | null; usJobCount: number | null; partial: boolean; error: string | null; requests: number } | null
  companyId: number | null
  companyName: string | null
  domain: string
  sourceId: number | null
  sourceKey: string | null
  created: boolean
}

export type CompanyRow = {
  id: number
  name: string
  domain: string
  careersUrl: string | null
  detectedPlatform: string | null
  resolveStatus: Outcome
  resolveDetail: string | null
  resolvedAt: string | null
  sourceId: number | null
  sourceKey: string | null
  sourceType: string | null
  sourceStatus: string | null
  lastSuccessAt: string | null
  lastJobCount: number | null
  openItJobs: number
  newItJobs7d: number
}

export type HostLoad = {
  host: string
  sources: number
  requestsPerPoll: number
  needPerSecond: number
  limitPerSecond: number
  utilization: number
}

export type AdminStats = {
  projectedLoad: HostLoad[]
  projectedPlatformLoad: HostLoad[]
  measuredLoad: Record<string, { requests: number; perSecond: number; limitPerSecond: number }>
  measuredPlatformLoad: Record<string, { requests: number; perSecond: number; limitPerSecond: number }>
}

/** Like the shared request(), but a 422 still carries a Resolution worth showing. */
async function resolution(url: string, init?: RequestInit): Promise<Resolution> {
  const res = await fetch(url, init)
  const body = await res.json().catch(() => null)
  if (res.ok || res.status === 422) return body as Resolution
  const p = (body ?? {}) as Problem
  throw new ApiError(res.status, p.detail ?? p.title ?? `HTTP ${res.status}`)
}

export function useCheckUrl() {
  return useMutation({
    mutationFn: (url: string) => resolution(`/api/admin/companies/resolve?url=${encodeURIComponent(url)}`),
  })
}

export function useAddCompany() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (body: { careersUrl: string; name?: string }) =>
      resolution('/api/admin/companies', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['admin'] }),
  })
}

async function json<T>(url: string, signal?: AbortSignal): Promise<T> {
  const res = await fetch(url, { signal })
  if (!res.ok) throw new ApiError(res.status, `HTTP ${res.status}`)
  return res.json() as Promise<T>
}

export function useCompanies() {
  return useQuery({
    queryKey: ['admin', 'companies'],
    queryFn: ({ signal }) => json<CompanyRow[]>('/api/admin/companies?limit=200', signal),
    refetchInterval: 10_000, // baseline polls fill in job counts within a minute of adding
  })
}

export function useAdminStats() {
  return useQuery({
    queryKey: ['admin', 'stats'],
    queryFn: ({ signal }) => json<AdminStats>('/api/admin/stats', signal),
    refetchInterval: 30_000,
  })
}
