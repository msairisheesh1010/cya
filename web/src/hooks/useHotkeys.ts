import { useEffect, useEffectEvent } from 'react'

type Handlers = Partial<Record<string, (e: KeyboardEvent) => void>>

function typing(t: EventTarget | null): boolean {
  const el = t as HTMLElement | null
  if (!el) return false
  return el.isContentEditable || ['INPUT', 'TEXTAREA', 'SELECT'].includes(el.tagName)
}

/**
 * Single-key shortcuts. Ignored while typing in a field (except Escape) and when a modifier is held, so
 * browser and OS shortcuts keep working.
 */
export function useHotkeys(handlers: Handlers) {
  // always sees the latest handlers without re-adding the listener
  const onKey = useEffectEvent((e: KeyboardEvent) => {
    if (e.metaKey || e.ctrlKey || e.altKey || e.isComposing) return
    if (typing(e.target) && e.key !== 'Escape') return
    handlers[e.key]?.(e)
  })
  useEffect(() => {
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])
}
