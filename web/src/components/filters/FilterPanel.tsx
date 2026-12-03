import { useMemo, useState, type ReactNode } from 'react'
import { ChevronDown, Search } from 'lucide-react'
import type { FacetCounts } from '@/api/types'
import { useFacetSearch } from '@/api/queries'
import { useDebounced } from '@/hooks/useDebounced'
import {
  activeFilterCount,
  clearFilters,
  FACET_NAME,
  TAXONOMY,
  toApiParams,
  type FacetKey,
  type Filters,
  type Since,
} from '@/lib/filters'
import { label, ORDER, shortCategory } from '@/lib/format'
import { cn } from '@/lib/utils'
import { CheckRow, Segmented, Switch } from '@/components/ui/primitives'

type Props = {
  filters: Filters
  facets: FacetCounts | undefined
  onChange: (update: (f: Filters) => Filters) => void
  /** The mobile sheet has its own "Filters" heading, so the panel skips its title there. */
  showTitle?: boolean
}

const SALARY_PRESETS = [80_000, 100_000, 150_000, 200_000, 250_000]

function toggle(list: string[], v: string) {
  return list.includes(v) ? list.filter((x) => x !== v) : [...list, v]
}

export function FilterPanel({ filters, facets, onChange, showTitle = true }: Props) {
  const setFacet = (k: FacetKey, values: string[]) =>
    onChange((f) => ({ ...f, facets: { ...f.facets, [k]: values } }))
  const toggleValue = (k: FacetKey, v: string) => setFacet(k, toggle(filters.facets[k], v))
  const count = activeFilterCount(filters)

  return (
    <div className="flex flex-col gap-1 pb-8">
      <div className={cn('flex h-9 items-center justify-between px-2', !showTitle && count === 0 && 'hidden')}>
        <span className="text-[13px] font-semibold">{showTitle ? 'Filters' : ''}</span>
        {count > 0 && (
          <button
            type="button"
            onClick={() => onChange(clearFilters)}
            className="rounded text-xs font-medium text-indigo-600 hover:underline dark:text-indigo-400"
          >
            Clear all ({count})
          </button>
        )}
      </div>

      <Section title="Posted within" active={filters.since ? 1 : 0}>
        <Segmented<Since>
          label="Posted within"
          className="w-full"
          value={filters.since}
          onChange={(v) => onChange((f) => ({ ...f, since: v }))}
          options={[
            { value: '', label: 'Any time' },
            { value: '1h', label: '1h' },
            { value: '24h', label: '24h' },
            { value: '7d', label: '7d' },
          ]}
        />
      </Section>

      <Section title="Category" active={filters.facets.category.length + filters.facets.subcategory.length}>
        <CategoryFilter filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="Level" active={filters.facets.level.length}>
        <EnumFacet facet="level" k="level" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="Work mode" active={filters.facets.workMode.length + (filters.hideUnspecifiedRemote ? 1 : 0)}>
        <EnumFacet facet="workMode" k="workMode" filters={filters} facets={facets} onToggle={toggleValue} />
        <label className="mt-2 flex cursor-pointer items-start justify-between gap-3 rounded-md px-2 py-1.5 hover:bg-accent">
          <span className="text-[13px] leading-snug">
            Hide unspecified Remote
            <span className="block text-xs text-muted-foreground">“Remote” with no country stated</span>
          </span>
          <Switch
            label="Hide unspecified Remote"
            checked={filters.hideUnspecifiedRemote}
            onCheckedChange={(v) => onChange((f) => ({ ...f, hideUnspecifiedRemote: v }))}
          />
        </label>
      </Section>

      <Section title="Salary minimum" active={filters.salaryMin ? 1 : 0}>
        <SalaryFilter value={filters.salaryMin} onChange={(v) => onChange((f) => ({ ...f, salaryMin: v }))} />
      </Section>

      <Section title="Employment type" active={filters.facets.employmentType.length}>
        <EnumFacet facet="employmentType" k="employmentType" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="Visa sponsorship" active={filters.facets.sponsorship.length}>
        <EnumFacet facet="sponsorship" k="sponsorship" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="Tech" active={filters.facets.tags.length}>
        <LocalSearchFacet k="tags" placeholder="Filter technologies" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="US state" active={filters.facets.state.length}>
        <RemoteSearchFacet k="state" placeholder="Search states" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>

      <Section title="Company" active={filters.facets.company.length}>
        <RemoteSearchFacet k="company" placeholder="Search companies" filters={filters} facets={facets} onToggle={toggleValue} />
      </Section>
    </div>
  )
}

