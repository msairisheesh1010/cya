import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { Bookmark, CheckCircle2, EyeOff, SearchX, WifiOff } from 'lucide-react'
import type { JobSummary, UserStatus } from '@/api/types'
import { useJobs, useSetStatus } from '@/api/queries'
import { useDebounced } from '@/hooks/useDebounced'
import { useHotkeys } from '@/hooks/useHotkeys'
import { useLiveJobs } from '@/hooks/useLiveJobs'
import { useMediaQuery } from '@/hooks/useMediaQuery'
import { useNow } from '@/hooks/useNow'
import { useTheme } from '@/hooks/useTheme'
import { useUrlState } from '@/hooks/useUrlState'
import { activeFilterCount, clearFilters, DEFAULT_FILTERS, toApiParams, type Tab } from '@/lib/filters'
import { cn } from '@/lib/utils'
import { Header } from '@/components/Header'
import { AlertsMenu } from '@/components/alerts/AlertsMenu'
import { fromSavedSearch } from '@/lib/savedSearch'
import { FilterPanel } from '@/components/filters/FilterPanel'
import { FeedToolbar } from '@/components/feed/FeedToolbar'
import { JobCard, JobCardSkeleton } from '@/components/feed/JobCard'
import { NewJobsBanner } from '@/components/feed/NewJobsBanner'
import { EmptyState } from '@/components/feed/EmptyState'
import { JobDetailPanel } from '@/components/detail/JobDetailPanel'
import { ShortcutsDialog } from '@/components/ShortcutsDialog'
import { Toast, type ToastMsg } from '@/components/Toast'
import { CloseButton, Sheet } from '@/components/ui/primitives'

/** Which cards belong on a tab, by their (possibly just changed) status. */
function onTab(job: JobSummary, tab: Tab) {
  return tab === 'all' ? job.userStatus !== 'HIDDEN' : job.userStatus === tab.toUpperCase()
}

const STATUS_TEXT: Record<UserStatus, string> = { SAVED: 'Saved', APPLIED: 'Marked as applied', HIDDEN: 'Hidden' }

