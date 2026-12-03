import { useCallback, useEffect, useRef, useState } from 'react'
import { parseFilters, toUrlSearch, type Filters } from '@/lib/filters'

type View = { filters: Filters; jobId: number | null }

function read(): View {
  const p = new URLSearchParams(window.location.search)
  const job = Number(p.get('job'))
  return { filters: parseFilters(window.location.search), jobId: Number.isInteger(job) && job > 0 ? job : null }
}

/**
 * The view (filters + open job) is the URL. Filter changes push a history entry, so Back undoes them;
 * typing in the search box and opening jobs replace the entry instead of flooding history.
 */
export function useUrlState() {
  const [view, setView] = useState<View>(read)
  const current = useRef(view)

  useEffect(() => {
    const onPop = () => {
      current.current = read()
      setView(current.current)
    }
    window.addEventListener('popstate', onPop)
    return () => window.removeEventListener('popstate', onPop)
  }, [])

  const commit = useCallback((next: View, mode: 'push' | 'replace') => {
    current.current = next
    const url = `${window.location.pathname}${toUrlSearch(next.filters, next.jobId)}`
    if (url !== `${window.location.pathname}${window.location.search}`) {
      if (mode === 'push') window.history.pushState(null, '', url)
      else window.history.replaceState(null, '', url)
    }
    setView(next)
  }, [])

  const setFilters = useCallback(
    (update: (f: Filters) => Filters, mode: 'push' | 'replace' = 'push') =>
      commit({ ...current.current, filters: update(current.current.filters) }, mode),
    [commit],
  )

  const setJobId = useCallback(
    (jobId: number | null) => commit({ ...current.current, jobId }, 'replace'),
    [commit],
  )

  return { filters: view.filters, jobId: view.jobId, setFilters, setJobId }
}
