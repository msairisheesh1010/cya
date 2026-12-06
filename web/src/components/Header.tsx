import { forwardRef, type ReactNode } from 'react'
import { Keyboard, Monitor, Moon, Search, Settings2, Sun, X } from 'lucide-react'
import type { StreamState } from '@/hooks/useLiveJobs'
import type { ThemePref } from '@/hooks/useTheme'
import { cn } from '@/lib/utils'
import { Kbd } from '@/components/ui/primitives'

type Props = {
  query: string
  onQuery: (q: string) => void
  stream: StreamState
  theme: ThemePref
  onTheme: (t: ThemePref) => void
  onShortcuts: () => void
  onHome: () => void
  /** The alerts bell (saved searches and notifications). */
  alerts?: ReactNode
}

const NEXT: Record<ThemePref, ThemePref> = { system: 'light', light: 'dark', dark: 'system' }

export const Header = forwardRef<HTMLInputElement, Props>(function Header(
  { query, onQuery, stream, theme, onTheme, onShortcuts, onHome, alerts },
  ref,
) {
  const ThemeIcon = theme === 'light' ? Sun : theme === 'dark' ? Moon : Monitor
  return (
    <header className="sticky top-0 z-30 flex h-14 shrink-0 items-center gap-3 border-b bg-background/90 px-3 backdrop-blur supports-[backdrop-filter]:bg-background/75 sm:gap-4 sm:px-5">
      <a
        href="/"
        onClick={(e) => {
          e.preventDefault()
          onHome()
        }}
        className="flex shrink-0 items-center gap-2 rounded-md outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
      >
        <span className="grid size-7 place-items-center rounded-lg bg-zinc-900 text-[13px] font-bold tracking-tight text-white dark:bg-white dark:text-zinc-900">
          C
        </span>
        <span className="hidden text-[15px] font-semibold tracking-tight sm:inline">Cya</span>
      </a>

      <div className="relative max-w-xl min-w-0 flex-1">
        <Search className="pointer-events-none absolute top-1/2 left-3 size-4 -translate-y-1/2 text-muted-foreground" />
        <input
          ref={ref}
          type="search"
          value={query}
          onChange={(e) => onQuery(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              if (query) onQuery('')
              else e.currentTarget.blur()
            }
          }}
          placeholder="Search title, company, tech…"
          aria-label="Search jobs"
          className="h-9 w-full rounded-lg border bg-muted/40 pr-10 pl-9 text-sm transition-colors outline-none placeholder:text-muted-foreground focus:border-indigo-500/60 focus:bg-background focus:ring-4 focus:ring-indigo-500/10 [&::-webkit-search-cancel-button]:hidden"
        />
        {query ? (
          <button
            type="button"
            aria-label="Clear search"
            onClick={() => onQuery('')}
            className="absolute top-1/2 right-2 grid size-6 -translate-y-1/2 place-items-center rounded text-muted-foreground hover:text-foreground"
          >
            <X className="size-3.5" />
          </button>
        ) : (
          <Kbd className="absolute top-1/2 right-2.5 hidden -translate-y-1/2 sm:inline-flex">/</Kbd>
        )}
      </div>

      <div className="ml-auto flex shrink-0 items-center gap-1">
        <span
          className="mr-1 hidden items-center gap-1.5 text-xs text-muted-foreground md:flex"
          title={stream === 'live' ? 'Receiving new jobs live' : 'Connecting to the live feed…'}
        >
          <span className="relative flex size-2">
            {stream === 'live' && <span className="absolute inline-flex size-full animate-ping rounded-full bg-emerald-400 opacity-60 motion-reduce:hidden" />}
            <span className={cn('relative inline-flex size-2 rounded-full', stream === 'live' ? 'bg-emerald-500' : 'bg-amber-500')} />
          </span>
          {stream === 'live' ? 'Live' : 'Connecting'}
        </span>
        {alerts}
        <a
          href="/admin"
          aria-label="Sources: add a company"
          title="Sources: add a company"
          className="grid size-8 place-items-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
        >
          <Settings2 className="size-4" />
        </a>
        <button
          type="button"
          onClick={onShortcuts}
          aria-label="Keyboard shortcuts"
          title="Keyboard shortcuts (?)"
          className="hidden size-8 place-items-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground sm:grid"
        >
          <Keyboard className="size-4" />
        </button>
        <button
          type="button"
          onClick={() => onTheme(NEXT[theme])}
          aria-label={`Theme: ${theme}. Switch to ${NEXT[theme]}`}
          title={`Theme: ${theme}`}
          className="grid size-8 place-items-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
        >
          <ThemeIcon className="size-4" />
        </button>
      </div>
    </header>
  )
})
