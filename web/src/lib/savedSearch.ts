/**
 * A saved search stores the view the way the API reads it: `query` plus `filters` keyed like GET /api/jobs
 * parameters. The server matches alerts with those filters (ignoring since, fresh and sort, which describe the
 * view rather than which jobs to alert on), and notification links open the same keys as an app URL.
 */
import { FACET_KEYS, parseFilters, SPECIFIED_LOCATIONS, type Filters } from './filters'

export type SavedSearch = {
  id: number
  name: string
  query: string | null
  filters: Record<string, string>
  alertsEnabled: boolean
  createdAt: string
}

export type SavedSearchInput = Pick<SavedSearch, 'name' | 'query' | 'filters' | 'alertsEnabled'>

/** The current view as a saved search's query and filters (tab and paging are not part of a search). */
export function toSavedSearch(f: Filters): { query: string | null; filters: Record<string, string> } {
  const filters: Record<string, string> = {}
  for (const k of FACET_KEYS) if (f.facets[k].length) filters[k] = f.facets[k].join(',')
  if (f.salaryMin) filters.salaryMin = String(f.salaryMin)
  if (f.hideUnspecifiedRemote) filters.locationConfidence = SPECIFIED_LOCATIONS.join(',')
  if (f.since) filters.since = f.since
  if (f.fresh) filters.fresh = 'true'
  if (f.sort !== 'newest') filters.sort = f.sort
  return { query: f.q.trim() || null, filters }
}

/** The view a saved search opens (on the All tab). */
export function savedSearchParams(s: Pick<SavedSearch, 'query' | 'filters'>): URLSearchParams {
  const p = new URLSearchParams()
  if (s.query) p.set('q', s.query)
  for (const [k, v] of Object.entries(s.filters ?? {})) if (k !== 'q' && v != null && String(v) !== '') p.set(k, String(v))
  return p
}

export function fromSavedSearch(s: Pick<SavedSearch, 'query' | 'filters'>): Filters {
  return parseFilters(`?${savedSearchParams(s)}`)
}

/** Same jobs, ignoring tab: used to show the current view as already saved. */
export function sameSearch(a: Filters, s: Pick<SavedSearch, 'query' | 'filters'>): boolean {
  const key = (x: ReturnType<typeof toSavedSearch>) =>
    JSON.stringify([x.query ?? '', Object.entries(x.filters).sort(([p], [q]) => p.localeCompare(q))])
  return key(toSavedSearch(a)) === key(toSavedSearch(fromSavedSearch(s)))
}

const LEVEL: Record<string, string> = {
  INTERN: 'Intern',
  ENTRY: 'Entry',
  MID: 'Mid',
  SENIOR: 'Senior',
  STAFF_PLUS: 'Staff+',
  MANAGER: 'Manager',
}
const MODE: Record<string, string> = { REMOTE: 'Remote', HYBRID: 'Hybrid', ONSITE: 'On-site' }

/** A short default name from what the search is about: "Backend · Senior · Remote · TX". */
export function defaultName(f: Filters): string {
  const parts: string[] = []
  if (f.q.trim()) parts.push(`“${f.q.trim()}”`)
  const first = (vs: string[], label = (v: string) => v) => (vs.length ? label(vs[0]) + (vs.length > 1 ? ` +${vs.length - 1}` : '') : null)
  for (const p of [
    first(f.facets.subcategory),
    f.facets.subcategory.length ? null : first(f.facets.category),
    first(f.facets.level, (v) => LEVEL[v] ?? v),
    first(f.facets.workMode, (v) => MODE[v] ?? v),
    first(f.facets.state),
    first(f.facets.company),
    first(f.facets.tags),
  ]) {
    if (p) parts.push(p)
  }
  if (f.salaryMin) parts.push(`$${Math.round(f.salaryMin / 1000)}k+`)
  return (parts.length ? parts.join(' · ') : 'All IT jobs').slice(0, 200)
}