export default function App() {
  const { filters, jobId, setFilters, setJobId } = useUrlState()
  const { pref, setPref } = useTheme()
  const now = useNow()
  const wide = useMediaQuery('(min-width: 1280px)')
  const qc = useQueryClient()

  // search box: instant locally, URL + API after 150 ms
  const [query, setQuery] = useState(filters.q)
  const debouncedQuery = useDebounced(query, 150)
  useEffect(() => {
    if (debouncedQuery !== filters.q) setFilters((f) => ({ ...f, q: debouncedQuery }), 'replace')
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [debouncedQuery])
  // Back/Forward changed the URL: follow it (adjusting state during render, not in an effect)
  const [urlQ, setUrlQ] = useState(filters.q)
  if (urlQ !== filters.q) {
    setUrlQ(filters.q)
    setQuery(filters.q)
  }

  const params = useMemo(() => toApiParams(filters), [filters])
  const viewKey = params.toString()
  const jobs = useJobs(params)
  const facets = jobs.data?.pages[0]?.facets
  const total = jobs.data?.pages[0]?.totalHits
  const live = useLiveJobs(filters, viewKey)

  // live jobs the user chose to show, until the server list includes them
  // keyed by view like the live buffer, so changing filters drops them without an effect
  const [injectedFor, setInjectedFor] = useState<{ key: string; jobs: JobSummary[] }>({ key: viewKey, jobs: [] })
  const injected = useMemo(() => (injectedFor.key === viewKey ? injectedFor.jobs : []), [injectedFor, viewKey])
  const [highlight, setHighlight] = useState<Set<number>>(new Set())

  const list = useMemo(() => {
    const seen = new Set<number>()
    const out: JobSummary[] = []
    for (const j of [...injected, ...(jobs.data?.pages.flatMap((p) => p.hits) ?? [])]) {
      if (seen.has(j.id) || !onTab(j, filters.tab)) continue
      seen.add(j.id)
      out.push(j)
    }
    return out
  }, [injected, jobs.data, filters.tab])

  const [selectedId, setSelectedId] = useState<number | null>(jobId)
  const feedRef = useRef<HTMLDivElement>(null)
  const searchRef = useRef<HTMLInputElement>(null)
  const cardRefs = useRef(new Map<number, HTMLElement>())

  const open = useCallback(
    (id: number) => {
      setSelectedId(id)
      setJobId(id)
    },
    [setJobId],
  )
  const close = useCallback(() => setJobId(null), [setJobId])

  // status changes, with Undo for Hide
  const setStatus = useSetStatus()
  const [toast, setToast] = useState<ToastMsg | null>(null)
  const changeStatus = (id: number, status: UserStatus | null) => {
    const before = list.find((j) => j.id === id)?.userStatus ?? null
    setStatus.mutate({ id, status })
    if (status) {
      setToast({
        id: Date.now(),
        text: STATUS_TEXT[status],
        action: status === 'HIDDEN' ? { label: 'Undo', run: () => setStatus.mutate({ id, status: before }) } : undefined,
      })
    }
  }

  const showNew = useCallback(() => {
    const fresh = live.take()
    if (!fresh.length) return
    setInjectedFor((cur) => ({ key: viewKey, jobs: [...fresh, ...(cur.key === viewKey ? cur.jobs : [])] }))
    setHighlight(new Set(fresh.map((j) => j.id)))
    setTimeout(() => setHighlight(new Set()), 2600)
    feedRef.current?.scrollTo({ top: 0, behavior: 'smooth' })
    void qc.invalidateQueries({ queryKey: ['jobs'] })
  }, [live, qc, viewKey])

  // infinite scroll
  const sentinel = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const el = sentinel.current
    if (!el) return
    const io = new IntersectionObserver(
      (entries) => {
        if (entries[0].isIntersecting && jobs.hasNextPage && !jobs.isFetchingNextPage) void jobs.fetchNextPage()
      },
      { root: wide || window.innerWidth >= 1024 ? feedRef.current : null, rootMargin: '600px' },
    )
    io.observe(el)
    return () => io.disconnect()
  }, [jobs, wide])

  // keyboard
  const [shortcuts, setShortcuts] = useState(false)
  const move = (delta: number) => {
    if (!list.length) return
    const i = list.findIndex((j) => j.id === selectedId)
    const next = list[Math.min(list.length - 1, Math.max(0, i < 0 ? 0 : i + delta))]
    setSelectedId(next.id)
    cardRefs.current.get(next.id)?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
    if (jobId != null) setJobId(next.id)
  }
  const target = jobId ?? selectedId
  const toggleTarget = (s: UserStatus) => {
    if (target == null) return
    const current = list.find((j) => j.id === target)?.userStatus ?? qc.getQueryData<{ userStatus: UserStatus | null }>(['job', target])?.userStatus ?? null
    changeStatus(target, current === s ? null : s)
  }
  useHotkeys({
    '/': (e) => {
      e.preventDefault()
      searchRef.current?.focus()
      searchRef.current?.select()
    },
    j: () => move(1),
    k: () => move(-1),
    ArrowDown: (e) => {
      e.preventDefault()
      move(1)
    },
    ArrowUp: (e) => {
      e.preventDefault()
      move(-1)
    },
    Enter: () => selectedId != null && open(selectedId),
    o: () => selectedId != null && open(selectedId),
    Escape: () => {
      if (document.activeElement === searchRef.current) searchRef.current?.blur()
      else if (jobId != null) close()
    },
    s: () => toggleTarget('SAVED'),
    a: () => toggleTarget('APPLIED'),
    h: () => toggleTarget('HIDDEN'),
    n: () => showNew(),
    '?': () => setShortcuts(true),
  })

  const [filtersOpen, setFiltersOpen] = useState(false)
  const activeFilters = activeFilterCount(filters)
  const summary = jobId != null ? list.find((j) => j.id === jobId) : undefined

  const detail =
    jobId != null ? (
      <JobDetailPanel key={jobId} jobId={jobId} summary={summary} now={now} onClose={close} onStatus={changeStatus} />
    ) : null

  return (
    <div className="flex h-svh flex-col">
      <Header
        ref={searchRef}
        query={query}
        onQuery={setQuery}
        stream={live.state}
        theme={pref}
        onTheme={setPref}
        onShortcuts={() => setShortcuts(true)}
        alerts={
          <AlertsMenu
            onApply={(s) => {
              const f = fromSavedSearch(s)
              setQuery(f.q)
              setFilters(() => f)
            }}
            onToast={(text) => setToast({ id: Date.now(), text })}
          />
        }
        onHome={() => {
          setQuery('')
          setFilters(() => DEFAULT_FILTERS)
          close()
        }}
      />

      <div className="flex min-h-0 flex-1">
        {/* filters: sidebar on lg+, sheet below */}
        <aside className="hidden w-[272px] shrink-0 overflow-y-auto border-r px-3 pt-3 lg:block" aria-label="Filters">
          <FilterPanel filters={filters} facets={facets} onChange={setFilters} />
        </aside>
        <Sheet open={filtersOpen} onOpenChange={setFiltersOpen} side="left" title="Filters">
          <div className="flex items-center justify-between border-b px-4 py-2">
            <span className="text-[15px] font-semibold">Filters</span>
            <CloseButton onClick={() => setFiltersOpen(false)} />
          </div>
          <div className="flex-1 overflow-y-auto px-3 pt-2">
            <FilterPanel filters={filters} facets={facets} onChange={setFilters} showTitle={false} />
          </div>
          <div className="border-t p-3">
            <button
              type="button"
              onClick={() => setFiltersOpen(false)}
              className="h-10 w-full rounded-lg bg-zinc-900 text-sm font-medium text-white dark:bg-white dark:text-zinc-900"
            >
              Show {total?.toLocaleString('en-US') ?? ''} jobs
            </button>
          </div>
        </Sheet>

        {/* feed */}
        <main ref={feedRef} className="min-w-0 flex-1 overflow-y-auto" aria-label="Jobs">
          <div className="sticky top-0 z-20">
            <FeedToolbar
              filters={filters}
              total={total}
              loading={jobs.isPlaceholderData || jobs.isFetching}
              activeFilters={activeFilters}
              onChange={setFilters}
              onOpenFilters={() => setFiltersOpen(true)}
              onSaved={(name) => setToast({ id: Date.now(), text: `Saved “${name}”` })}
            />
            <NewJobsBanner count={live.pending.length} onClick={showNew} />
          </div>

          <div className={cn('transition-opacity duration-200', jobs.isPlaceholderData && 'opacity-60')}>
            {jobs.isPending ? (
              Array.from({ length: 8 }, (_, i) => <JobCardSkeleton key={i} />)
            ) : jobs.isError ? (
              <EmptyState
                icon={<WifiOff className="size-5" />}
                title="Couldn’t load jobs"
                body={jobs.error.message}
                action={
                  <button type="button" onClick={() => jobs.refetch()} className="h-8 rounded-md border px-3 text-[13px] font-medium hover:bg-accent">
                    Try again
                  </button>
                }
              />
            ) : list.length === 0 ? (
              <Empty
                tab={filters.tab}
                filtered={activeFilters > 0 || !!filters.q || filters.fresh}
                onClear={() => {
                  setQuery('')
                  setFilters((f) => ({ ...clearFilters(f), q: '', fresh: false }))
                }}
              />
            ) : (
              <>
                {list.map((job) => (
                  <JobCard
                    key={job.id}
                    ref={(el) => {
                      if (el) cardRefs.current.set(job.id, el)
                      else cardRefs.current.delete(job.id)
                    }}
                    job={job}
                    now={now}
                    selected={selectedId === job.id}
                    open={jobId === job.id}
                    highlight={highlight.has(job.id)}
                    onOpen={() => open(job.id)}
                  />
                ))}
                <div ref={sentinel} />
                {jobs.isFetchingNextPage && Array.from({ length: 3 }, (_, i) => <JobCardSkeleton key={`more-${i}`} />)}
                {!jobs.hasNextPage && list.length > 10 && (
                  <p className="py-8 text-center text-xs text-muted-foreground">
                    {total != null && total > 10_000 ? 'Showing the first 10,000. Narrow your search to see more.' : 'That’s everything.'}
                  </p>
                )}
              </>
            )}
          </div>
        </main>

        {/* detail: docked column on wide screens, sheet below */}
        {wide ? (
          <aside
            className={cn(
              'shrink-0 overflow-hidden border-l bg-background transition-[width] duration-200 ease-out motion-reduce:transition-none',
              detail ? 'w-[min(560px,42vw)]' : 'w-0 border-l-0',
            )}
            aria-label="Job details"
          >
            <div className="h-full w-[min(560px,42vw)]">{detail}</div>
          </aside>
        ) : (
          <Sheet open={jobId != null} onOpenChange={(o) => !o && close()} side="right" title="Job details">
            {detail}
          </Sheet>
        )}
      </div>

      <ShortcutsDialog open={shortcuts} onOpenChange={setShortcuts} />
      <Toast toast={toast} onDone={() => setToast(null)} />
    </div>
  )
}

function Empty({ tab, filtered, onClear }: { tab: Tab; filtered: boolean; onClear: () => void }) {
  if (tab === 'saved')
    return <EmptyState icon={<Bookmark className="size-5" />} title="No saved jobs" body={<>Press <b>s</b> or use Save on a job to keep it here.</>} />
  if (tab === 'applied')
    return <EmptyState icon={<CheckCircle2 className="size-5" />} title="Nothing marked as applied" body={<>Press <b>a</b> after applying to track it here.</>} />
  if (tab === 'hidden')
    return <EmptyState icon={<EyeOff className="size-5" />} title="No hidden jobs" body="Jobs you hide disappear from your feed and are listed here." />
  return (
    <EmptyState
      icon={<SearchX className="size-5" />}
      title="No jobs match"
      body={filtered ? 'Try removing a filter or two, or search for something broader.' : 'New jobs appear here as soon as they are detected.'}
      action={
        filtered && (
          <button type="button" onClick={onClear} className="h-8 rounded-md border px-3 text-[13px] font-medium hover:bg-accent">
            Clear filters and search
          </button>
        )
      }
    />
  )
}
