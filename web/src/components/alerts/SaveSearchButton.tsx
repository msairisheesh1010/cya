import { useState } from 'react'
import { Popover } from 'radix-ui'
import { BookmarkCheck, BookmarkPlus, Loader2 } from 'lucide-react'
import { useSavedSearches, useSavedSearchMutations } from '@/api/queries'
import type { Filters } from '@/lib/filters'
import { defaultName, sameSearch, toSavedSearch } from '@/lib/savedSearch'

/** "Save search": keeps the current search text and filters under a name, with alerts on by default. */
export function SaveSearchButton({ filters, onSaved }: { filters: Filters; onSaved: (name: string) => void }) {
  const [open, setOpen] = useState(false)
  const [name, setName] = useState('')
  const [alerts, setAlerts] = useState(true)
  const searches = useSavedSearches()
  const { create } = useSavedSearchMutations()
  const existing = searches.data?.find((s) => sameSearch(filters, s))

  if (existing) {
    return (
      <span className="inline-flex h-7 items-center gap-1.5 px-1 text-xs font-medium text-muted-foreground" title={`Saved as “${existing.name}”`}>
        <BookmarkCheck className="size-3.5 text-indigo-600 dark:text-indigo-400" />
        <span className="hidden max-w-40 truncate sm:inline">{existing.name}</span>
      </span>
    )
  }

  const save = (e: React.FormEvent) => {
    e.preventDefault()
    const n = name.trim() || defaultName(filters)
    create.mutate(
      { name: n, ...toSavedSearch(filters), alertsEnabled: alerts },
      {
        onSuccess: () => {
          setOpen(false)
          onSaved(n)
        },
      },
    )
  }

  return (
    <Popover.Root
      open={open}
      onOpenChange={(o) => {
        setOpen(o)
        if (o) {
          setName(defaultName(filters))
          create.reset()
        }
      }}
    >
      <Popover.Trigger asChild>
        <button
          type="button"
          className="inline-flex h-7 items-center gap-1.5 rounded-md border px-2.5 text-xs font-medium hover:bg-accent data-[state=open]:bg-accent"
        >
          <BookmarkPlus className="size-3.5" />
          Save search
        </button>
      </Popover.Trigger>
      <Popover.Portal>
        <Popover.Content
          align="start"
          sideOffset={6}
          collisionPadding={12}
          className="z-50 w-[min(320px,calc(100vw-24px))] rounded-xl border bg-popover p-3 text-popover-foreground shadow-xl outline-none data-[state=open]:animate-in data-[state=open]:fade-in-0"
        >
          <form onSubmit={save} className="space-y-3">
            <label className="block space-y-1">
              <span className="text-xs font-medium text-muted-foreground">Name</span>
              <input
                autoFocus
                value={name}
                maxLength={200}
                onChange={(e) => setName(e.target.value)}
                onFocus={(e) => e.currentTarget.select()}
                className="h-8 w-full rounded-md border bg-background px-2.5 text-[13px] outline-none focus:border-indigo-500/60 focus:ring-4 focus:ring-indigo-500/10"
              />
            </label>
            <label className="flex items-start gap-2 text-[13px]">
              <input type="checkbox" checked={alerts} onChange={(e) => setAlerts(e.target.checked)} className="mt-0.5 accent-indigo-600" />
              <span>
                Alert me about new matching jobs
                <span className="block text-xs text-muted-foreground">Alerts use the search and filters. “Posted within”, Fresh only and sort only change the view.</span>
              </span>
            </label>
            {create.isError && <p className="text-xs text-red-600">{create.error.message}</p>}
            <div className="flex justify-end gap-2">
              <button type="button" onClick={() => setOpen(false)} className="h-8 rounded-md px-3 text-[13px] hover:bg-accent">
                Cancel
              </button>
              <button
                type="submit"
                disabled={create.isPending}
                className="inline-flex h-8 items-center gap-1.5 rounded-md bg-zinc-900 px-3 text-[13px] font-medium text-white hover:bg-zinc-800 disabled:opacity-60 dark:bg-white dark:text-zinc-900"
              >
                {create.isPending && <Loader2 className="size-3.5 animate-spin" />}
                Save
              </button>
            </div>
          </form>
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  )
}
