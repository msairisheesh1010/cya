import { useMemo, type ReactNode } from 'react'
import { ArrowUpRight, Bookmark, CheckCircle2, EyeOff } from 'lucide-react'
import type { JobDetail, JobSummary, Salary, UserStatus } from '@/api/types'
import { useJob } from '@/api/queries'
import { descriptionHtml } from '@/lib/sanitize'
import {
  formatAnnualEquivalent,
  formatSalary,
  freshnessText,
  isNew,
  label,
  locationText,
  longDateTime,
} from '@/lib/format'
import { cn } from '@/lib/utils'
import { Badge, CloseButton, Kbd, Skeleton } from '@/components/ui/primitives'
import { CompanyLogo } from '@/components/CompanyLogo'

type Props = {
  jobId: number
  /** The card's data, shown at once while the full job loads. */
  summary: JobSummary | undefined
  now: number
  onClose: () => void
  onStatus: (id: number, status: UserStatus | null) => void
}

function salaryOf(d: JobDetail): Salary | null {
  if (d.salaryMin == null && d.salaryMax == null) return null
  return {
    min: d.salaryMin,
    max: d.salaryMax,
    currency: d.salaryCurrency,
    period: d.salaryPeriod,
    minAnnual: d.salaryMinAnnual,
    maxAnnual: d.salaryMaxAnnual,
  }
}

