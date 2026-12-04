import { useState } from 'react'
import { ArrowLeft, CheckCircle2, CircleAlert, CircleHelp, Loader2, Plus, Search } from 'lucide-react'
import {
  useAddCompany,
  useAdminStats,
  useCheckUrl,
  useCompanies,
  type CompanyRow,
  type HostLoad,
  type Outcome,
  type Resolution,
} from '@/api/admin'
import { useNow } from '@/hooks/useNow'
import { useTheme } from '@/hooks/useTheme'
import { relativeTime } from '@/lib/format'
import { cn } from '@/lib/utils'
import { Badge } from '@/components/ui/primitives'

const OUTCOME_TONE: Record<Outcome, 'success' | 'warning' | 'neutral'> = {
  RESOLVED: 'success',
  UNSUPPORTED: 'warning',
  UNRESOLVED: 'neutral',
  ERROR: 'warning',
}

const OUTCOME_TEXT: Record<Outcome, string> = {
  RESOLVED: 'Polling',
  UNSUPPORTED: 'No adapter yet',
  UNRESOLVED: 'Not detected',
  ERROR: 'Source error',
}

/** /admin: add a company by careers URL, see what was detected, and the load per host and platform. */
export default function AdminPage() {
  useTheme() // applies the saved theme
  const now = useNow()
  return (
    <div className="min-h-svh">
      <header className="sticky top-0 z-30 flex h-14 items-center gap-3 border-b bg-background/90 px-3 backdrop-blur sm:px-5">
        <a href="/" className="flex items-center gap-2 rounded-md text-sm text-muted-foreground hover:text-foreground">
          <ArrowLeft className="size-4" />
          <span className="grid size-7 place-items-center rounded-lg bg-zinc-900 text-[13px] font-bold text-white dark:bg-white dark:text-zinc-900">
            C
          </span>
        </a>
        <h1 className="text-[15px] font-semibold tracking-tight">Sources</h1>
      </header>
      <main className="mx-auto flex max-w-5xl flex-col gap-8 px-4 py-6 sm:px-6">
        <AddCompany />
        <Companies now={now} />
        <Load />
      </main>
    </div>
  )
}

function AddCompany() {
  const [url, setUrl] = useState('')
  const [name, setName] = useState('')
  const check = useCheckUrl()
  const add = useAddCompany()
  const result: Resolution | undefined = add.data ?? check.data
  const busy = check.isPending || add.isPending
  const error = add.error ?? check.error

  return (
    <section aria-labelledby="add-title" className="rounded-xl border bg-card p-4 sm:p-5">
      <h2 id="add-title" className="text-[15px] font-semibold">Add a company</h2>
      <p className="mt-1 text-[13px] text-muted-foreground">
        Paste any careers page. Cya finds the hiring platform behind it (Workday, iCIMS, Oracle, SuccessFactors…),
        checks it has jobs and starts polling. The first poll is the baseline; every job posted after it is new.
      </p>
      <form
        className="mt-4 flex flex-col gap-2 sm:flex-row"
        onSubmit={(e) => {
          e.preventDefault()
          if (!url.trim()) return
          add.reset()
          check.mutate(url.trim())
        }}
      >
        <input
          type="url"
          inputMode="url"
          required
          value={url}
          onChange={(e) => {
            setUrl(e.target.value)
            check.reset()
            add.reset()
          }}
          placeholder="https://careers.example.com"
          aria-label="Careers page URL"
          className="h-9 min-w-0 flex-[3] rounded-lg border bg-muted/40 px-3 text-sm outline-none focus:border-indigo-500/60 focus:bg-background focus:ring-4 focus:ring-indigo-500/10"
        />
        <input
          value={name}
          onChange={(e) => setName(e.target.value)}
          placeholder="Company name (optional)"
          aria-label="Company name"
          className="h-9 min-w-0 flex-[2] rounded-lg border bg-muted/40 px-3 text-sm outline-none focus:border-indigo-500/60 focus:bg-background focus:ring-4 focus:ring-indigo-500/10"
        />
        <button
          type="submit"
          disabled={busy}
          className="inline-flex h-9 items-center justify-center gap-1.5 rounded-lg border px-3 text-sm font-medium hover:bg-accent disabled:opacity-50"
        >
          {check.isPending ? <Loader2 className="size-4 animate-spin" /> : <Search className="size-4" />}
          Detect
        </button>
      </form>
      {busy && (
        <p className="mt-3 text-[13px] text-muted-foreground">
          Reading the page… sites that render in the browser can take up to a minute.
        </p>
      )}
      {error && <p className="mt-3 text-[13px] text-red-600 dark:text-red-400">{error.message}</p>}
      {result && !busy && (
        <ResultCard
          r={result}
          added={!!add.data}
          onAdd={() => add.mutate({ careersUrl: url.trim(), name: name.trim() || undefined })}
        />
      )}
    </section>
  )
}

