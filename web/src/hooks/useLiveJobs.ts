import { useEffect, useEffectEvent, useState } from 'react'
import type { JobSummary } from '@/api/types'
import { FACET_KEYS, SPECIFIED_LOCATIONS, type FacetKey, type Filters } from '@/lib/filters'

export type StreamState = 'connecting' | 'live' | 'reconnecting'

const FIELD: Record<FacetKey, (j: JobSummary) => string[]> = {
  category: (j) => (j.category ? [j.category] : []),
  subcategory: (j) => (j.subcategory ? [j.subcategory] : []),
  level: (j) => [j.level],
  workMode: (j) => [j.workMode],
  employmentType: (j) => [j.employmentType],
  sponsorship: (j) => [j.sponsorship],
  state: (j) => (j.state ? [j.state] : []),
  company: (j) => [j.company],
  tags: (j) => j.techTags,
}

/**
 * Does a live job belong in the current view? Mirrors the server filters; the text query is approximated
 * (every word must appear in title, company or tags), since the real ranking lives in Meilisearch.
 */
export function matches(job: JobSummary, f: Filters): boolean {
  if (f.tab !== 'all' || job.closed) return false
  for (const k of FACET_KEYS) {
    const want = f.facets[k]
    if (want.length && !FIELD[k](job).some((v) => want.includes(v))) return false
  }
  if (f.salaryMin && !((job.salary?.maxAnnual ?? 0) >= f.salaryMin)) return false
  if (f.hideUnspecifiedRemote && !SPECIFIED_LOCATIONS.includes(job.locationConfidence ?? '')) return false
  const words = f.q.toLowerCase().split(/\s+/).filter(Boolean)
  if (words.length) {
    const text = `${job.title} ${job.company} ${job.techTags.join(' ')} ${job.category ?? ''}`.toLowerCase()
    if (!words.every((w) => text.includes(w))) return false
  }
  return true
}

/**
 * Listens to /api/stream. New jobs that match the view are buffered (not inserted) so the list never jumps
 * under the reader; the feed shows "↑ N new jobs" and inserts them when asked. Switching views clears the
 * buffer. EventSource reconnects by itself; we only track the state for the status dot.
 */
export function useLiveJobs(filters: Filters, viewKey: string) {
  // The buffer remembers which view it was filled for; a different view reads as empty.
  const [buffer, setBuffer] = useState<{ key: string; jobs: JobSummary[] }>({ key: viewKey, jobs: [] })
  const pending = buffer.key === viewKey ? buffer.jobs : []
  const [state, setState] = useState<StreamState>('connecting')

  const onJob = useEffectEvent((job: JobSummary) => {
    if (!matches(job, filters)) return
    setBuffer((b) => {
      const jobs = b.key === viewKey ? b.jobs : []
      return jobs.some((x) => x.id === job.id) ? b : { key: viewKey, jobs: [job, ...jobs] }
    })
  })

  useEffect(() => {
    const es = new EventSource('/api/stream')
    es.onopen = () => setState('live')
    es.onerror = () => setState('reconnecting')
    es.addEventListener('new-job', (e) => {
      try {
        onJob(JSON.parse((e as MessageEvent).data) as JobSummary)
      } catch {
        // malformed event: ignore
      }
    })
    return () => es.close()
  }, [])

  const take = () => {
    const jobs = pending
    setBuffer({ key: viewKey, jobs: [] })
    return jobs
  }

  return { pending, take, state }
}
