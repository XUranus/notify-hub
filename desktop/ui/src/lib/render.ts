import { renderMath } from './mathjax'

export function escapeHtml(str: string): string {
  return str.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

export function relativeTime(dateStr: string, t: Record<string, string>): string {
  const ts = new Date(dateStr).getTime()
  if (isNaN(ts)) return dateStr || ''
  const diff = Date.now() - ts
  const mins = Math.floor(diff / 60000)
  if (mins < 1) return t.justNow || 'now'
  if (mins < 60) return `${mins}${t.minAgo || 'm'}`
  const hrs = Math.floor(mins / 60)
  if (hrs < 24) return `${hrs}${t.hrAgo || 'h'}`
  return `${Math.floor(hrs / 24)}${t.daysAgo || 'd'}`
}

export function parseTags(raw: unknown): string[] {
  if (Array.isArray(raw)) return raw
  if (typeof raw === 'string') { try { return JSON.parse(raw) } catch { return [] } }
  return []
}

export function renderMarkdown(md: string): string {
  // 1. Fenced code blocks — pulled out first so math and inline syntax
  //    inside them stay literal. Content is escaped before highlighting,
  //    matching the old pipeline where escapeHtml ran over the whole text.
  const codeParts: string[] = []
  let text = md.replace(/```(\w*)\n([\s\S]*?)```/g, (_match, lang: string, code: string) => {
    const highlighted = highlightCode(escapeHtml(code), lang)
    codeParts.push(`<pre><code class="lang-${lang}">${highlighted}</code></pre>`)
    return `${codeParts.length - 1}`
  })

  // 2. Math — extracted before escapeHtml so TeX backslashes survive, and
  //    stashed as placeholders so the markdown passes below can't mangle
  //    the segments (e.g. _ in x_1 becoming <em>).
  const mathParts: string[] = []
  const stashMath = (html: string) => { mathParts.push(html); return `${mathParts.length - 1}` }
  text = text.replace(/\$\$([\s\S]+?)\$\$/g, (_m, tex: string) => stashMath(renderMath(tex.trim(), true)))
  text = text.replace(/\\\[([\s\S]+?)\\\]/g, (_m, tex: string) => stashMath(renderMath(tex.trim(), true)))
  text = text.replace(/\\\(([\s\S]+?)\\\)/g, (_m, tex: string) => stashMath(renderMath(tex.trim(), false)))
  // Inline $...$: skip \$ escapes, newlines, and currency-like usage
  // (delimiters must hug their content: "$5 and $6" stays literal).
  text = text.replace(/(?<!\\)\$([^$\n]+?)\$/g, (m, inner: string) => {
    if (!inner || inner.trim() !== inner) return m
    return stashMath(renderMath(inner, false))
  })

  let html = escapeHtml(text)
  // Tables
  html = html.replace(/(?:^|\n)((?:\|[^\n]+\|\n)+)/g, (_match, tableBlock: string) => {
    const lines = tableBlock.trim().split('\n')
    const rows: string[][] = []
    let sepIdx = -1
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i].trim()
      if (!line.startsWith('|')) continue
      const cells = line.split('|').slice(1, -1).map((c: string) => c.trim())
      if (sepIdx === -1 && cells.every((c: string) => /^:?-+:?$/.test(c))) {
        sepIdx = i
        continue
      }
      rows.push(cells)
    }
    if (rows.length === 0) return tableBlock
    let t = '<table>'
    // Header row
    t += '<tr>' + rows[0].map(c => `<th>${inlineFormat(c)}</th>`).join('') + '</tr>'
    // Data rows
    for (let i = 1; i < rows.length; i++) {
      t += '<tr>' + rows[i].map(c => `<td>${inlineFormat(c)}</td>`).join('') + '</tr>'
    }
    t += '</table>'
    return '\n' + t + '\n'
  })
  // Inline code
  html = html.replace(/`([^`]+)`/g, '<code>$1</code>')
  // Bold
  html = html.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
  // Italic
  html = html.replace(/\*(.+?)\*/g, '<em>$1</em>')
  // Links — only safe schemes are turned into anchors; javascript:/data: stay text.
  html = html.replace(/\[([^\]]+)\]\(([^)]+)\)/g, (_m, label: string, href: string) =>
    isSafeUrl(href, false)
      ? `<a href="${href}" target="_blank" rel="noopener noreferrer">${label}</a>`
      : label
  )
  // Headings
  html = html.replace(/^### (.+)$/gm, '<h3>$1</h3>')
  html = html.replace(/^## (.+)$/gm, '<h2>$1</h2>')
  html = html.replace(/^# (.+)$/gm, '<h1>$1</h1>')
  // Horizontal rule (---, ***, ___) — replace line and its trailing newline
  html = html.replace(/^(?:---+|\*\*\*+|___+)\s*$/gm, '<hr>')
  // Line breaks
  html = html.replace(/\n/g, '<br>')
  // Remove <br> immediately after <hr>
  html = html.replace(/<hr><br>/g, '<hr>')
  // Restore stashed code blocks and rendered math
  html = html.replace(/(\d+)/g, (_m, i: string) => codeParts[+i] ?? '')
  html = html.replace(/(\d+)/g, (_m, i: string) => mathParts[+i] ?? '')
  return html
}

// Basic syntax highlighting for code blocks
function highlightCode(code: string, lang: string): string {
  // Keywords per language family
  const keywords: Record<string, string[]> = {
    js: ['const','let','var','function','return','if','else','for','while','do','switch','case','break','continue','new','delete','typeof','instanceof','in','of','class','extends','super','this','import','export','from','default','async','await','try','catch','finally','throw','yield','static','get','set','true','false','null','undefined','void','with','debugger','interface','type','enum','implements','package','private','protected','public','abstract','as','constructor','declare','is','keyof','namespace','readonly','require','module','infer'],
    ts: ['const','let','var','function','return','if','else','for','while','do','switch','case','break','continue','new','delete','typeof','instanceof','in','of','class','extends','super','this','import','export','from','default','async','await','try','catch','finally','throw','yield','static','get','set','true','false','null','undefined','void','with','debugger','interface','type','enum','implements','package','private','protected','public','abstract','as','constructor','declare','is','keyof','namespace','readonly','require','module','infer'],
    py: ['def','class','return','if','elif','else','for','while','break','continue','pass','import','from','as','try','except','finally','raise','with','yield','lambda','and','or','not','in','is','True','False','None','global','nonlocal','assert','del','async','await','print','self','cls'],
    rs: ['fn','let','mut','const','pub','struct','enum','impl','trait','type','use','mod','crate','super','self','if','else','match','for','while','loop','break','continue','return','move','ref','async','await','dyn','where','as','in','true','false','unsafe','extern','static','box','abstract','become','do','final','macro','override','priv','typeof','unsized','virtual','try'],
    go: ['func','var','const','type','struct','interface','map','chan','package','import','return','if','else','for','range','switch','case','default','break','continue','go','defer','select','fallthrough','goto','nil','true','false','iota','make','new','len','cap','append','copy','delete','close','complex','real','imag','panic','recover','print','println','error','string','int','int8','int16','int32','int64','uint','uint8','uint16','uint32','uint64','float32','float64','complex64','complex128','bool','byte','rune'],
    java: ['abstract','assert','boolean','break','byte','case','catch','char','class','continue','default','do','double','else','enum','extends','final','finally','float','for','if','implements','import','instanceof','int','interface','long','native','new','package','private','protected','public','return','short','static','strictfp','super','switch','synchronized','this','throw','throws','transient','try','void','volatile','while','true','false','null'],
    rb: ['def','end','class','module','if','elsif','else','unless','while','until','for','in','do','return','yield','break','next','redo','retry','begin','rescue','ensure','raise','and','or','not','true','false','nil','self','super','require','include','extend','attr_accessor','attr_reader','attr_writer','puts','print','lambda','proc','block_given?'],
    sh: ['if','then','else','elif','fi','for','while','do','done','case','esac','in','function','return','exit','export','source','local','readonly','declare','typeset','unset','shift','set','unset','alias','unalias','echo','printf','read','test','true','false'],
    sql: ['SELECT','FROM','WHERE','INSERT','INTO','VALUES','UPDATE','SET','DELETE','CREATE','TABLE','ALTER','DROP','INDEX','JOIN','LEFT','RIGHT','INNER','OUTER','ON','AND','OR','NOT','IN','LIKE','BETWEEN','IS','NULL','AS','ORDER','BY','GROUP','HAVING','LIMIT','OFFSET','UNION','ALL','DISTINCT','COUNT','SUM','AVG','MIN','MAX','EXISTS','CASE','WHEN','THEN','ELSE','END','PRIMARY','KEY','FOREIGN','REFERENCES','CONSTRAINT','DEFAULT','AUTO_INCREMENT','VARCHAR','INT','INTEGER','TEXT','BOOLEAN','DATE','TIMESTAMP','DESC','ASC','TRUE','FALSE'],
    json: [],
    html: [],
    css: [],
    bash: ['if','then','else','elif','fi','for','while','do','done','case','esac','in','function','return','exit','export','source','local','readonly','declare','typeset','unset','shift','set','unset','alias','unalias','echo','printf','read','test','true','false'],
  }
  // Map common aliases
  const aliasMap: Record<string, string> = { javascript: 'js', typescript: 'ts', python: 'py', rust: 'rs', golang: 'go', ruby: 'rb', shell: 'sh', zsh: 'sh', powershell: 'sh', ps1: 'sh', yml: 'yaml', md: 'markdown' }
  const key = aliasMap[lang] || lang
  const kwList = keywords[key] || keywords['js'] || []

  let result = code
  // Strings (double and single quoted)
  result = result.replace(/(["'])(?:(?!\1|\\).|\\.)*\1/g, '<span class="hl-string">$&</span>')
  // Template literals
  result = result.replace(/`(?:[^`\\]|\\.)*`/g, '<span class="hl-string">$&</span>')
  // Comments (line)
  result = result.replace(/(\/\/.*)/g, '<span class="hl-comment">$1</span>')
  result = result.replace(/(#.*)/g, '<span class="hl-comment">$1</span>')
  // Comments (block)
  result = result.replace(/(\/\*[\s\S]*?\*\/)/g, '<span class="hl-comment">$1</span>')
  // Numbers
  result = result.replace(/\b(\d+\.?\d*(?:e[+-]?\d+)?)\b/gi, '<span class="hl-number">$1</span>')
  // Keywords
  if (kwList.length > 0) {
    const kwRegex = new RegExp('\\b(' + kwList.join('|') + ')\\b', 'g')
    result = result.replace(kwRegex, '<span class="hl-keyword">$1</span>')
  }
  // Function calls
  result = result.replace(/\b([a-zA-Z_]\w*)\s*(?=\()/g, '<span class="hl-func">$1</span>')
  return result
}

// Apply inline formatting (bold, italic, code) to table cell content
function inlineFormat(s: string): string {
  return s
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    .replace(/\*(.+?)\*/g, '<em>$1</em>')
    .replace(/`([^`]+)`/g, '<code>$1</code>')
}

export function renderJsonSyntax(json: string): string {
  try {
    const obj = JSON.parse(json)
    json = JSON.stringify(obj, null, 2)
  } catch { /* keep as-is */ }
  return escapeHtml(json)
    .replace(/"([^"]+)"(?=\s*:)/g, '<span class="json-key">"$1"</span>')
    .replace(/:\s*"([^"]*?)"/g, ': <span class="json-string">"$1"</span>')
    .replace(/:\s*(true|false)/g, ': <span class="json-bool">$1</span>')
    .replace(/:\s*(\d+\.?\d*)/g, ': <span class="json-number">$1</span>')
    .replace(/:\s*(null)/g, ': <span class="json-null">$1</span>')
}

export function isHtmlContent(body: string): boolean {
  return /<[a-z][\s\S]*>/i.test(body)
}

const ALLOWED_HTML_TAGS = new Set([
  'a', 'b', 'strong', 'i', 'em', 'u', 's', 'strike', 'del', 'code', 'pre',
  'p', 'br', 'hr', 'ul', 'ol', 'li', 'blockquote', 'h1', 'h2', 'h3', 'h4',
  'h5', 'h6', 'table', 'thead', 'tbody', 'tfoot', 'tr', 'th', 'td', 'img',
  'span', 'div', 'sub', 'sup', 'mark', 'small',
])

const ALLOWED_HTML_ATTRS: Record<string, Set<string>> = {
  '*': new Set(['title']),
  a: new Set(['href', 'title']),
  img: new Set(['src', 'alt', 'title', 'width', 'height']),
  th: new Set(['colspan', 'rowspan', 'title']),
  td: new Set(['colspan', 'rowspan', 'title']),
  code: new Set(['class', 'title']),
}

export function isSafeUrl(url: string, allowImageData = false): boolean {
  const value = url.trim()
  if (!value) return false
  const lower = value.toLowerCase()
  if (lower.startsWith('http://') || lower.startsWith('https://') || lower.startsWith('mailto:') || lower.startsWith('#')) {
    return true
  }
  // Relative paths are safe when they are not protocol-relative (`//evil`).
  if (lower.startsWith('/') && !lower.startsWith('//')) return true
  if (allowImageData && /^data:image\/(png|jpeg|gif|webp);base64,/i.test(value)) return true
  return false
}

/** Allowlist-based sanitizer for user-supplied HTML message bodies. */
export function sanitizeHtml(html: string): string {
  if (typeof DOMParser === 'undefined') return escapeHtml(html)
  const doc = new DOMParser().parseFromString(html, 'text/html')

  const walk = (node: Node) => {
    for (const child of Array.from(node.childNodes)) {
      if (child.nodeType === 3) continue
      if (child.nodeType !== 1) {
        child.parentNode?.removeChild(child)
        continue
      }
      const el = child as HTMLElement
      const tag = el.tagName.toLowerCase()
      if (!ALLOWED_HTML_TAGS.has(tag)) {
        if (['script', 'style', 'iframe', 'object', 'embed', 'form', 'input', 'button', 'svg', 'math'].includes(tag)) {
          el.remove()
          continue
        }
        const parent = el.parentNode
        if (parent) {
          while (el.firstChild) parent.insertBefore(el.firstChild, el)
          el.remove()
        }
        continue
      }

      for (const attr of Array.from(el.attributes)) {
        const name = attr.name.toLowerCase()
        const allowed = ALLOWED_HTML_ATTRS[tag]?.has(name) || ALLOWED_HTML_ATTRS['*']?.has(name)
        if (!allowed) {
          el.removeAttribute(attr.name)
          continue
        }
        if (name === 'href' && !isSafeUrl(attr.value, false)) el.removeAttribute(attr.name)
        if (name === 'src' && !isSafeUrl(attr.value, true)) el.removeAttribute(attr.name)
      }
      if (tag === 'a') {
        el.setAttribute('target', '_blank')
        el.setAttribute('rel', 'noopener noreferrer')
      }
      walk(el)
    }
  }

  walk(doc.body)
  return doc.body.innerHTML
}

export function buildCurlExample(url: string, jwt: string, uuid: string): string {
  const apiKey = '__YOUR_API_KEY__'
  return `curl -X POST '${url}/api/v1/messages' \\
  -H 'Content-Type: application/json' \\
  -H 'Authorization: Bearer ${jwt || apiKey}' \\
  -d '{
    "channel": "push",
    "title": "Hello",
    "body": "Test message",
    "clientUuid": "${uuid}"
  }'`
}
