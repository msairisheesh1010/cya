import { ArrowUp } from 'lucide-react'
import { cn } from '@/lib/utils'

/** Sticky pill: new jobs wait here instead of pushing the list down while you read. */
export function NewJobsBanner({ count, onClick }: { count: number; onClick: () => void }) {
  return (
    <div className="pointer-events-none sticky top-2 z-10 flex h-0 justify-center" aria-live="polite">
      <button
        type="button"
        onClick={onClick}
        tabIndex={count ? 0 : -1}
        className={cn(
          'pointer-events-auto mt-1 inline-flex h-8 items-center gap-1.5 rounded-full bg-indigo-600 px-3.5 text-[13px] font-medium text-white shadow-lg shadow-indigo-600/25 transition-all duration-200 outline-none hover:bg-indigo-500 focus-visible:ring-4 focus-visible:ring-indigo-500/30 dark:bg-indigo-500 dark:hover:bg-indigo-400',
          count ? 'translate-y-0 opacity-100' : 'pointer-events-none -translate-y-3 opacity-0',
        )}
      >
        <ArrowUp className="size-3.5" />
        {count} new {count === 1 ? 'job' : 'jobs'}
      </button>
    </div>
  )
}
