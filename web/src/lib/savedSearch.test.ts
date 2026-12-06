import { describe, expect, it } from 'vitest'
import { DEFAULT_FILTERS, parseFilters, toApiParams, type Filters } from './filters'
import { defaultName, fromSavedSearch, sameSearch, savedSearchParams, toSavedSearch } from './savedSearch'

const view = (search: string): Filters => parseFilters(search)

describe('saved searches', () => {
  it('store the view with API keys, without tab or job', () => {
    const f = view('?q=%20rust%20&category=Software%20Engineering&level=SENIOR,STAFF_PLUS&remote=specified&salaryMin=150000&since=24h&fresh=true&sort=salary&tab=saved&job=42')
    expect(toSavedSearch(f)).toEqual({
      query: 'rust',
      filters: {
        category: 'Software Engineering',
        level: 'SENIOR,STAFF_PLUS',
        salaryMin: '150000',
        locationConfidence: 'US_EXPLICIT,US_FROM_OFFICE',
        since: '24h',
        fresh: 'true',
        sort: 'salary',
      },
    })
  })

  it('open the same view again (on the All tab)', () => {
    const f = view('?q=rust&workMode=REMOTE&tags=Rust,Go&remote=specified&salaryMin=120000&sort=salary&tab=applied')
    const back = fromSavedSearch(toSavedSearch(f))
    expect(back).toEqual({ ...f, tab: 'all' })
    expect(toApiParams(back).get('locationConfidence')).toBe('US_EXPLICIT,US_FROM_OFFICE')
  })

  it('accept arrays saved by other clients and ignore a q filter when query is set', () => {
    const s = { query: 'ml', filters: { category: ['AI/ML', 'Data'] as unknown as string, q: 'other' } }
    expect(savedSearchParams(s).toString()).toBe('q=ml&category=AI%2FML%2CData')
    expect(fromSavedSearch(s).facets.category).toEqual(['AI/ML', 'Data'])
  })

  it('a notification link with API keys opens the right view', () => {
    expect(view('?locationConfidence=US_EXPLICIT,US_FROM_OFFICE').hideUnspecifiedRemote).toBe(true)
    expect(view('?locationConfidence=REMOTE_UNSPECIFIED').hideUnspecifiedRemote).toBe(false)
  })

  it('know when the view is already saved, whatever the tab or order', () => {
    const saved = { query: null, filters: { level: 'SENIOR', category: 'Data' } }
    expect(sameSearch(view('?category=Data&level=SENIOR&tab=hidden'), saved)).toBe(true)
    expect(sameSearch(view('?category=Data'), saved)).toBe(false)
  })

  it('get a readable default name', () => {
    expect(defaultName(DEFAULT_FILTERS)).toBe('All IT jobs')
    expect(defaultName(view('?q=kafka&category=Data&subcategory=Data%20Engineering&level=SENIOR&workMode=REMOTE,HYBRID&state=TX&salaryMin=150000')))
      .toBe('“kafka” · Data Engineering · Senior · Remote +1 · TX · $150k+')
  })
})
