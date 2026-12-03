import { useEffect, useEffectEvent } from 'react'
import { cn } from '@/lib/utils'

export type ToastMsg = { id: number; text: string; action?: { label: string; run: () => void } }

export function Toast({ toast, onDone }: { toast: ToastMsg | null; onDone: () => void }) {
  // a new toast restarts the 5 s timer; a new onDone function from the parent does not
  const done = useEffectEvent(() => onDone())
  useEffect(() => {
    if (!toast) return
    const t = setTimeout(done, 5000)
    return () => clearTimeout(t)
  }, [toast])
  return (
    <div className="pointer-events-none fixed inset-x-0 bottom-5 z-50 flex justify-center px-4" aria-live="polite">
      <div
        className={cn(
          'pointer-events-auto flex items-center gap-4 rounded-lg bg-zinc-900 py-2.5 pr-2.5 pl-4 text-[13px] text-white shadow-xl transition-all duration-200 dark:bg-zinc-100 dark:text-zinc-900',
          toast ? 'translate-y-0 opacity-100' : 'pointer-events-none translate-y-4 opacity-0',
        )}
      >
        <span>{toast?.text}</span>
        {toast?.action && (
          <button
            type="button"
            onClick={() => {
              toast.action!.run()
              onDone()
            }}
            className="rounded-md px-2 py-1 font-semibold text-indigo-300 hover:bg-white/10 dark:text-indigo-600 dark:hover:bg-black/5"
          >
            {toast.action.label}
          </button>
        )}
      </div>
    </div>
  )
}
