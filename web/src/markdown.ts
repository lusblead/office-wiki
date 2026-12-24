import MarkdownIt from 'markdown-it';
import DOMPurify from 'dompurify';

const markdown = new MarkdownIt({ html: false, linkify: false, typographer: false, breaks: false });
const allowedTags = ['p', 'br', 'hr', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'blockquote', 'pre', 'code', 'em', 'strong', 's', 'ul', 'ol', 'li', 'a', 'table', 'thead', 'tbody', 'tr', 'th', 'td'];

/** Use the same mature parser as reading; code, raw HTML and image alt text are not links. */
export function markdownLinkDestinations(source: string): string[] {
  const links: string[] = [];
  for (const block of markdown.parse(source, {})) {
    for (const token of block.children ?? []) {
      const href = token.type === 'link_open' ? token.attrGet('href') : null;
      if (typeof href === 'string') links.push(href);
    }
  }
  return links;
}

export function isSafeLink(value: string): boolean {
  const trimmed = value.trim();
  if (/^[\u0000-\u0020]*[\\/]{2}/.test(trimmed) || /[\u0000-\u001f\u007f]/.test(trimmed)) return false;
  if (trimmed.startsWith('#')) return true;
  if (trimmed.startsWith('/') && !trimmed.startsWith('//') && !trimmed.includes('\\')) return true;
  try { return ['https:', 'http:', 'mailto:'].includes(new URL(trimmed).protocol); }
  catch { return false; }
}

/** No raw HTML, images, SVG, styles, event handlers, external embeds, or unsafe URLs. */
export function renderMarkdown(source: string): DocumentFragment {
  const safe = DOMPurify.sanitize(markdown.render(source), {
    ALLOWED_TAGS: allowedTags,
    ALLOWED_ATTR: ['href', 'title', 'start', 'colspan', 'rowspan'],
    ALLOW_DATA_ATTR: false,
    ALLOW_ARIA_ATTR: false,
    RETURN_DOM_FRAGMENT: true,
  });
  for (const link of safe.querySelectorAll('a')) {
    const href = link.getAttribute('href');
    if (!href || !isSafeLink(href)) link.removeAttribute('href');
    else if (/^https?:/i.test(href)) {
      link.setAttribute('target', '_blank');
      link.setAttribute('rel', 'noopener noreferrer');
      link.setAttribute('referrerpolicy', 'no-referrer');
    }
  }
  return safe;
}
