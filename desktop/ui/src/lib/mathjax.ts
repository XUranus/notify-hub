// MathJax v3 integration for message bodies.
// SVG output is self-contained (vector paths, no font files), which keeps
// the Tauri bundle fully offline. The document is a lazily-created
// singleton; convert() is synchronous so it plugs into the string-based
// markdown pipeline (see render.ts).
import { mathjax } from 'mathjax-full/js/mathjax'
import { TeX } from 'mathjax-full/js/input/tex'
import { SVG } from 'mathjax-full/js/output/svg'
import { liteAdaptor } from 'mathjax-full/js/adaptors/liteAdaptor'
import { RegisterHTMLHandler } from 'mathjax-full/js/handlers/html'
import { AllPackages } from 'mathjax-full/js/input/tex/AllPackages'

let adaptor: ReturnType<typeof liteAdaptor> | null = null
let texDoc: ReturnType<typeof mathjax.document> | null = null
let svgJax: SVG<any, any, any> | null = null
let stylesInjected = false

function getDoc() {
  if (!texDoc) {
    adaptor = liteAdaptor()
    RegisterHTMLHandler(adaptor)
    svgJax = new SVG({ fontCache: 'local' })
    texDoc = mathjax.document('', {
      InputJax: new TeX({ packages: AllPackages }),
      OutputJax: svgJax,
    })
  }
  return texDoc
}

function ensureStyles() {
  if (stylesInjected || typeof document === 'undefined') return
  getDoc()
  stylesInjected = true
  const style = document.createElement('style')
  style.id = 'mathjax-svg-styles'
  style.textContent = adaptor!.innerHTML(svgJax!.styleSheet(getDoc()))
  document.head.appendChild(style)
}

function escapeTexSource(tex: string): string {
  return tex.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

// Render TeX to a standalone HTML string (mjx-container + SVG).
// display=true for $$...$$ / \[...\], false for inline.
export function renderMath(tex: string, display: boolean): string {
  try {
    ensureStyles()
    const node = getDoc().convert(tex, { display, end: 'STATE.CONVERT' })
    return adaptor!.outerHTML(node)
  } catch {
    // Broken TeX stays readable as escaped source instead of vanishing
    return display
      ? `<pre class="math-error">${escapeTexSource(tex)}</pre>`
      : escapeTexSource(tex)
  }
}
