import type { PageReference, WikiApi } from './api';

const pageSize = 40;

/** Keep this grammar aligned with the server's published-Markdown projection. */
export function internalPageId(href: string): string | null {
  const match = /^(?:\/ui\/)?#page\/([^/?#]+)$/.exec(href);
  if (!match) return null;
  try {
    const id = decodeURIComponent(match[1]);
    // Java Character.isWhitespace excludes nonbreaking spaces; keep parser parity.
    const blank = !id || /^[ \u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+$/.test(id);
    return blank || id.length > 160 || /[\/\\?#%\u0000-\u001f\u007f-\u009f]/.test(id) ? null : id;
  } catch { return null; }
}

export function internalPageHref(itemId: string): string | null {
  try {
    const encoded = encodeURIComponent(itemId).replace(/[!'()*]/g, value => '%' + value.charCodeAt(0).toString(16).toUpperCase());
    const href = '/ui/#page/' + encoded;
    return internalPageId(href) === itemId ? href : null;
  } catch { return null; }
}

export function pageLinkMarkdown(item: PageReference): string {
  const href = internalPageHref(item.itemId);
  if (!href) throw new Error('该页面标识暂不支持内部链接。');
  const label = (item.title || '未命名页面').replace(/[\r\n]+/g, ' ').replace(/[\\\x60*_{}\[\]()<>#+\-.!|]/g, '\\$&');
  return '[' + label + '](' + href + ')';
}

/** Ordinary clicks stay in the workbench; browser modifier-key navigation stays native. */
export function bindInternalPageLinks(target: HTMLElement, navigate: (id: string) => void) {
  target.addEventListener('click', event => {
    if (event.defaultPrevented || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    const link = event.target instanceof Element ? event.target.closest('a[href]') : null;
    if (!link || !target.contains(link)) return;
    const id = internalPageId(link.getAttribute('href') ?? '');
    if (!id) return;
    event.preventDefault();
    navigate(id);
  });
}

function element<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text?: string): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}
function action(label: string, handler: () => void, className = 'button'): HTMLButtonElement {
  const node = element('button', className, label);
  node.type = 'button';
  node.addEventListener('click', handler);
  return node;
}
function referenceContent(target: HTMLElement, item: PageReference) {
  target.append(
    element('strong', 'page-reference-title', item.title || '未命名页面'),
    element('span', 'page-reference-meta', 'key：' + item.key + ' · 版本 ' + item.revision),
    element('span', 'page-reference-id', 'ID：' + item.itemId),
  );
}

interface PickerOptions {
  api: Pick<WikiApi, 'pages' | 'search'>;
  canSelect: () => boolean;
  onSelect: (item: PageReference) => void;
  onClose?: () => void;
  messageFor: (error: unknown) => string;
}

export function showPageLinkPicker(options: PickerOptions): HTMLDialogElement {
  const returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const dialog = element('dialog', 'preview-dialog link-picker');
  dialog.setAttribute('aria-labelledby', 'page-link-picker-title');
  dialog.setAttribute('aria-describedby', 'page-link-picker-help');
  const heading = element('div', 'dialog-heading');
  const title = element('h2', '', '插入页面链接'); title.id = 'page-link-picker-title';
  const cancel = action('×', () => dialog.close(), 'icon-button'); cancel.setAttribute('aria-label', '取消插入页面链接');
  heading.append(title, cancel);
  const help = element('p', 'field-help', '选择当前主题中已发布的页面。链接使用稳定 ID，同名页请核对 key 与 ID；确认发布正文后才更新反向链接。');
  help.id = 'page-link-picker-help';
  const form = element('form', 'link-search');
  const label = element('label', 'sr-only', '搜索要链接的已发布页面'); label.htmlFor = 'page-link-query';
  const input = element('input'); input.id = 'page-link-query'; input.type = 'search'; input.maxLength = 128; input.autocomplete = 'off'; input.placeholder = '搜索标题、key 或正文';
  const submit = element('button', 'button', '搜索页面'); submit.type = 'submit';
  form.append(label, input, submit);
  const results = element('div', 'page-reference-list');
  results.setAttribute('aria-live', 'polite');
  const footer = element('div', 'dialog-footer');
  footer.append(action('取消', () => dialog.close()));
  dialog.append(heading, help, form, results, footer);
  let request = 0;
  let query = '';
  let items: PageReference[] = [];
  let loading = false;
  let hasMore = false;
  let selected = false;
  const current = (token: number) => token === request && dialog.isConnected && dialog.open;

  function render() {
    results.replaceChildren();
    if (!items.length) results.append(element('p', 'field-help', query ? '没有找到可链接的已发布页面。试试更短的关键词。' : '当前主题还没有可链接的已发布页面。先发布一页，再插入链接。'));
    for (const item of items) {
      const itemButton = action('', () => {
        if (!options.canSelect()) {
          results.replaceChildren(element('p', 'error-text', '当前草稿已切换或正等待发布结果。请关闭窗口后重新打开链接选择。'));
          return;
        }
        selected = true; dialog.close();
        options.onSelect(item);
      }, 'page-link-option');
      referenceContent(itemButton, item);
      itemButton.disabled = !options.canSelect() || !internalPageHref(item.itemId);
      if (!internalPageHref(item.itemId)) itemButton.append(element('span', 'field-help', '该稳定标识暂不支持内部链接。'));
      results.append(itemButton);
    }
    if (hasMore) {
      const more = action(loading ? '正在加载…' : '加载更多页面', () => { void load(true); }, 'button quiet load-more');
      more.disabled = loading; results.append(more);
    }
  }
  async function load(append = false) {
    if (append && loading) return;
    const token = ++request;
    loading = true;
    results.setAttribute('aria-busy', 'true');
    if (append) render(); else results.replaceChildren(element('p', 'field-help', '正在读取可链接的已发布页面…'));
    try {
      const found = query ? await options.api.search(query, append ? items.length : 0, pageSize) : await options.api.pages(append ? items.length : 0, pageSize);
      if (!current(token)) return;
      items = append ? [...items, ...found.items] : found.items;
      hasMore = found.hasMore; loading = false;
      results.setAttribute('aria-busy', 'false'); render();
    } catch (error) {
      if (!current(token)) return;
      items = []; hasMore = false; loading = false;
      results.setAttribute('aria-busy', 'false');
      results.replaceChildren(element('p', 'error-text', options.messageFor(error)), action('重新读取页面', () => { void load(); }));
    }
  }
  form.addEventListener('submit', event => {
    event.preventDefault();
    query = input.value.trim(); input.value = query;
    void load();
  });
  dialog.addEventListener('cancel', event => { event.preventDefault(); dialog.close(); });
  dialog.addEventListener('close', () => {
    ++request; dialog.remove(); options.onClose?.();
    if (!selected && returnFocus?.isConnected) returnFocus.focus();
  }, { once: true });
  document.body.append(dialog); dialog.showModal(); input.focus();
  void load();
  return dialog;
}

interface BacklinkOptions {
  api: Pick<WikiApi, 'backlinks'>;
  itemId: string;
  historical: boolean;
  navigate: (id: string) => void;
  messageFor: (error: unknown) => string;
}

export function mountBacklinks(target: HTMLElement, options: BacklinkOptions) {
  target.classList.add('backlinks');
  target.setAttribute('aria-labelledby', 'backlinks-title');
  const title = element('h2', '', '反向链接'); title.id = 'backlinks-title';
  const help = element('p', 'field-help', '仅显示当前有权阅读的已发布页面，不包含未发布草稿。' + (options.historical ? '当前正在查看历史版本；这里仍显示其他页面最新已发布正文中的引用。' : ''));
  const results = element('div', 'page-reference-list');
  results.setAttribute('aria-live', 'polite');
  target.append(title, help, results);
  bindInternalPageLinks(results, options.navigate);
  let request = 0;
  let loading = false;
  let items: PageReference[] = [];
  let hasMore = false;
  function render() {
    results.replaceChildren();
    if (!items.length) results.append(element('p', 'field-help', '还没有可见的已发布页面链接到这里。'));
    for (const item of items) {
      const link = element('a', 'backlink-link');
      const href = internalPageHref(item.itemId);
      if (href) link.href = href;
      else { link.setAttribute('aria-disabled', 'true'); link.append(element('span', 'field-help', '此标识暂不支持内部跳转。')); }
      referenceContent(link, item); results.append(link);
    }
    if (hasMore) {
      const more = action(loading ? '正在读取…' : '加载更多反向链接', () => { void load(true); }, 'button quiet load-more');
      more.disabled = loading; results.append(more);
    }
  }
  async function load(append = false) {
    if (append && loading) return;
    const token = ++request;
    loading = true; results.setAttribute('aria-busy', 'true');
    if (append) render(); else results.replaceChildren(element('p', 'field-help', '正在读取反向链接…'));
    try {
      const found = await options.api.backlinks(options.itemId, append ? items.length : 0, pageSize);
      if (token !== request || !target.isConnected) return;
      items = append ? [...items, ...found.items] : found.items;
      hasMore = found.hasMore; loading = false;
      results.setAttribute('aria-busy', 'false'); render();
    } catch (error) {
      if (token !== request || !target.isConnected) return;
      // A revoked page/session must not leave previously visible references or counts on screen.
      items = []; hasMore = false; loading = false;
      results.setAttribute('aria-busy', 'false');
      results.replaceChildren(element('p', 'error-text', options.messageFor(error)), action('重新读取反向链接', () => { void load(); }));
    }
  }
  void load();
}
