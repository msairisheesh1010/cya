/*
 * Cya service worker: shows Web Push notifications and opens the job (or search) when one is clicked.
 * Plain JS in public/ so it is served as-is at /sw.js, with the whole app as its scope.
 *
 * Payload from the server (decrypted by the browser):
 *   { kind: "job" | "group" | "test", title, body, url, tag, count? }
 */

self.addEventListener('install', () => self.skipWaiting())
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()))

self.addEventListener('push', (event) => {
  let data = {}
  try {
    data = event.data ? event.data.json() : {}
  } catch {
    data = { title: 'Cya', body: event.data ? event.data.text() : '' }
  }
  const title = data.title || 'New job on Cya'
  event.waitUntil(
    self.registration.showNotification(title, {
      body: data.body || '',
      // one notification per job or per search group; a repeat replaces it quietly
      tag: data.tag || undefined,
      icon: '/favicon.svg',
      badge: '/favicon.svg',
      timestamp: Date.now(),
      data: { url: data.url || '/', kind: data.kind || 'job' },
    }),
  )
})

self.addEventListener('notificationclick', (event) => {
  event.notification.close()
  const target = new URL(event.notification.data?.url || '/', self.location.origin)
  event.waitUntil(
    (async () => {
      const tabs = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
      // reuse a Cya tab on the same origin, else open one (the job URL may be the deployed app's)
      const tab = tabs.find((c) => new URL(c.url).origin === target.origin)
      if (tab) {
        try {
          await tab.focus()
          if ('navigate' in tab) {
            await tab.navigate(target.href)
            return
          }
        } catch {
          // fall through to a new window
        }
      }
      await self.clients.openWindow(target.href)
    })(),
  )
})

// the browser rotated the subscription: hand the new one to the server
self.addEventListener('pushsubscriptionchange', (event) => {
  event.waitUntil(
    (async () => {
      const old = event.oldSubscription
      const sub =
        event.newSubscription ||
        (old && (await self.registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: old.options.applicationServerKey })))
      if (old) await fetch('/api/push/unsubscribe', post({ endpoint: old.endpoint })).catch(() => {})
      if (sub) await fetch('/api/push/subscribe', post(sub.toJSON())).catch(() => {})
    })(),
  )
})

function post(body) {
  return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
}
