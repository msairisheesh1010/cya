import { forwardRef, memo } from 'react'
import { Bookmark, CheckCircle2, EyeOff } from 'lucide-react'
import type { JobSummary } from '@/api/types'
import { freshnessText, formatSalary, isNew, label, locationText } from '@/lib/format'
import { cn } from '@/lib/utils'
import { Badge } from '@/components/ui/primitives'
import { CompanyLogo } from '@/components/CompanyLogo'

type Props = {
  job: JobSummary
  now: number
  selected: boolean
  open: boolean
  highlight: boolean
  onOpen: () => void
}

const Dot = () => <span className="text-muted-foreground/50" aria-hidden>·</span>

export const JobCard = memo(
  forwardRef<HTMLElement, Props>(function JobCard({ job, now, selected, open, highlight, onOpen }, ref) {
    const salary = formatSalary(job.salary)
    const fresh = isNew(job, now)
    const loc = locationText(job)
    const mode = job.workMode !== 'UNKNOWN' ? label('workMode', job.workMode) : null
    const level = job.level !== 'NOT_SPECIFIED' ? label('level', job.level) : null
    return (
      <article
        ref={ref}
        data-job-id={job.id}
        aria-selected={selected}
        className={cn(
          'group relative cursor-pointer border-b px-4 py-3.5 transition-colors duration-150 sm:px-5',
          'hover:bg-accent/50',
          selected && 'bg-accent/60',
          open && 'bg-indigo-50/60 dark:bg-indigo-500/[0.08]',
          highlight && 'animate-[highlight_2.4s_ease-out]',
        )}
        onClick={onOpen}
      >
        {/* selection rail */}
        <span
          aria-hidden
          className={cn(
            'absolute inset-y-0 left-0 w-0.5 bg-indigo-600 transition-opacity dark:bg-indigo-400',
            selected || open ? 'opacity-100' : 'opacity-0',
          )}
        />
        <div className="flex gap-3.5">
          <CompanyLogo name={job.company} domain={job.companyDomain} />
          <div className="min-w-0 flex-1">
            <div className="flex items-start gap-3">
              <h3 className="min-w-0 flex-1 text-[15px] leading-snug font-semibold tracking-[-0.01em] text-foreground">
                <a
                  href={`?job=${job.id}`}
                  onClick={(e) => {
                    e.preventDefault()
                    e.stopPropagation()
                    onOpen()
                  }}
                  className="outline-none after:absolute after:inset-0 focus-visible:underline"
                >
                  {job.title}
                </a>
                {fresh && (
                  <Badge tone="new" className="relative ml-2 -translate-y-px align-middle">
                    NEW
                  </Badge>
                )}
              </h3>
              {salary && (
                <span className="shrink-0 pt-px text-[13px] font-semibold text-foreground tabular-nums">{salary}</span>
              )}
            </div>
            <div className="mt-0.5 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-[13px] text-muted-foreground">
              <span className="font-medium text-foreground/80">{job.company}</span>
              {loc && (
                <>
                  <Dot />
                  <span className="max-w-[16rem] truncate">{loc}</span>
                </>
              )}
              {mode && (
                <>
                  <Dot />
                  <span>{mode}</span>
                </>
              )}
              {level && (
                <>
                  <Dot />
                  <span>{level}</span>
                </>
              )}
            </div>
            <div className="mt-2 flex items-center gap-1.5">
              <div className="flex min-w-0 flex-1 items-center gap-1.5 overflow-hidden">
                {job.subcategory && job.subcategory !== 'General' ? (
                  <Badge tone="accent">{job.subcategory}</Badge>
                ) : (
                  job.category && <Badge tone="accent">{job.category}</Badge>
                )}
                {job.techTags.slice(0, 3).map((t) => (
                  <Badge key={t} tone="outline" className="hidden sm:inline-flex">
                    {t}
                  </Badge>
                ))}
                {job.techTags.slice(0, 2).map((t) => (
                  <Badge key={`m-${t}`} tone="outline" className="sm:hidden">
                    {t}
                  </Badge>
                ))}
              </div>
              <span className="flex shrink-0 items-center gap-2 text-xs text-muted-foreground">
                {job.userStatus === 'SAVED' && <Bookmark className="size-3.5 fill-current text-indigo-600 dark:text-indigo-400" aria-label="Saved" />}
                {job.userStatus === 'APPLIED' && <CheckCircle2 className="size-3.5 text-emerald-600 dark:text-emerald-400" aria-label="Applied" />}
                {job.userStatus === 'HIDDEN' && <EyeOff className="size-3.5" aria-label="Hidden" />}
                <span className="tabular-nums">{freshnessText(job, now)}</span>
              </span>
            </div>
          </div>
        </div>
      </article>
    )
  }),
)

export function JobCardSkeleton() {
  return (
    <div className="flex gap-3.5 border-b px-4 py-3.5 sm:px-5" aria-hidden>
      <div className="size-9 shrink-0 animate-pulse rounded-lg bg-muted motion-reduce:animate-none" />
      <div className="flex-1 space-y-2.5 pt-0.5">
        <div className="flex justify-between gap-6">
          <div className="h-4 w-3/5 animate-pulse rounded bg-muted motion-reduce:animate-none" />
          <div className="h-4 w-20 animate-pulse rounded bg-muted motion-reduce:animate-none" />
        </div>
        <div className="h-3 w-2/5 animate-pulse rounded bg-muted motion-reduce:animate-none" />
        <div className="flex gap-1.5">
          <div className="h-5 w-24 animate-pulse rounded-md bg-muted motion-reduce:animate-none" />
          <div className="h-5 w-14 animate-pulse rounded-md bg-muted motion-reduce:animate-none" />
          <div className="h-5 w-14 animate-pulse rounded-md bg-muted motion-reduce:animate-none" />
        </div>
      </div>
    </div>
  )
}
