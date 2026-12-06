/**
 * Everything that defines a view lives in the URL query string, so any view can be shared, bookmarked, and
 * navigated with Back/Forward. Parameter names match the API, so the URL doubles as the API query.
 */

export const FACET_KEYS = [
  'category',
  'subcategory',
  'level',
  'workMode',
  'employmentType',
  'sponsorship',
  'state',
  'company',
  'tags',
] as const
export type FacetKey = (typeof FACET_KEYS)[number]

/** API facet name for each filter parameter (tags -> techTags). */
export const FACET_NAME: Record<FacetKey, string> = {
  category: 'category',
  subcategory: 'subcategory',
  level: 'level',
  workMode: 'workMode',
  employmentType: 'employmentType',
  sponsorship: 'sponsorship',
  state: 'state',
  company: 'company',
  tags: 'techTags',
}

export type Tab = 'all' | 'saved' | 'applied' | 'hidden'
export type Since = '' | '1h' | '24h' | '7d'
export type Sort = 'newest' | 'salary'

export type Filters = {
  q: string
  facets: Record<FacetKey, string[]>
  since: Since
  salaryMin: number | null
  /** Leave out "Remote" jobs whose country is not stated (locationConfidence REMOTE_UNSPECIFIED). */
  hideUnspecifiedRemote: boolean
  /** Only jobs detected after their board's first (baseline) sync. */
  fresh: boolean
  sort: Sort
  tab: Tab
}

/** The location confidences kept when "hide unspecified Remote" is on. */
export const SPECIFIED_LOCATIONS = ['US_EXPLICIT', 'US_FROM_OFFICE']

const emptyFacets = (): Record<FacetKey, string[]> =>
  Object.fromEntries(FACET_KEYS.map((k) => [k, []])) as unknown as Record<FacetKey, string[]>

export const DEFAULT_FILTERS: Filters = {
  q: '',
  facets: emptyFacets(),
  since: '',
  salaryMin: null,
  hideUnspecifiedRemote: false,
  fresh: false,
  sort: 'newest',
  tab: 'all',
}

function list(p: URLSearchParams, key: string): string[] {
  const out: string[] = []
  for (const raw of p.getAll(key)) {
    for (const v of raw.split(',')) {
      const t = v.trim()
      if (t && !out.includes(t)) out.push(t)
    }
  }
  return out
}

export function parseFilters(search: string): Filters {
  const p = new URLSearchParams(search)
  const facets = emptyFacets()
  for (const k of FACET_KEYS) facets[k] = list(p, k)
  const since = p.get('since')
  const salary = Number(p.get('salaryMin'))
  const tab = p.get('tab')
  return {
    q: p.get('q') ?? '',
    facets,
    since: since === '1h' || since === '24h' || since === '7d' ? since : '',
    salaryMin: Number.isFinite(salary) && salary > 0 ? salary : null,
    // `locationConfidence` is the API's name for it: links from notifications and saved searches use API keys
    hideUnspecifiedRemote:
      p.get('remote') === 'specified' ||
      (list(p, 'locationConfidence').length > 0 && list(p, 'locationConfidence').every((c) => SPECIFIED_LOCATIONS.includes(c))),
    fresh: p.get('fresh') === 'true',
    sort: p.get('sort') === 'salary' ? 'salary' : 'newest',
    tab: tab === 'saved' || tab === 'applied' || tab === 'hidden' ? tab : 'all',
  }
}

/** URL query string for the view (defaults left out; `job` is the open detail panel). */
export function toUrlSearch(f: Filters, jobId: number | null): string {
  const p = new URLSearchParams()
  if (f.q) p.set('q', f.q)
  for (const k of FACET_KEYS) if (f.facets[k].length) p.set(k, f.facets[k].join(','))
  if (f.since) p.set('since', f.since)
  if (f.salaryMin) p.set('salaryMin', String(f.salaryMin))
  if (f.hideUnspecifiedRemote) p.set('remote', 'specified')
  if (f.fresh) p.set('fresh', 'true')
  if (f.sort !== 'newest') p.set('sort', f.sort)
  if (f.tab !== 'all') p.set('tab', f.tab)
  if (jobId != null) p.set('job', String(jobId))
  const s = p.toString()
  return s ? `?${s}` : ''
}

/** Query string for GET /api/jobs (and facet search). */
export function toApiParams(f: Filters): URLSearchParams {
  const p = new URLSearchParams()
  if (f.q.trim()) p.set('q', f.q.trim())
  for (const k of FACET_KEYS) if (f.facets[k].length) p.set(k, f.facets[k].join(','))
  if (f.since) p.set('since', f.since)
  if (f.salaryMin) p.set('salaryMin', String(f.salaryMin))
  if (f.hideUnspecifiedRemote) p.set('locationConfidence', SPECIFIED_LOCATIONS.join(','))
  if (f.fresh) p.set('fresh', 'true')
  p.set('sort', f.sort)
  if (f.tab !== 'all') p.set('status', f.tab.toUpperCase())
  return p
}

export function activeFilterCount(f: Filters): number {
  let n = FACET_KEYS.reduce((sum, k) => sum + f.facets[k].length, 0)
  if (f.since) n++
  if (f.salaryMin) n++
  if (f.hideUnspecifiedRemote) n++
  return n
}

/** Clears filters but keeps the tab, sort and search text. */
export function clearFilters(f: Filters): Filters {
  return { ...DEFAULT_FILTERS, q: f.q, sort: f.sort, tab: f.tab, fresh: f.fresh }
}

/** Category -> subcategories, in display order (mirrors the classifier taxonomy, CLAUDE.md §9). */
export const TAXONOMY: Record<string, string[]> = {
  'Software Engineering': ['Backend', 'Frontend', 'Full-Stack', 'Mobile', 'Platform', 'Embedded/Firmware', 'Game', 'Forward Deployed', 'General'],
  'AI/ML': ['ML Engineer', 'Applied Scientist', 'MLOps', 'AI Research'],
  Data: ['Data Engineering', 'Data Analyst/BI', 'Data Science', 'Analytics Engineering'],
  'Cloud/DevOps/SRE': ['DevOps', 'SRE', 'Cloud Engineer', 'Platform/Infra'],
  Cybersecurity: ['SecOps/SOC', 'AppSec', 'Cloud Security', 'GRC', 'IAM', 'General'],
  'QA/Test': ['Manual QA', 'SDET/Automation'],
  'IT Support & Operations': ['Help Desk', 'Desktop Support', 'Technical Support', 'IT Ops'],
  'Systems & Network': ['SysAdmin', 'Network Engineer', 'Linux/Windows Admin'],
  Database: ['DBA', 'Database Engineer'],
  'Business/Systems Analysis': ['Business Analyst'],
  'Enterprise Apps': ['SAP', 'Salesforce', 'Oracle', 'ServiceNow', 'Workday', 'Dynamics', 'HRIS', 'ERP/Other'],
  'Technical Product/Program/Project Management': ['Product Manager', 'Program Manager', 'Project Manager'],
  'UI/UX Design': ['Product Design', 'UX Research'],
  'Solutions/Sales Engineering': ['Solutions Engineer', 'Developer Relations'],
  'Technical Writing': ['Technical Writer'],
}
