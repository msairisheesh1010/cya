import { useEffect, useState } from 'react'

/** Current time, refreshed every 30 s, so "Detected 3 min ago" and NEW badges stay right. */
export function useNow(intervalMs = 30_000): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), intervalMs)
    return () => clearInterval(t)
  }, [intervalMs])
  return now
}
