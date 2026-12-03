// Screenshots of the main views, light and dark, desktop and phone.
// Needs the backend (with CYA_DEV_ENABLED=true for the live-feed shots) and `npm run dev` running.
//   node scripts/screenshots.mjs [outDir]
import { chromium } from '@playwright/test'
import { mkdir } from 'node:fs/promises'

const BASE = process.env.BASE_URL ?? 'http://localhost:5173'
const OUT = process.argv[2] ?? '../reports/screenshots'
const VIEWPORTS = { desktop: { width: 1440, height: 900 }, phone: { width: 390, height: 844 } }
const FEED = '/?category=Software%20Engineering&workMode=REMOTE'

await mkdir(OUT, { recursive: true })
const browser = await chromium.launch()

async function page(theme, vp) {
  const ctx = await browser.newContext({
    viewport: VIEWPORTS[vp],
    deviceScaleFactor: 2,
    colorScheme: theme,
    isMobile: vp === 'phone',
    hasTouch: vp === 'phone',
  })
  await ctx.addInitScript((t) => localStorage.setItem('cya-theme', t), theme)
  const p = await ctx.newPage()
  p.on('pageerror', (e) => console.error(`[${theme}/${vp}] page error:`, e.message))
  p.on('console', (m) => m.type() === 'error' && console.error(`[${theme}/${vp}] console:`, m.text()))
  return p
}

const settle = (p) => p.waitForLoadState('networkidle').then(() => p.waitForTimeout(400))
const shot = (p, name) => p.screenshot({ path: `${OUT}/${name}.png` }).then(() => console.log('saved', name))
const emit = (p, n) =>
  p.evaluate(async (n) => {
    for (let i = 0; i < n; i++) await fetch('/api/dev/emit-test-job', { method: 'POST' })
  }, n)

for (const theme of ['light', 'dark']) {
  // ---------------- desktop
  let p = await page(theme, 'desktop')
  await p.goto(BASE + FEED)
  await settle(p)
  await shot(p, `desktop-${theme}-1-feed`)

  await p.locator('article').first().click()
  await settle(p)
  await p.waitForTimeout(300)
  await shot(p, `desktop-${theme}-2-detail`)

  await p.goto(BASE + '/')
  await settle(p)
  await p.waitForSelector('text=Live', { timeout: 10_000 })
  await emit(p, 3)
  await p.waitForSelector('text=3 new jobs')
  await p.waitForTimeout(300)
  await shot(p, `desktop-${theme}-3-new-jobs-banner`)
  await p.getByText('3 new jobs').click()
  await p.waitForTimeout(500)
  await shot(p, `desktop-${theme}-4-new-jobs-inserted`)

  await p.goto(BASE + '/?tab=saved')
  await settle(p)
  await shot(p, `desktop-${theme}-5-empty-saved`)

  await p.goto(BASE + '/?q=zzzqqxx')
  await settle(p)
  await shot(p, `desktop-${theme}-6-no-results`)
  await p.context().close()

  // ---------------- phone
  p = await page(theme, 'phone')
  await p.goto(BASE + FEED)
  await settle(p)
  await shot(p, `phone-${theme}-1-feed`)

  await p.getByRole('button', { name: /^Filters/ }).click()
  await p.waitForTimeout(400)
  await shot(p, `phone-${theme}-2-filters`)
  await p.keyboard.press('Escape')
  await p.waitForTimeout(300)

  await p.locator('article').first().click()
  await settle(p)
  await p.waitForTimeout(300)
  await shot(p, `phone-${theme}-3-detail`)
  await p.context().close()
}

await browser.close()