function ResultCard({ r, added, onAdd }: { r: Resolution; added: boolean; onAdd: () => void }) {
  const d = r.detection
  const Icon = r.outcome === 'RESOLVED' ? CheckCircle2 : r.outcome === 'UNRESOLVED' ? CircleHelp : CircleAlert
  return (
    <div className="mt-4 rounded-lg border bg-muted/30 p-4 text-[13px]">
      <div className="flex flex-wrap items-center gap-2">
        <Icon className={cn('size-4', r.outcome === 'RESOLVED' ? 'text-emerald-600' : 'text-amber-600')} />
        <span className="font-medium">{d.platform ? platformLabel(d.platform) : 'No hiring platform found'}</span>
        {d.confidence && <Badge tone="outline">{d.confidence.toLowerCase()} confidence</Badge>}
        {d.usedBrowser && <Badge tone="outline">via headless browser</Badge>}
        <Badge tone={OUTCOME_TONE[r.outcome]}>{OUTCOME_TEXT[r.outcome]}</Badge>
      </div>
      {r.detail && <p className="mt-2">{r.detail}</p>}
      {r.sourceKey && (
        <p className="mt-1 text-muted-foreground">
          Source <code className="rounded bg-muted px-1">{r.sourceKey}</code>
          {d.config && ' · ' + Object.entries(d.config).map(([k, v]) => `${k}=${v}`).join(', ')}
        </p>
      )}
      {r.outcome === 'UNSUPPORTED' && (
        <p className="mt-1 text-muted-foreground">Saved as a candidate for a future adapter; nothing will be polled.</p>
      )}
      {d.evidence.length > 0 && (
        <details className="mt-2">
          <summary className="cursor-pointer text-muted-foreground">Evidence ({d.evidence.length})</summary>
          <ul className="mt-1 space-y-0.5 font-mono text-[11px] text-muted-foreground">
            {d.evidence.map((e, i) => (
              <li key={i} className="truncate" title={e.value}>
                {e.platform} · {e.where.toLowerCase().replace('_', ' ')} · {e.value}
              </li>
            ))}
            {d.notes.map((n, i) => (
              <li key={`n${i}`} className="truncate">note · {n}</li>
            ))}
          </ul>
        </details>
      )}
      <div className="mt-3">
        {added ? (
          <p className="font-medium text-emerald-700 dark:text-emerald-400">
            {r.outcome === 'RESOLVED'
              ? r.created
                ? 'Added. The baseline poll starts within seconds.'
                : 'Already registered; nothing changed.'
              : 'Recorded.'}
          </p>
        ) : (
          <button
            type="button"
            onClick={onAdd}
            className="inline-flex h-8 items-center gap-1.5 rounded-md bg-zinc-900 px-3 font-medium text-white hover:bg-zinc-800 dark:bg-white dark:text-zinc-900"
          >
            <Plus className="size-4" />
            {r.outcome === 'RESOLVED' ? 'Add and start polling' : 'Save as a candidate'}
          </button>
        )}
      </div>
    </div>
  )
}

function Companies({ now }: { now: number }) {
  const q = useCompanies()
  const rows = q.data ?? []
  const [filter, setFilter] = useState<'ALL' | Outcome>('ALL')
  const shown = filter === 'ALL' ? rows : rows.filter((r) => r.resolveStatus === filter)
  const counts = rows.reduce<Record<string, number>>((m, r) => ((m[r.resolveStatus] = (m[r.resolveStatus] ?? 0) + 1), m), {})

  return (
    <section aria-labelledby="companies-title">
      <div className="flex flex-wrap items-end justify-between gap-2">
        <h2 id="companies-title" className="text-[15px] font-semibold">Companies added by URL</h2>
        <div className="flex gap-1 text-[12px]" role="tablist" aria-label="Filter by outcome">
          {(['ALL', 'RESOLVED', 'UNSUPPORTED', 'UNRESOLVED', 'ERROR'] as const).map((f) => (
            <button
              key={f}
              type="button"
              role="tab"
              aria-selected={filter === f}
              onClick={() => setFilter(f)}
              className={cn('h-7 rounded-md px-2', filter === f ? 'bg-accent font-medium' : 'text-muted-foreground hover:bg-accent/60')}
            >
              {f === 'ALL' ? 'All' : OUTCOME_TEXT[f]} {f === 'ALL' ? rows.length : (counts[f] ?? 0)}
            </button>
          ))}
        </div>
      </div>
      <div className="mt-3 overflow-x-auto rounded-xl border">
        <table className="w-full text-left text-[13px]">
          <thead className="border-b bg-muted/40 text-[12px] text-muted-foreground">
            <tr>
              <th className="px-3 py-2 font-medium">Company</th>
              <th className="px-3 py-2 font-medium">Platform</th>
              <th className="px-3 py-2 font-medium">Status</th>
              <th className="px-3 py-2 text-right font-medium">Open IT</th>
              <th className="px-3 py-2 text-right font-medium">New IT (7d)</th>
              <th className="px-3 py-2 font-medium">Last poll</th>
            </tr>
          </thead>
          <tbody>
            {q.isPending && (
              <tr>
                <td colSpan={6} className="px-3 py-6 text-center text-muted-foreground">Loading…</td>
              </tr>
            )}
            {!q.isPending && shown.length === 0 && (
              <tr>
                <td colSpan={6} className="px-3 py-6 text-center text-muted-foreground">No companies yet. Paste a careers URL above.</td>
              </tr>
            )}
            {shown.map((r) => (
              <CompanyLine key={r.id} r={r} now={now} />
            ))}
          </tbody>
        </table>
      </div>
    </section>
  )
}

