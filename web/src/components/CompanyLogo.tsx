import { useState, type CSSProperties } from 'react'
import { cn } from '@/lib/utils'

const HUES = [210, 250, 280, 330, 15, 35, 150, 175, 195]

function hue(name: string) {
  let h = 0
  for (let i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) >>> 0
  return HUES[h % HUES.length]
}

/**
 * Company mark. A letter avatar always renders (stable colour per company); if the company's own domain is
 * known, its favicon is loaded straight from that site and replaces the avatar once it loads. No third-party
 * favicon service, so company lists are not shared with anyone.
 */
export function CompanyLogo({ name, domain, size = 'md' }: { name: string; domain: string | null; size?: 'md' | 'lg' }) {
  const [loaded, setLoaded] = useState(false)
  const [failed, setFailed] = useState(false)
  const usable = domain && domain !== 'null' && domain.includes('.')
  const letter = (name.trim()[0] ?? '?').toUpperCase()
  const h = hue(name)
  return (
    <span
      className={cn(
        'relative grid shrink-0 place-items-center overflow-hidden rounded-lg border font-semibold select-none',
        size === 'md' ? 'size-9 text-sm' : 'size-11 text-base',
        // the hue comes from the name; lightness flips in dark mode so the avatar doesn't glare
        loaded
          ? 'bg-white'
          : 'bg-[oklch(0.95_0.03_var(--h))] text-[oklch(0.45_0.12_var(--h))] dark:border-white/10 dark:bg-[oklch(0.3_0.06_var(--h))] dark:text-[oklch(0.85_0.1_var(--h))]',
      )}
      style={{ '--h': h } as CSSProperties}
      aria-hidden
    >
      {!loaded && letter}
      {usable && !failed && (
        <img
          src={`https://${domain}/favicon.ico`}
          alt=""
          loading="lazy"
          referrerPolicy="no-referrer"
          onLoad={(e) => (e.currentTarget.naturalWidth > 1 ? setLoaded(true) : setFailed(true))}
          onError={() => setFailed(true)}
          className={cn('absolute inset-0 m-auto size-5', !loaded && 'opacity-0')}
        />
      )}
    </span>
  )
}
