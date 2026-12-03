/** Shapes returned by the backend (Phase 2 API). */

export type Salary = {
  min: number | null
  max: number | null
  currency: string | null
  /** Pay as posted: YEAR or HOUR. */
  period: 'YEAR' | 'HOUR' | null
  minAnnual: number | null
  maxAnnual: number | null
}

export type UserStatus = 'SAVED' | 'APPLIED' | 'HIDDEN'

export type JobSummary = {
  id: number
  title: string
  company: string
  companyDomain: string | null
  url: string
  location: string | null
  city: string | null
  state: string | null
  workMode: string
  category: string | null
  subcategory: string | null
  level: string
  employmentType: string
  sponsorship: string
  locationConfidence: string | null
  techTags: string[]
  salary: Salary | null
  postedAt: string | null
  firstSeenAt: string
  /** Baseline jobs: the posted date (or first seen); jobs detected later: when we detected them. */
  freshAt: string
  isBaseline: boolean
  closed: boolean
  userStatus: UserStatus | null
}

export type FacetCounts = Record<string, Record<string, number>>

export type SearchResult = {
  hits: JobSummary[]
  page: number
  size: number
  totalHits: number
  totalPages: number
  facets: FacetCounts
  processingTimeMs: number
}

export type JobDetail = {
  id: number
  title: string
  company: string
  companyId: number
  companyDomain: string | null
  url: string
  location: string | null
  city: string | null
  state: string | null
  country: string | null
  workMode: string
  locationConfidence: string | null
  it: boolean
  category: string | null
  subcategory: string | null
  level: string | null
  classifierRule: string | null
  employmentType: string
  sponsorship: string
  techTags: string[]
  salaryMin: number | null
  salaryMax: number | null
  salaryCurrency: string | null
  salaryPeriod: 'YEAR' | 'HOUR' | null
  salaryMinAnnual: number | null
  salaryMaxAnnual: number | null
  postedAt: string | null
  firstSeenAt: string
  lastSeenAt: string
  closedAt: string | null
  baseline: boolean
  sourceKey: string
  sourceType: string
  userStatus: UserStatus | null
  description: string | null
}

export type FacetValue = { value: string; count: number }

/** RFC 9457 problem detail. */
export type Problem = { title?: string; detail?: string; status?: number }
