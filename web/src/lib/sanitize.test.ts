// @vitest-environment jsdom
import { describe, expect, it } from 'vitest'
import { descriptionHtml, sanitizeHtml, textToHtml } from './sanitize'

const container = (html: string) => {
  const div = document.createElement('div')
  div.innerHTML = html
  return div
}

describe('sanitizeHtml', () => {
  it('removes scripts, event handlers, styles, iframes and dangerous URLs', () => {
    const payload = `
      <p onclick="steal()">Hello <img src=x onerror="alert(1)"><script>alert('xss')</script></p>
      <iframe src="https://evil.test"></iframe>
      <svg><animate onbegin="alert(1)"/></svg>
      <a href="javascript:alert(document.cookie)">click</a>
      <a href=" JaVaScRiPt:alert(1)">spaced</a>
      <a href="data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==">data</a>
      <form action="https://evil.test"><input name="pw"><button>Go</button></form>
      <style>body{display:none}</style>
      <div style="background:url(javascript:alert(1))">styled</div>
      <math><mi xlink:href="javascript:alert(1)">m</mi></math>
      <noscript><p title="</noscript><img src=x onerror=alert(1)>"></noscript>
      <a href="https://jobs.example.com/apply" target="_self" rel="opener">Apply</a>`
    const html = sanitizeHtml(payload)
    const el = container(html)

    expect(html).not.toMatch(/<script|onerror|onclick|onbegin|<iframe|<svg|<style|<form|<input|<img|<math|style=/i)
    expect(html.toLowerCase()).not.toContain('javascript:')
    expect(html).not.toContain('data:text/html')

    // no link in the payload keeps an href (DOMPurify also drops everything after the mXSS tricks)
    expect([...el.querySelectorAll('a[href]')]).toEqual([])
    expect(el.textContent).toContain('Hello')
  })

  it('keeps only http(s) and mailto links, always in a new tab without opener', () => {
    const html = sanitizeHtml(
      '<a href="https://jobs.example.com/apply" target="_self" rel="opener">Apply</a>' +
        '<a href="mailto:jobs@example.com">Mail</a>' +
        '<a href="javascript:alert(1)">js</a>' +
        '<a href=" JaVaScRiPt:alert(1)">spaced</a>' +
        '<a href="data:text/html,x">data</a>' +
        '<a href="vbscript:msgbox(1)">vb</a>',
    )
    const links = [...container(html).querySelectorAll('a')]
    expect(links.map((a) => a.getAttribute('href'))).toEqual([
      'https://jobs.example.com/apply',
      'mailto:jobs@example.com',
      null,
      null,
      null,
      null,
    ])
    for (const a of links) {
      expect(a.getAttribute('target')).toBe('_blank')
      expect(a.getAttribute('rel')).toBe('noopener noreferrer')
    }
    expect(container(html).textContent).toBe('ApplyMailjsspaceddatavb')
  })

  it('keeps basic formatting', () => {
    const html = sanitizeHtml('<h4>Role</h4><p><strong>Bold</strong> and <em>italic</em></p><ul><li>One</li></ul>')
    expect(html).toBe('<h4>Role</h4><p><strong>Bold</strong> and <em>italic</em></p><ul><li>One</li></ul>')
  })

  it('drops attributes outside the allow-list', () => {
    expect(sanitizeHtml('<p class="x" id="y" data-x="1">t</p>')).toBe('<p>t</p>')
  })
})

describe('textToHtml', () => {
  it('escapes text so plain descriptions cannot inject markup', () => {
    const html = descriptionHtml('Use <script>alert(1)</script> & "quotes"\n\nhttps://example.com/jobs?id=1')
    expect(html).not.toContain('<script')
    expect(html).toContain('&lt;script&gt;')
    expect(html).toContain('<a href="https://example.com/jobs?id=1" target="_blank" rel="noopener noreferrer">')
  })

  it('makes paragraphs, headings and bullet lists', () => {
    const html = textToHtml('About the role\n\nYou will build things.\n\nRequirements:\n- Go\n- SQL')
    expect(html).toBe(
      '<h4>About the role</h4><p>You will build things.</p><p><strong>Requirements:</strong></p><ul><li>Go</li><li>SQL</li></ul>',
    )
  })

  it('sanitizes real HTML descriptions too', () => {
    expect(descriptionHtml('<p>Hi<img src=x onerror=alert(1)></p>')).toBe('<p>Hi</p>')
  })
})