function Section({ title, active, children }: { title: string; active: number; children: ReactNode }) {
  const [open, setOpen] = useState(true)
  return (
    <section className="border-b border-border/60 py-2 last:border-0">
      <button
        type="button"
        onClick={() => setOpen((o) => !o)}
        aria-expanded={open}
        className="flex h-8 w-full items-center gap-2 rounded-md px-2 text-left text-xs font-semibold tracking-wide text-muted-foreground uppercase outline-none hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50"
      >
        <span className="flex-1">{title}</span>
        {active > 0 && (
          <span className="grid h-4 min-w-4 place-items-center rounded-full bg-indigo-600 px-1 text-[10px] text-white tabular-nums dark:bg-indigo-500">
            {active}
          </span>
        )}
        <ChevronDown className={cn('size-3.5 transition-transform duration-200', !open && '-rotate-90')} />
      </button>
      <div className={cn('grid transition-[grid-template-rows] duration-200', open ? 'grid-rows-[1fr]' : 'grid-rows-[0fr]')}>
        <div className="overflow-hidden">
          <div className="px-0.5 pt-1">{children}</div>
        </div>
      </div>
    </section>
  )
}

type FacetProps = {
  k: FacetKey
  filters: Filters
  facets: FacetCounts | undefined
  onToggle: (k: FacetKey, v: string) => void
}

function counts(facets: FacetCounts | undefined, k: FacetKey): Record<string, number> {
  return facets?.[FACET_NAME[k]] ?? {}
}

/** Fixed value set (level, work mode...): known order, every value shown even at 0. */
function EnumFacet({ facet, k, filters, facets, onToggle }: FacetProps & { facet: string }) {
  const c = counts(facets, k)
  const values = ORDER[facet] ?? Object.keys(c)
  return (
    <div>
      {values.map((v) => (
        <CheckRow
          key={v}
          label={label(facet, v)}
          count={c[v] ?? 0}
          checked={filters.facets[k].includes(v)}
          disabled={!c[v] && !filters.facets[k].includes(v) && !!facets}
          onChange={() => onToggle(k, v)}
        />
      ))}
    </div>
  )
}

/** Categories by count; a selected category shows its subcategories nested under it. */
function CategoryFilter({ filters, facets, onToggle }: Omit<FacetProps, 'k'>) {
  const [more, setMore] = useState(false)
  const cats = counts(facets, 'category')
  const subs = counts(facets, 'subcategory')
  const selected = filters.facets.category
  const ordered = useMemo(() => {
    const all = Object.keys(TAXONOMY)
    return all.sort((a, b) => (cats[b] ?? 0) - (cats[a] ?? 0))
  }, [cats])
  const visible = more ? ordered : ordered.filter((c, i) => i < 7 || selected.includes(c))
  return (
    <div>
      {visible.map((cat) => (
        <div key={cat}>
          <CheckRow
            label={<span title={cat}>{shortCategory(cat)}</span>}
            count={cats[cat] ?? 0}
            checked={selected.includes(cat)}
            disabled={!cats[cat] && !selected.includes(cat) && !!facets}
            onChange={() => onToggle('category', cat)}
          />
          {selected.includes(cat) &&
            TAXONOMY[cat]
              .filter((s) => subs[s] || filters.facets.subcategory.includes(s))
              .map((s) => (
                <CheckRow
                  key={`${cat}/${s}`}
                  indent
                  label={s}
                  count={subs[s] ?? 0}
                  checked={filters.facets.subcategory.includes(s)}
                  onChange={() => onToggle('subcategory', s)}
                />
              ))}
        </div>
      ))}
      {ordered.length > 7 && <ShowMore more={more} onClick={() => setMore((m) => !m)} />}
    </div>
  )
}

function ShowMore({ more, onClick }: { more: boolean; onClick: () => void }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className="mt-0.5 rounded px-2 py-1 text-xs font-medium text-muted-foreground hover:text-foreground"
    >
      {more ? 'Show less' : 'Show more'}
    </button>
  )
}

function FacetSearchInput({ value, onChange, placeholder }: { value: string; onChange: (v: string) => void; placeholder: string }) {
  return (
    <div className="relative mb-1">
      <Search className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground" />
      <input
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        aria-label={placeholder}
        className="h-8 w-full rounded-md border bg-transparent pr-2 pl-8 text-[13px] outline-none placeholder:text-muted-foreground focus:border-indigo-500/60 focus:ring-2 focus:ring-indigo-500/15"
      />
    </div>
  )
}

