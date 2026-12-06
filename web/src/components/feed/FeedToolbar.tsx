import { SlidersHorizontal } from 'lucide-react'
import type { Filters, Sort, Tab } from '@/lib/filters'
import { formatCount } from '@/lib/format'
import { cn } from '@/lib/utils'
import { Segmented, Switch } from '@/components/ui/primitives'
import { SaveSearchButton } from '@/components/alerts/SaveSearchButton'

const TABS: { value: Tab; label: string }[] = [
  { value: 'all', label: 'All' },
  { value: 'saved', label: 'Saved' },
  { value: 'applied', label: 'Applied' },
  { value: 'hidden', label: 'Hidden' },
]

export function FeedToolbar({
  filters,
  total,
  loading,
  activeFilters,
  onChange,
  onOpenFilters,
  onSaved,
}: {
  filters: Filters
  total: number | undefined
  loading: boolean
  activeFilters: number
  onChange: (update: (f: Filters) => Filters) => void
  onOpenFilters: () => void
  onSaved: (name: string) => void
}) {
  return (
    <div className="border-b bg-background/85 backdrop-blur supports-[backdrop-filter]:bg-background/70">
      <div className="flex items-end gap-1 overflow-x-auto px-3 sm:px-4" role="tablist" aria-label="Lists">
        {TABS.map((t) => (
          <button
            key={t.value}
            type="button"
            role="tab"
            aria-selected={filters.tab === t.value}
            onClick={() => onChange((f) => ({ ...f, tab: t.value }))}
            className={cn(
              'relative h-10 shrink-0 px-2.5 text-[13px] font-medium transition-colors outline-none focus-visible:text-foreground',
              filters.tab === t.value ? 'text-foreground' : 'text-muted-foreground hover:text-foreground',
            )}
          >
            {t.label}
            <span
              className={cn(
                'absolute inset-x-2 -bottom-px h-0.5 rounded-full bg-foreground transition-opacity',
                filters.tab === t.value ? 'opacity-100' : 'opacity-0',
              )}
            />
          </button>
        ))}
      </div>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2 border-t px-4 py-2 sm:px-5">
        <button
          type="button"
          onClick={onOpenFilters}
          className="inline-flex h-7 items-center gap-1.5 rounded-md border px-2.5 text-xs font-medium hover:bg-accent lg:hidden"
        >
          <SlidersHorizontal className="size-3.5" />
          Filters
          {activeFilters > 0 && (
            <span className="grid h-4 min-w-4 place-items-center rounded-full bg-indigo-600 px-1 text-[10px] text-white dark:bg-indigo-500">
              {activeFilters}
            </span>
          )}
        </button>
        <p className={cn('text-[13px] text-muted-foreground tabular-nums transition-opacity', loading && 'opacity-60')} aria-live="polite">
          {total == null ? ' ' : <><span className="font-semibold text-foreground">{formatCount(total)}</span> {total === 1 ? 'job' : 'jobs'}</>}
        </p>
        {filters.tab === 'all' && <SaveSearchButton filters={filters} onSaved={onSaved} />}
        <div className="ml-auto flex items-center gap-3">
          <label className="flex cursor-pointer items-center gap-2 text-xs font-medium text-muted-foreground select-none" title="Only jobs detected after we started watching their board">
            <Switch label="Fresh only" checked={filters.fresh} onCheckedChange={(v) => onChange((f) => ({ ...f, fresh: v }))} />
            Fresh only
          </label>
          <Segmented<Sort>
            label="Sort"
            value={filters.sort}
            onChange={(v) => onChange((f) => ({ ...f, sort: v }))}
            options={[
              { value: 'newest', label: 'Newest' },
              { value: 'salary', label: 'Salary' },
            ]}
          />
        </div>
      </div>
    </div>
  )
}
