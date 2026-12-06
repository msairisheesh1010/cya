import { useState } from 'react'
import { Popover } from 'radix-ui'
import { Bell, BellOff, BellRing, Loader2, Send, Trash2 } from 'lucide-react'
import { useSavedSearches, useSavedSearchMutations } from '@/api/queries'
import { usePush, type PushState } from '@/hooks/usePush'
import type { SavedSearch } from '@/lib/savedSearch'
import { cn } from '@/lib/utils'
import { Switch } from '@/components/ui/primitives'

const STATE_TEXT: Record<PushState, string> = {
  loading: 'Checking this browser…',
  unsupported: 'This browser can’t receive push notifications here (it needs https or localhost).',
  disabled: 'Push is not set up on the server.',
  denied: 'Notifications are blocked for this site. Allow them in the browser’s site settings, then reload.',
  off: 'Get a notification when a new job matches a saved search with alerts on.',
  on: 'This browser gets a notification for every new match.',
}

/** Header bell: this browser's notifications, and the saved searches with their alert toggles. */
export function AlertsMenu({ onApply, onToast }: { onApply: (s: SavedSearch) => void; onToast: (text: string) => void }) {
  const [open, setOpen] = useState(false)
  const push = usePush()
  const searches = useSavedSearches()
  const { update, remove } = useSavedSearchMutations()
  const alerting = searches.data?.filter((s) => s.alertsEnabled).length ?? 0
  const Icon = push.state === 'on' ? BellRing : push.state === 'denied' || push.state === 'unsupported' ? BellOff : Bell

  const test = async () => {
    const r = await push.test()
    if (r) onToast(r.sent ? `Test sent to ${r.sent} browser${r.sent === 1 ? '' : 's'}` : 'No browser accepted the test')
  }

  return (
    <Popover.Root open={open} onOpenChange={setOpen}>
      <Popover.Trigger asChild>
        <button
          type="button"
          aria-label="Alerts and saved searches"
          title="Alerts and saved searches"
          className="relative grid size-8 place-items-center rounded-md text-muted-foreground transition-colors hover:bg-accent hover:text-foreground data-[state=open]:bg-accent data-[state=open]:text-foreground"
        >
          <Icon className="size-4" />
          {push.state === 'on' && alerting > 0 && <span className="absolute top-1.5 right-1.5 size-1.5 rounded-full bg-indigo-500" />}
        </button>
      </Popover.Trigger>
      <Popover.Portal>
        <Popover.Content
          align="end"
          sideOffset={8}
          collisionPadding={12}
          className="z-50 w-[min(380px,calc(100vw-24px))] rounded-xl border bg-popover text-popover-foreground shadow-xl outline-none data-[state=open]:animate-in data-[state=open]:fade-in-0 data-[state=open]:zoom-in-95"
        >
          <section className="space-y-3 border-b p-4">
            <div className="flex items-center justify-between gap-3">
              <h2 className="text-sm font-semibold">Notifications</h2>
              {push.state === 'on' && <span className="text-xs text-emerald-600 dark:text-emerald-400">On in this browser</span>}
            </div>
            <p className="text-[13px] text-muted-foreground">
              {push.state === 'disabled' && push.reason ? push.reason : STATE_TEXT[push.state]}
            </p>
            {(push.state === 'off' || push.state === 'on') && (
              <div className="flex flex-wrap gap-2">
                {push.state === 'off' ? (
                  <button
                    type="button"
                    disabled={push.busy}
                    onClick={() => void push.enable()}
                    className="inline-flex h-8 items-center gap-1.5 rounded-md bg-zinc-900 px-3 text-[13px] font-medium text-white hover:bg-zinc-800 disabled:opacity-60 dark:bg-white dark:text-zinc-900 dark:hover:bg-zinc-200"
                  >
                    {push.busy ? <Loader2 className="size-3.5 animate-spin" /> : <BellRing className="size-3.5" />}
                    Enable notifications
                  </button>
                ) : (
                  <>
                    <button
                      type="button"
                      disabled={push.busy}
                      onClick={() => void test()}
                      className="inline-flex h-8 items-center gap-1.5 rounded-md border px-3 text-[13px] font-medium hover:bg-accent disabled:opacity-60"
                    >
                      {push.busy ? <Loader2 className="size-3.5 animate-spin" /> : <Send className="size-3.5" />}
                      Send test notification
                    </button>
                    <button
                      type="button"
                      disabled={push.busy}
                      onClick={() => void push.disable()}
                      className="h-8 rounded-md px-2.5 text-[13px] text-muted-foreground hover:bg-accent hover:text-foreground disabled:opacity-60"
                    >
                      Turn off here
                    </button>
                  </>
                )}
              </div>
            )}
            {push.error && <p className="rounded-md bg-red-500/10 px-2.5 py-1.5 text-xs text-red-700 dark:text-red-300">{push.error}</p>}
            {push.devices > 0 && (
              <p className="text-xs text-muted-foreground">
                {push.devices} browser{push.devices === 1 ? '' : 's'} subscribed. More than 5 matches in a minute arrive as one notification.
              </p>
            )}
          </section>

          <section className="p-2">
            <h2 className="px-2 pt-1 pb-2 text-sm font-semibold">Saved searches</h2>
            {searches.isPending ? (
              <p className="px-2 pb-2 text-[13px] text-muted-foreground">Loading…</p>
            ) : searches.isError ? (
              <p className="px-2 pb-2 text-[13px] text-red-600">{searches.error.message}</p>
            ) : !searches.data.length ? (
              <p className="px-2 pb-3 text-[13px] text-muted-foreground">
                None yet. Set up a search and filters, then use <b className="font-medium text-foreground">Save search</b> above the list.
              </p>
            ) : (
              <ul className="max-h-[50svh] overflow-y-auto">
                {searches.data.map((s) => (
                  <li key={s.id} className="group flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-accent/60">
                    <button
                      type="button"
                      onClick={() => {
                        onApply(s)
                        setOpen(false)
                      }}
                      className="min-w-0 flex-1 truncate text-left text-[13px] font-medium outline-none hover:underline focus-visible:underline"
                      title={`Show “${s.name}”`}
                    >
                      {s.name}
                    </button>
                    <button
                      type="button"
                      aria-label={`Delete “${s.name}”`}
                      title="Delete"
                      onClick={() => remove.mutate(s.id)}
                      className="grid size-7 place-items-center rounded text-muted-foreground opacity-0 transition-opacity group-hover:opacity-100 hover:text-red-600 focus-visible:opacity-100"
                    >
                      <Trash2 className="size-3.5" />
                    </button>
                    <label className={cn('flex items-center gap-1.5 text-xs', s.alertsEnabled ? 'text-foreground' : 'text-muted-foreground')}>
                      <Switch
                        label={`Alerts for “${s.name}”`}
                        checked={s.alertsEnabled}
                        onCheckedChange={(v) => update.mutate({ id: s.id, name: s.name, query: s.query, filters: s.filters, alertsEnabled: v })}
                      />
                      Alert
                    </label>
                  </li>
                ))}
              </ul>
            )}
            {alerting > 0 && push.state !== 'on' && push.state !== 'loading' && (
              <p className="mx-2 mt-1 mb-2 text-xs text-amber-700 dark:text-amber-400">
                {alerting} search{alerting === 1 ? ' has' : 'es have'} alerts on, but this browser won’t show them until notifications are enabled.
              </p>
            )}
          </section>
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  )
}
