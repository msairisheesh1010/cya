import DOMPurify from 'dompurify'

/**
 * Job descriptions come from thousands of third-party career sites, so whatever we render is untrusted.
 * Everything goes through DOMPurify with a small allow-list: basic formatting and links only. Links always
 * open in a new tab with rel="noopener noreferrer"; only http(s) and mailto links survive.
 */
const ALLOWED_TAGS = ['p', 'br', 'strong', 'b', 'em', 'i', 'u', 'ul', 'ol', 'li', 'h3', 'h4', 'blockquote', 'a', 'code', 'pre']
const ALLOWED_ATTR = ['href']
const SAFE_URL = /^(?:https?:|mailto:)/i

let hooked = false
function ensureHooks() {
  if (hooked) return
  hooked = true
  DOMPurify.addHook('afterSanitizeAttributes', (node) => {
    if (node.tagName === 'A') {
      const href = node.getAttribute('href') ?? ''
      if (!SAFE_URL.test(href.trim())) node.removeAttribute('href')
      node.setAttribute('target', '_blank')
      node.setAttribute('rel', 'noopener noreferrer')
    }
  })
}

export function sanitizeHtml(html: string): string {
  ensureHooks()
  return DOMPurify.sanitize(html, {
    ALLOWED_TAGS,
    ALLOWED_ATTR,
    ALLOW_DATA_ATTR: false,
    // target/rel are added by the hook after the allow-list is applied
    ADD_ATTR: ['target', 'rel'],
  })
}

const escape = (s: string) =>
  s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;')

const URL_RE = /\bhttps?:\/\/[^\s<>"')]+[^\s<>"').,;:!?]/g
const BULLET_RE = /^\s*(?:[-*•·▪◦‣]|\d{1,2}[.)])\s+/

/**
 * The backend stores descriptions as plain text (line breaks kept). Turn that into simple HTML: paragraphs,
 * bullet lists and clickable links. Text is escaped first; the result still goes through sanitizeHtml.
 */
export function textToHtml(text: string): string {
  const blocks = text.replace(/\r\n?/g, '\n').split(/\n{2,}/)
  const out: string[] = []
  for (const block of blocks) {
    const lines = block.split('\n').map((l) => l.trim()).filter(Boolean)
    if (!lines.length) continue
    const linkify = (l: string) => escape(l).replace(URL_RE, (u) => `<a href="${u}">${u}</a>`)
    if (lines.length > 1 && lines.slice(1).every((l) => BULLET_RE.test(l))) {
      // a list, optionally under a lead-in line ("Requirements:")
      const hasHead = !BULLET_RE.test(lines[0])
      if (hasHead) out.push(`<p><strong>${linkify(lines[0])}</strong></p>`)
      const items = hasHead ? lines.slice(1) : lines
      out.push(`<ul>${items.map((l) => `<li>${linkify(l.replace(BULLET_RE, ''))}</li>`).join('')}</ul>`)
    } else if (lines.length === 1 && lines[0].length < 80 && !/[.!?:]$/.test(lines[0]) && blocks.length > 1) {
      out.push(`<h4>${linkify(lines[0])}</h4>`)
    } else {
      out.push(`<p>${lines.map(linkify).join('<br>')}</p>`)
    }
  }
  return out.join('')
}

/** Description -> safe HTML. Accepts real HTML too (in case the backend starts storing it). */
export function descriptionHtml(description: string | null | undefined): string {
  if (!description) return ''
  const looksLikeHtml = /<\/?(p|div|ul|ol|li|br|strong|em|h\d|a)\b[^>]*>/i.test(description)
  return sanitizeHtml(looksLikeHtml ? description : textToHtml(description))
}
