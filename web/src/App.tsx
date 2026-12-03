import { useEffect, useState } from 'react'
import { fetchHealth, type Health } from '@/api/health'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'

function Dot({ up }: { up: boolean }) {
  return <span className={cn('inline-block size-2 rounded-full', up ? 'bg-emerald-500' : 'bg-red-500')} />
}

export default function App() {
  const [health, setHealth] = useState<Health | null>(null)
  const [error, setError] = useState<string | null>(null)

  const check = () => fetchHealth().then(setHealth).catch((e: Error) => setError(e.message))
  const load = () => {
    setError(null)
    check()
  }
  useEffect(() => {
    check()
  }, [])

  return (
    <main className="grid min-h-svh place-items-center p-6">
      <div className="w-full max-w-sm rounded-xl border bg-card p-6 shadow-sm">
        <h1 className="text-xl font-semibold tracking-tight">Cya</h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Real-time US IT jobs, direct from company career sites.
        </p>

        <div className="mt-5 space-y-2 text-sm">
          {error && <p className="text-destructive">Backend unreachable: {error}</p>}
          {health && (
            <>
              <div className="flex items-center gap-2"><Dot up={health.db === 'UP'} /> PostgreSQL</div>
              <div className="flex items-center gap-2"><Dot up={health.search === 'UP'} /> Meilisearch</div>
              <div className="flex items-center gap-2"><Dot up={health.virtualThreads} /> Virtual threads</div>
            </>
          )}
          {!health && !error && <p className="text-muted-foreground">Checking backend…</p>}
        </div>

        <Button className="mt-6 w-full" variant="outline" onClick={load}>Re-check</Button>
      </div>
    </main>
  )
}