export function JobDetailPanel({ jobId, summary, now, onClose, onStatus }: Props) {
  const { data: detail, isError, refetch } = useJob(jobId)
  const html = useMemo(() => descriptionHtml(detail?.description), [detail?.description])

  const title = detail?.title ?? summary?.title
  const company = detail?.company ?? summary?.company
  const status = detail?.userStatus ?? summary?.userStatus ?? null
  const salary = detail ? salaryOf(detail) : summary?.salary ?? null
  const url = detail?.url ?? summary?.url
  const level = detail ? (detail.level ?? 'NOT_SPECIFIED') : summary?.level

  const fresh = summary
    ? freshnessText(summary, now)
    : detail
      ? freshnessText(
          { isBaseline: detail.baseline, postedAt: detail.postedAt, firstSeenAt: detail.firstSeenAt, freshAt: detail.postedAt ?? detail.firstSeenAt },
          now,
        )
      : ''
  const showNew = summary ? isNew(summary, now) : detail ? isNew({ isBaseline: detail.baseline, firstSeenAt: detail.firstSeenAt }, now) : false

  const toggle = (s: UserStatus) => onStatus(jobId, status === s ? null : s)

  return (
    <div className="flex h-full flex-col">
      {/* header */}
      <div className="border-b px-5 pt-4 pb-4 sm:px-6">
        <div className="flex items-start gap-3">
          {company ? <CompanyLogo name={company} domain={detail?.companyDomain ?? summary?.companyDomain ?? null} size="lg" /> : <Skeleton className="size-11" />}
          <div className="min-w-0 flex-1">
            {title ? (
              <h2 className="text-lg leading-snug font-semibold tracking-[-0.015em]">
                {title}
                {showNew && (
                  <Badge tone="new" className="ml-2 -translate-y-0.5 align-middle">
                    NEW
                  </Badge>
                )}
              </h2>
            ) : (
              <Skeleton className="h-6 w-3/4" />
            )}
            <p className="mt-0.5 text-[13px] text-muted-foreground">
              <span className="font-medium text-foreground/80">{company}</span>
              {fresh && <> · {fresh}</>}
            </p>
          </div>
          <CloseButton onClick={onClose} />
        </div>

        <div className="mt-4 grid grid-cols-4 gap-1.5 sm:flex sm:flex-wrap sm:items-center sm:gap-2">
          {url && (
            <a
              href={url}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex h-9 items-center justify-center gap-1 rounded-lg bg-indigo-600 px-2 text-[13px] sm:gap-1.5 sm:px-4 sm:text-sm font-medium text-white shadow-sm transition-colors outline-none hover:bg-indigo-500 focus-visible:ring-4 focus-visible:ring-indigo-500/30 dark:bg-indigo-500 dark:hover:bg-indigo-400"
            >
              Apply
              <ArrowUpRight className="size-4" />
            </a>
          )}
          <ActionButton active={status === 'SAVED'} onClick={() => toggle('SAVED')} kbd="s" icon={<Bookmark className={cn('size-4', status === 'SAVED' && 'fill-current')} />}>
            {status === 'SAVED' ? 'Saved' : 'Save'}
          </ActionButton>
          <ActionButton active={status === 'APPLIED'} onClick={() => toggle('APPLIED')} kbd="a" icon={<CheckCircle2 className="size-4" />}>
            Applied
          </ActionButton>
          <ActionButton active={status === 'HIDDEN'} onClick={() => toggle('HIDDEN')} kbd="h" icon={<EyeOff className="size-4" />}>
            {status === 'HIDDEN' ? 'Hidden' : 'Hide'}
          </ActionButton>
        </div>
      </div>

      {/* body */}
      <div className="flex-1 overflow-y-auto overscroll-contain px-5 py-5 sm:px-6">
        <dl className="grid grid-cols-2 gap-x-6 gap-y-3.5 text-[13px]">
          <Field label="Salary">
            {formatSalary(salary) ?? <Muted>Not listed</Muted>}
            {formatAnnualEquivalent(salary) && <span className="block text-xs text-muted-foreground">{formatAnnualEquivalent(salary)}</span>}
          </Field>
          <Field label="Location">
            {(detail ? locationText(detail) : summary && locationText(summary)) || <Muted>Not listed</Muted>}
            {(detail?.locationConfidence ?? summary?.locationConfidence) && (
              <span className="block text-xs text-muted-foreground">{label('locationConfidence', detail?.locationConfidence ?? summary?.locationConfidence)}</span>
            )}
          </Field>
          <Field label="Work mode">{label('workMode', detail?.workMode ?? summary?.workMode)}</Field>
          <Field label="Level">{label('level', level)}</Field>
          <Field label="Employment">{label('employmentType', detail?.employmentType ?? summary?.employmentType)}</Field>
          <Field label="Visa sponsorship">{label('sponsorship', detail?.sponsorship ?? summary?.sponsorship)}</Field>
          <Field label="Category">
            {detail?.category ?? summary?.category}
            {(detail?.subcategory ?? summary?.subcategory) && (
              <span className="block text-xs text-muted-foreground">{detail?.subcategory ?? summary?.subcategory}</span>
            )}
          </Field>
          <Field label="Posted by company">{detail?.postedAt ? longDateTime(detail.postedAt) : detail ? <Muted>Not stated</Muted> : '…'}</Field>
          <Field label="First detected">
            {detail ? longDateTime(detail.firstSeenAt) : summary ? longDateTime(summary.firstSeenAt) : '…'}
            {detail?.baseline && <span className="block text-xs text-muted-foreground">Already listed when we started watching</span>}
          </Field>
          <Field label="Source">{detail ? <span className="font-mono text-xs">{detail.sourceKey}</span> : '…'}</Field>
        </dl>

        {(detail?.techTags ?? summary?.techTags ?? []).length > 0 && (
          <div className="mt-5 flex flex-wrap gap-1.5">
            {(detail?.techTags ?? summary?.techTags ?? []).map((t) => (
              <Badge key={t} tone="outline">
                {t}
              </Badge>
            ))}
          </div>
        )}

        <hr className="my-6 border-border/70" />

        {isError ? (
          <p className="text-sm text-muted-foreground">
            Couldn’t load the description.{' '}
            <button type="button" className="font-medium text-indigo-600 hover:underline dark:text-indigo-400" onClick={() => refetch()}>
              Retry
            </button>
          </p>
        ) : !detail ? (
          <div className="space-y-2.5">
            {Array.from({ length: 9 }, (_, i) => (
              <Skeleton key={i} className={cn('h-3.5', i % 4 === 3 ? 'w-2/3' : 'w-full')} />
            ))}
          </div>
        ) : html ? (
          // descriptionHtml() sanitizes with DOMPurify (basic formatting and links only)
          <div className="job-description" dangerouslySetInnerHTML={{ __html: html }} />
        ) : (
          <p className="text-sm text-muted-foreground">No description provided. Open the company’s page for details.</p>
        )}
      </div>
    </div>
  )
}

function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="min-w-0">
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="mt-0.5 font-medium break-words">{children}</dd>
    </div>
  )
}

const Muted = ({ children }: { children: ReactNode }) => <span className="font-normal text-muted-foreground">{children}</span>

function ActionButton({ active, onClick, icon, kbd, children }: { active: boolean; onClick: () => void; icon: ReactNode; kbd: string; children: ReactNode }) {
  return (
    <button
      type="button"
      aria-pressed={active}
      onClick={onClick}
      className={cn(
        'group inline-flex h-9 items-center justify-center gap-1 rounded-lg border px-2 text-[13px] font-medium whitespace-nowrap sm:gap-1.5 sm:px-3 sm:text-sm transition-colors outline-none focus-visible:ring-4 focus-visible:ring-ring/30',
        active ? 'border-indigo-600/40 bg-indigo-50 text-indigo-700 dark:border-indigo-400/40 dark:bg-indigo-500/15 dark:text-indigo-300' : 'hover:bg-accent',
      )}
    >
      {icon}
      {children}
      <Kbd className="ml-0.5 hidden h-4 min-w-4 text-[10px] sm:inline-flex">{kbd}</Kbd>
    </button>
  )
}