function ValueList({
  k,
  values,
  selected,
  onToggle,
  limit,
}: {
  k: FacetKey
  values: { value: string; count: number }[]
  selected: string[]
  onToggle: (k: FacetKey, v: string) => void
  limit: number
}) {
  const [more, setMore] = useState(false)
  // selected values first, so they stay visible
  const pinned = selected.map((v) => values.find((x) => x.value === v) ?? { value: v, count: 0 })
  const rest = values.filter((x) => !selected.includes(x.value))
  const shown = [...pinned, ...(more ? rest.slice(0, 60) : rest.slice(0, Math.max(0, limit - pinned.length)))]
  return (
    <div>
      {shown.map((v) => (
        <CheckRow key={v.value} label={v.value} count={v.count} checked={selected.includes(v.value)} onChange={() => onToggle(k, v.value)} />
      ))}
      {shown.length === 0 && <p className="px-2 py-1.5 text-xs text-muted-foreground">No matches</p>}
      {rest.length > limit - pinned.length && <ShowMore more={more} onClick={() => setMore((m) => !m)} />}
    </div>
  )
}

/** Tech tags: up to 200 come with the search; filter them locally. */
function LocalSearchFacet({ k, filters, facets, onToggle, placeholder }: FacetProps & { placeholder: string }) {
  const [text, setText] = useState('')
  const c = counts(facets, k)
  const values = Object.entries(c)
    .map(([value, count]) => ({ value, count }))
    .filter((v) => v.value.toLowerCase().includes(text.trim().toLowerCase()))
  return (
    <div>
      <FacetSearchInput value={text} onChange={setText} placeholder={placeholder} />
      <ValueList k={k} values={values} selected={filters.facets[k]} onToggle={onToggle} limit={8} />
    </div>
  )
}

/** Companies (thousands) and states: typing asks the server (facet search), with counts for the current view. */
function RemoteSearchFacet({ k, filters, facets, onToggle, placeholder }: FacetProps & { placeholder: string }) {
  const [text, setText] = useState('')
  const q = useDebounced(text.trim(), 150)
  const params = useMemo(() => toApiParams(filters), [filters])
  const remote = useFacetSearch(FACET_NAME[k], q, params, q.length > 0)
  const top = Object.entries(counts(facets, k)).map(([value, count]) => ({ value, count }))
  const values = q ? (remote.data ?? []) : top
  return (
    <div>
      <FacetSearchInput value={text} onChange={setText} placeholder={placeholder} />
      <ValueList k={k} values={values} selected={filters.facets[k]} onToggle={onToggle} limit={8} />
    </div>
  )
}

function SalaryFilter({ value, onChange }: { value: number | null; onChange: (v: number | null) => void }) {
  const [custom, setCustom] = useState('')
  const chip = (v: number | null, text: string) => (
    <button
      key={text}
      type="button"
      aria-pressed={value === v}
      onClick={() => onChange(v)}
      className={cn(
        'h-7 rounded-md border px-2.5 text-xs font-medium tabular-nums transition-colors outline-none focus-visible:ring-2 focus-visible:ring-ring/50',
        value === v
          ? 'border-indigo-600 bg-indigo-600 text-white dark:border-indigo-500 dark:bg-indigo-500'
          : 'text-muted-foreground hover:border-zinc-400 hover:text-foreground dark:hover:border-zinc-500',
      )}
    >
      {text}
    </button>
  )
  const isCustom = value != null && !SALARY_PRESETS.includes(value)
  return (
    <div className="px-1">
      <div className="flex flex-wrap gap-1.5">
        {chip(null, 'Any')}
        {SALARY_PRESETS.map((v) => chip(v, `$${v / 1000}k+`))}
      </div>
      <form
        className="mt-2 flex items-center gap-1.5"
        onSubmit={(e) => {
          e.preventDefault()
          const n = Number(custom.replace(/[^0-9.]/g, ''))
          if (n > 0) onChange(Math.round(n < 1000 ? n * 1000 : n))
        }}
      >
        <span className="text-xs text-muted-foreground">$</span>
        <input
          inputMode="numeric"
          value={custom}
          onChange={(e) => setCustom(e.target.value)}
          placeholder={isCustom ? `${value! / 1000}k` : 'Custom, e.g. 175k'}
          aria-label="Custom salary minimum"
          className="h-7 w-full rounded-md border bg-transparent px-2 text-xs outline-none placeholder:text-muted-foreground focus:border-indigo-500/60 focus:ring-2 focus:ring-indigo-500/15"
        />
        <button type="submit" className="h-7 rounded-md border px-2 text-xs font-medium hover:bg-accent">
          Set
        </button>
      </form>
      <p className="mt-1.5 text-[11px] leading-snug text-muted-foreground">Per year. Hourly pay counts as rate × 2,080 h.</p>
    </div>
  )
}
