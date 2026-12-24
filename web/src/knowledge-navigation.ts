import type { OverviewEntry, Page, Revision, WikiApi } from './api';
import { ApiError } from './api';
import { internalPageHref, internalPageId } from './page-links';

function node<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text = '') { const item = document.createElement(tag); item.className = className; item.textContent = text; return item; }
function action(label: string, run: () => void, className = 'button quiet') { const item = node('button', className, label); item.type = 'button'; item.onclick = run; return item; }
export function displayTime(value?: string | null) { if (!value) return '未记录'; const date = new Date(value); return Number.isNaN(date.valueOf()) ? '未记录' : new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(date); }
export function errorState(error: unknown) {
  if (error instanceof ApiError && error.status === 401) return '会话已失效，请重新连接后阅读。';
  if (error instanceof ApiError && error.status === 403) return '当前权限不允许读取此范围，没有自动扩大权限。';
  if (error instanceof ApiError && error.status === 404) return '当前服务尚未提供此阅读信息，已发布页面仍可从导航打开。';
  return '服务暂不可用，请稍后重试。';
}
/** Versioned reading URL only; the stored-Markdown link grammar remains unchanged. */
export function readingRoute(hash: string): { itemId: string; revision?: number } | null {
  const match = /^(#page\/[^?]+)(?:\?revision=([1-9][0-9]*))?$/.exec(hash); if (!match) return null;
  const itemId = internalPageId(match[1]); if (!itemId) return null;
  const revision = match[2] ? Number(match[2]) : undefined;
  if (revision !== undefined && !Number.isSafeInteger(revision)) return null;
  return { itemId, ...(revision === undefined ? {} : { revision }) };
}
export function readingHref(itemId: string, revision?: Revision) {
  const href = internalPageHref(itemId); if (!href) return null;
  if (revision === undefined) return href;
  return /^[1-9][0-9]*$/.test(String(revision)) && Number.isSafeInteger(Number(revision)) ? href + '?revision=' + revision : null;
}

interface LocalReading { favorites: string[]; recent: Array<{ itemId: string; revision: Revision; at: string }> }
const localKey = (namespace: string) => 'shared-wiki:reading-list:v1:' + encodeURIComponent(namespace);
export function readLocalReading(namespace: string, storage: Storage = localStorage): LocalReading {
  try {
    const value = JSON.parse(storage.getItem(localKey(namespace)) || '{}');
    return {
      favorites: Array.isArray(value.favorites) ? value.favorites.filter((id: unknown) => typeof id === 'string' && internalPageHref(id)).slice(0, 200) : [],
      recent: Array.isArray(value.recent) ? value.recent.filter((item: { itemId?: unknown; revision?: unknown; at?: unknown }) => typeof item.itemId === 'string' && internalPageHref(item.itemId) && /^(?:[1-9][0-9]*)$/.test(String(item.revision)) && typeof item.at === 'string' && Number.isFinite(Date.parse(item.at))).slice(0, 30) : [],
    };
  } catch { return { favorites: [], recent: [] }; }
}
export function rememberRead(namespace: string, page: Pick<Page, 'itemId' | 'revision'>, storage: Storage = localStorage) {
  const value = readLocalReading(namespace, storage);
  value.recent = [{ itemId: page.itemId, revision: page.revision, at: new Date().toISOString() }, ...value.recent.filter(item => item.itemId !== page.itemId)].slice(0, 30);
  storage.setItem(localKey(namespace), JSON.stringify(value));
}
export function toggleFavorite(namespace: string, itemId: string, storage: Storage = localStorage): boolean {
  if (!internalPageHref(itemId)) throw new Error('页面标识不可保存。');
  const value = readLocalReading(namespace, storage); const selected = !value.favorites.includes(itemId);
  if (selected && value.favorites.length >= 200) throw new Error('本机收藏最多 200 页，请先取消其他收藏。');
  value.favorites = selected ? [...value.favorites, itemId] : value.favorites.filter(id => id !== itemId);
  storage.setItem(localKey(namespace), JSON.stringify(value)); return selected;
}
export function entryCard(item: OverviewEntry, open: (id: string, revision?: Revision) => void) {
  const card = node('article', 'knowledge-entry'); const title = node('a', 'knowledge-entry-title', item.title || '未命名页面');
  title.href = readingHref(item.itemId, item.revisionRef.revision) || '#';
  title.onclick = event => { if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return; event.preventDefault(); open(item.itemId, item.revisionRef.revision); };
  card.append(title, node('p', 'knowledge-entry-meta', `版本 ${item.revisionRef.revision} · ${displayTime(item.updatedAt)}`));
  if (item.excerpt) card.append(node('p', 'knowledge-excerpt', item.excerpt));
  return card;
}

interface LibraryOptions {
  api: Pick<WikiApi, 'overview' | 'page'>;
  namespace: string;
  writable: boolean;
  open: (id: string, revision?: Revision) => void;
  create: () => void;
  importFiles: () => void;
}
export function mountLibrary(target: HTMLElement, options: LibraryOptions) {
  const section = node('section', 'knowledge-home');
  const saved = node('div', 'reading-shortcuts');
  const heading = node('h1');
  const list = node('div', 'knowledge-list');
  const paging = node('div', 'library-pagination');
  section.append(heading, saved, list, paging);
  target.replaceChildren(section);

  let currentSeq: string | number | undefined;
  async function load(offset = 0, refreshed = false) {
    list.replaceChildren(node('p', 'subtle', '正在读取页面…')); paging.replaceChildren();
    try {
      const result = await options.api.overview(offset, 50);
      if (!section.isConnected) return;
      if (!Array.isArray(result.entries) || !Number.isSafeInteger(result.total) || result.total < 0 ||
          (result.hasMore && (!Number.isSafeInteger(result.nextOffset) || result.nextOffset <= offset))) throw new Error('无效分页');
      if (offset && currentSeq !== result.readCommitSeq) {
        void load(0, true);
        return;
      }
      currentSeq = result.readCommitSeq;
      list.replaceChildren();
      if (!result.total) {
        heading.textContent = '开始整理办公资料';
        saved.hidden = true;
        list.append(node('p', 'subtle', '新建一页笔记，或导入已有的 Markdown 文件。发布后就能搜索。'));
        if (options.writable) {
          const actions = node('div', 'start-actions');
          actions.append(action('新建页面', options.create, 'button primary'), action('导入 Markdown', options.importFiles, 'button'));
          list.append(actions);
        }
        return;
      }
      heading.textContent = '最近更新';
      if (refreshed) list.append(node('p', 'subtle', '页面列表有更新，已返回第一页。'));
      for (const item of result.entries) list.append(entryCard(item, options.open));
      if (offset || result.hasMore) {
        const previous = action('上一页', () => { void load(Math.max(0, offset - 50)); }); previous.disabled = offset === 0;
        const next = action('下一页', () => { void load(result.nextOffset); }); next.disabled = !result.hasMore;
        paging.append(previous, node('span','library-count', `${offset + 1}–${offset + result.entries.length} / ${result.total}`), next);
      }
    } catch (error) {
      if (section.isConnected) list.replaceChildren(node('p', 'error-text', errorState(error)), action('重新读取', () => { void load(); }));
    }
  }
  const local = readLocalReading(options.namespace); const ids = [...new Set([...local.favorites.slice(0, 8), ...local.recent.slice(0, 8).map(item => item.itemId)])].slice(0, 16);
  // Bounded point reads authorize stored IDs again; no persisted title or body can leak a revoked page.
  void Promise.all(ids.map(async id => { try { return await options.api.page(id); } catch { return null; } })).then(pages => {
    if (!section.isConnected) return;
    for (const page of pages) if (page) saved.append(action((local.favorites.includes(page.itemId) ? '★ 收藏 · ' : '最近阅读 · ') + page.title, () => options.open(page.itemId), 'reading-shortcut'));
  });
  void load();
}
export function mountPageContext(target: HTMLElement, options: { api: Pick<WikiApi, 'pageContext'>; page: Page; open: (id: string, revision?: Revision) => void }) {
  const reasons: Record<string, string> = { EXPLICIT_LINK: '页面链接', BODY_IDENTICAL: '正文相同', PARAGRAPH_IDENTICAL: '部分内容相同', TOPIC_SIMILAR: '主题相近' };
  void options.api.pageContext(options.page.itemId, options.page.revision).then(context => {
    if (!target.isConnected) return;
    for (const item of (context.related || []).slice(0, 20)) {
      if (!Object.hasOwn(reasons, item.reason) || !internalPageHref(item.itemId)) continue;
      if (!target.childElementCount) {
        target.className = 'page-source';
        target.append(node('h2', '', '相关页面'));
      }
      const link = action(item.title, () => options.open(item.itemId, item.revision), 'related-page-link');
      link.append(node('span', 'field-help', reasons[item.reason] + ' · 版本 ' + item.revision)); target.append(link);
    }
  }).catch(error => { if (target.isConnected) target.replaceChildren(node('p', 'field-help', '相关页面未能读取。' + errorState(error))); });
}
/** IDs are assigned only after sanitization; heading text remains inert. */
export function mountReadingContents(body: HTMLElement): HTMLElement {
  const toc = node('details', 'reading-contents'); toc.open = true; toc.append(node('summary', '', '本页目录'));
  const list = node('nav'); list.setAttribute('aria-label', '本页章节');
  const headings = [...body.querySelectorAll<HTMLElement>('h1,h2,h3,h4,h5,h6')];
  for (const [index, heading] of headings.entries()) {
    const id = 'wiki-section-' + index; heading.id = id; heading.tabIndex = -1;
    const link = node('a', 'toc-link', heading.textContent || '未命名章节'); link.href = '#' + id; link.dataset.level = heading.tagName.slice(1);
    link.onclick = event => { event.preventDefault(); heading.scrollIntoView?.({ block: 'start' }); heading.focus({ preventScroll: true }); };
    list.append(link);
  }
  toc.hidden = headings.length < 2;
  toc.append(list); return toc;
}
