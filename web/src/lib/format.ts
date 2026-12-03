import type { JobSummary, Salary } from '@/api/types'

const LABELS: Record<string, Record<string, string>> = {
  level: {
    INTERN: 'Intern',
    ENTRY: 'Entry',
    MID: 'Mid',
    SENIOR: 'Senior',
    STAFF_PLUS: 'Staff+',
    MANAGER: 'Manager',
    NOT_SPECIFIED: 'Not specified',
  },
  workMode: { REMOTE: 'Remote', HYBRID: 'Hybrid', ONSITE: 'On-site', UNKNOWN: 'Not specified' },
  employmentType: {
    FULL_TIME: 'Full-time',
    CONTRACT: 'Contract',
    PART_TIME: 'Part-time',
    INTERNSHIP: 'Internship',
    UNKNOWN: 'Not specified',
  },
  sponsorship: {
    SPONSORSHIP_AVAILABLE: 'Sponsors visas',
    NO_SPONSORSHIP: 'No sponsorship',
    NOT_MENTIONED: 'Not mentioned',
  },
  locationConfidence: {
    US_EXPLICIT: 'US location',
    US_FROM_OFFICE: 'US office',
    REMOTE_UNSPECIFIED: 'Remote, country not stated',
  },
}

/** Compact names for the filter sidebar, where full category names would truncate. */
const SHORT_CATEGORY: Record<string, string> = {
  'Technical Product/Program/Project Management': 'Product / Program Mgmt',
  'Solutions/Sales Engineering': 'Solutions & Sales Eng.',
  'Business/Systems Analysis': 'BA / Systems Analysis',
}

export function shortCategory(value: string): string {
  return SHORT_CATEGORY[value] ?? value
}

/** Display order for enum facets (others are ordered by count). */
export const ORDER: Record<string, string[]> = {
  level: ['INTERN', 'ENTRY', 'MID', 'SENIOR', 'STAFF_PLUS', 'MANAGER', 'NOT_SPECIFIED'],
  workMode: ['REMOTE', 'HYBRID', 'ONSITE', 'UNKNOWN'],
  employmentType: ['FULL_TIME', 'CONTRACT', 'PART_TIME', 'INTERNSHIP', 'UNKNOWN'],
  sponsorship: ['SPONSORSHIP_AVAILABLE', 'NO_SPONSORSHIP', 'NOT_MENTIONED'],
}

export function label(facet: string, value: string | null | undefined): string {
  if (value == null) return ''
  return LABELS[facet]?.[value] ?? value
}

const count = new Intl.NumberFormat('en-US')
export const formatCount = (n: number) => count.format(n)

function money(n: number, hourly: boolean): string {
  if (hourly) return Number.isInteger(n) ? String(n) : n.toFixed(2)
  if (n >= 1000) {
    const k = n / 1000
    return `${Number.isInteger(k) ? k : k.toFixed(1)}k`
  }
  return String(n)
}

/** "$180k–$230k", "$75–$95/hr", "€90k" ... null if there is no pay. */
export function formatSalary(s: Salary | null | undefined): string | null {
  if (!s || (s.min == null && s.max == null)) return null
  const hourly = s.period === 'HOUR'
  const sym = !s.currency || s.currency === 'USD' ? '$' : s.currency === 'EUR' ? '€' : s.currency === 'GBP' ? '£' : `${s.currency} `
  const lo = s.min ?? s.max!
  const hi = s.max ?? s.min!
  const range = lo === hi ? `${sym}${money(lo, hourly)}` : `${sym}${money(lo, hourly)}–${sym}${money(hi, hourly)}`
  return hourly ? `${range}/hr` : range
}

/** Yearly equivalent of hourly pay, for the detail panel: "≈ $156k–$198k / year". */
export function formatAnnualEquivalent(s: Salary | null | undefined): string | null {
  if (!s || s.period !== 'HOUR' || (s.minAnnual == null && s.maxAnnual == null)) return null
  const v = formatSalary({ ...s, min: s.minAnnual, max: s.maxAnnual, period: 'YEAR' })
  return v ? `≈ ${v} / year` : null
}

export function relativeTime(iso: string, now: number): string {
  const s = Math.max(0, Math.round((now - Date.parse(iso)) / 1000))
  if (s < 60) return 'just now'
  const m = Math.floor(s / 60)
  if (m < 60) return `${m} min ago`
  const h = Math.floor(m / 60)
  if (h < 24) return `${h} h ago`
  const d = Math.floor(h / 24)
  if (d < 30) return `${d} d ago`
  return shortDate(iso)
}

export function shortDate(iso: string): string {
  const d = new Date(iso)
  const sameYear = d.getFullYear() === new Date().getFullYear()
  return d.toLocaleDateString('en-US', { month: 'short', day: 'numeric', ...(sameYear ? {} : { year: 'numeric' }) })
}

export function longDateTime(iso: string): string {
  return new Date(iso).toLocaleString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  })
}

const HOUR = 3_600_000

/** NEW: detected after baseline, less than an hour ago. */
export function isNew(job: Pick<JobSummary, 'isBaseline' | 'firstSeenAt'>, now: number): boolean {
  return !job.isBaseline && now - Date.parse(job.firstSeenAt) < HOUR
}

/**
 * Freshness line on a card. Baseline jobs were already on the board when we started watching, so "detected"
 * would mislead: show the company's posted date (or when we first listed it, if it has none).
 */
export function freshnessText(job: Pick<JobSummary, 'isBaseline' | 'postedAt' | 'firstSeenAt' | 'freshAt'>, now: number) {
  if (!job.isBaseline) return `Detected ${relativeTime(job.firstSeenAt, now)}`
  if (job.postedAt) return `Posted ${shortDate(job.postedAt)}`
  return `Listed ${shortDate(job.freshAt)}`
}

export function locationText(job: Pick<JobSummary, 'location' | 'city' | 'state'>): string {
  if (job.city && job.state) return `${job.city}, ${job.state}`
  return job.location ?? job.state ?? ''
}
