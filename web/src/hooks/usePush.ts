import { useCallback, useEffect, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { getPushConfig, pushSubscribe, pushUnsubscribe, sendTestPush, type PushResult } from '@/api/client'

/**
 * This browser's push state:
 * - unsupported: no service workers / Push API (or not a secure origin)
 * - disabled: the server has no VAPID keys (`reason` says what to do)
 * - denied: the user blocked notifications for this site
 * - off: allowed or not yet asked, but this browser is not subscribed
 * - on: subscribed; the server has this browser's endpoint
 */
export type PushState = 'loading' | 'unsupported' | 'disabled' | 'denied' | 'off' | 'on'

const supported = () =>
  typeof window !== 'undefined' && window.isSecureContext && 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window

function keyBytes(base64url: string): Uint8Array<ArrayBuffer> {
  const b64 = base64url.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (base64url.length % 4)) % 4)
  const raw = atob(b64)
  const out = new Uint8Array(new ArrayBuffer(raw.length))
  for (let i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i)
  return out
}

function b64url(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

/** The exact error, with its DOMException name (NotAllowedError, AbortError, ...). */
function describe(e: unknown): string {
  if (e instanceof Error) return e.name && e.name !== 'Error' ? `${e.name}: ${e.message}` : e.message
  return String(e)
}

async function registration() {
  return navigator.serviceWorker.register('/sw.js', { scope: '/' })
}

export function usePush() {
  const qc = useQueryClient()
  const config = useQuery({ queryKey: ['push-config'], queryFn: getPushConfig, staleTime: 60_000 })
  const [subscribed, setSubscribed] = useState<boolean | null>(null)
  const [permission, setPermission] = useState<NotificationPermission>(() => (supported() ? Notification.permission : 'default'))
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  // is this browser already subscribed? (the subscription lives in the browser; the server only has a copy)
  useEffect(() => {
    if (!supported()) return
    let alive = true
    void (async () => {
      const reg = await navigator.serviceWorker.getRegistration('/')
      const sub = await reg?.pushManager.getSubscription()
      if (!alive) return
      // keep the server's copy in step (e.g. after the server lost it or the key changed)
      if (sub && config.data?.enabled) {
        const key = sub.options.applicationServerKey
        // a browser that doesn't report the key gets the benefit of the doubt; only a different key is stale
        if (key && b64url(new Uint8Array(key)) !== config.data.publicKey) {
          await sub.unsubscribe()
          if (alive) setSubscribed(false)
          return
        }
        try {
          await pushSubscribe(sub.toJSON())
        } catch (e) {
          // never show "on" while the server doesn't have this browser
          if (alive) {
            setSubscribed(false)
            setError(`The server refused this browser’s subscription: ${describe(e)}`)
          }
          return
        }
      }
      if (alive) setSubscribed(!!sub)
    })()
    return () => {
      alive = false
    }
  }, [config.data?.enabled, config.data?.publicKey])

  const state: PushState = !supported()
    ? 'unsupported'
    : config.isPending || subscribed === null
      ? 'loading'
      : !config.data?.enabled
        ? 'disabled'
        : permission === 'denied'
          ? 'denied'
          : subscribed
            ? 'on'
            : 'off'

  const enable = useCallback(async () => {
    setError(null)
    setBusy(true)
    try {
      const p = await Notification.requestPermission()
      setPermission(p)
      if (p !== 'granted') return
      const cfg = config.data ?? (await getPushConfig())
      if (!cfg.enabled || !cfg.publicKey) throw new Error(cfg.reason ?? 'Push is not set up on the server')
      const reg = await registration()
      await navigator.serviceWorker.ready
      const sub =
        (await reg.pushManager.getSubscription()) ??
        (await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: keyBytes(cfg.publicKey) }))
      const saved = await pushSubscribe(sub.toJSON())
      qc.setQueryData(['push-config'], saved)
      setSubscribed(true)
    } catch (e) {
      // Brave: push needs "Use Google services for push messaging" (brave://settings/privacy)
      const msg = describe(e)
      setError(/push service|AbortError|registration failed/i.test(msg) ? `${msg}. In Brave, turn on “Use Google services for push messaging” in brave://settings/privacy.` : msg)
    } finally {
      setBusy(false)
    }
  }, [config.data, qc])

  const disable = useCallback(async () => {
    setError(null)
    setBusy(true)
    try {
      const reg = await navigator.serviceWorker.getRegistration('/')
      const sub = await reg?.pushManager.getSubscription()
      if (sub) {
        const saved = await pushUnsubscribe(sub.endpoint)
        await sub.unsubscribe()
        qc.setQueryData(['push-config'], saved)
      }
      setSubscribed(false)
    } catch (e) {
      setError(describe(e))
    } finally {
      setBusy(false)
    }
  }, [qc])

  const test = useCallback(async (): Promise<PushResult | null> => {
    setError(null)
    setBusy(true)
    try {
      const r = await sendTestPush()
      void qc.invalidateQueries({ queryKey: ['push-config'] })
      return r
    } catch (e) {
      setError(describe(e))
      return null
    } finally {
      setBusy(false)
    }
  }, [qc])

  return { state, reason: config.data?.reason ?? null, devices: config.data?.subscriptions ?? 0, busy, error, enable, disable, test }
}
