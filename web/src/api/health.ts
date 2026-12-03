export type Health = {
  status: 'OK' | 'DEGRADED'
  db: 'UP' | 'DOWN'
  search: 'UP' | 'DOWN'
  virtualThreads: boolean
  time: string
}

export async function fetchHealth(signal?: AbortSignal): Promise<Health> {
  const res = await fetch('/api/health', { signal })
  // 503 still carries a body describing which dependency is down.
  if (!res.ok && res.status !== 503) throw new Error(`HTTP ${res.status}`)
  return res.json()
}