function CompanyLine({ r, now }: { r: CompanyRow; now: number }) {
  const pending = r.resolveStatus === 'RESOLVED' && !r.lastSuccessAt
  return (
    <tr className="border-b last:border-0">
      <td className="px-3 py-2">
        <div className="font-medium">{r.name}</div>
        <div className="max-w-[260px] truncate text-[12px] text-muted-foreground" title={r.resolveDetail ?? undefined}>
          {r.sourceKey ?? r.resolveDetail ?? r.domain}
        </div>
      </td>
      <td className="px-3 py-2">{r.detectedPlatform ? platformLabel(r.detectedPlatform) : '–'}</td>
      <td className="px-3 py-2">
        <Badge tone={OUTCOME_TONE[r.resolveStatus]}>{pending ? 'Baseline pending' : OUTCOME_TEXT[r.resolveStatus]}</Badge>
        {r.sourceStatus && r.sourceStatus !== 'ACTIVE' && <Badge tone="warning" className="ml-1">{r.sourceStatus.toLowerCase()}</Badge>}
      </td>
      <td className="px-3 py-2 text-right tabular-nums">{r.sourceId ? r.openItJobs.toLocaleString('en-US') : '–'}</td>
      <td className="px-3 py-2 text-right tabular-nums">{r.sourceId ? r.newItJobs7d.toLocaleString('en-US') : '–'}</td>
      <td className="px-3 py-2 text-muted-foreground">{r.lastSuccessAt ? relativeTime(r.lastSuccessAt, now) : '–'}</td>
    </tr>
  )
}

function Load() {
  const q = useAdminStats()
  if (!q.data) return null
  return (
    <section aria-labelledby="load-title" className="grid gap-6 sm:grid-cols-2">
      <LoadTable id="load-title" title="Load per platform (all tenants)" rows={q.data.projectedPlatformLoad} />
      <LoadTable title="Busiest hosts" rows={q.data.projectedLoad.slice(0, 12)} />
    </section>
  )
}

function LoadTable({ id, title, rows }: { id?: string; title: string; rows: HostLoad[] }) {
  return (
    <div>
      <h2 id={id} className="text-[15px] font-semibold">{title}</h2>
      <p className="mt-0.5 text-[12px] text-muted-foreground">Projected steady state: requests per poll ÷ poll interval, against the rate limit.</p>
      <ul className="mt-3 space-y-2">
        {rows.length === 0 && <li className="text-[13px] text-muted-foreground">No sources yet.</li>}
        {rows.map((l) => (
          <li key={l.host} className="text-[13px]">
            <div className="flex justify-between gap-2">
              <span className="truncate font-mono text-[12px]" title={l.host}>{l.host}</span>
              <span className="shrink-0 tabular-nums text-muted-foreground">
                {l.needPerSecond.toFixed(2)}/{l.limitPerSecond.toFixed(1)} req/s · {l.sources} src
              </span>
            </div>
            <div className="mt-1 h-1.5 overflow-hidden rounded-full bg-muted" role="meter" aria-valuemin={0} aria-valuemax={100}
              aria-valuenow={Math.round(l.utilization * 100)} aria-label={`${l.host} utilization`}>
              <div
                className={cn('h-full rounded-full', l.utilization > 1 ? 'bg-red-500' : l.utilization > 0.8 ? 'bg-amber-500' : 'bg-emerald-500')}
                style={{ width: `${Math.min(100, Math.max(2, l.utilization * 100))}%` }}
              />
            </div>
          </li>
        ))}
      </ul>
    </div>
  )
}

const LABELS: Record<string, string> = {
  GREENHOUSE: 'Greenhouse', LEVER: 'Lever', ASHBY: 'Ashby', WORKDAY: 'Workday', ICIMS: 'iCIMS',
  SUCCESSFACTORS: 'SAP SuccessFactors', ORACLE: 'Oracle Recruiting', TALEO: 'Oracle Taleo',
  SMARTRECRUITERS: 'SmartRecruiters', JOBVITE: 'Jobvite', WORKABLE: 'Workable', BAMBOOHR: 'BambooHR',
  PHENOM: 'Phenom', EIGHTFOLD: 'Eightfold', AVATURE: 'Avature', UKG: 'UKG', ADP: 'ADP', DAYFORCE: 'Dayforce',
  PAYLOCITY: 'Paylocity',
}

function platformLabel(p: string) {
  return LABELS[p] ?? p
}
